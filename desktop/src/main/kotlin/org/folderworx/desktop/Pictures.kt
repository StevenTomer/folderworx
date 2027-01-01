package org.folderworx.desktop

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.folderworx.integration.Mime
import org.folderworx.ui.Thumbnails
import org.folderworx.vfs.Entry
import org.folderworx.vfs.FileKind
import org.folderworx.vfs.Location
import org.folderworx.vfs.Vfs
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.Codec
import org.jetbrains.skia.Data
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.jetbrains.skia.Rect
import org.jetbrains.skia.SamplingMode
import org.jetbrains.skia.FilterMipmap
import org.jetbrains.skia.FilterMode
import org.jetbrains.skia.MipmapMode
import org.jetbrains.skia.Surface
import org.jetbrains.skia.svg.SVGDOM
import org.jetbrains.skia.svg.SVGLengthUnit
import org.jetbrains.skia.svg.SVGLength
import java.io.File
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.TimeUnit

object Pictures {
    private val smooth: SamplingMode = FilterMipmap(FilterMode.LINEAR, MipmapMode.LINEAR)

    /** Small enough to cover a square of [px], and the right way up. */
    fun small(bytes: ByteArray, px: Int): Image? {
        val codec = Codec.makeFromData(Data.makeFromBytes(bytes))
        // A picture can claim to be enormous. Nothing that needs more than a gigabyte is unpacked.
        if (codec.width.toLong() * codec.height > 250_000_000) return null
        val full = Image.makeFromBitmap(Bitmap().apply { allocPixels(codec.imageInfo); codec.readPixels(this) })
        val turned = codec.encodedOrigin.swapsWidthHeight()
        val w = if (turned) full.height else full.width
        val h = if (turned) full.width else full.height
        val scale = minOf(1f, px.toFloat() / minOf(w, h)).let { if (maxOf(w, h) * it > px * 3) px * 3f / maxOf(w, h) else it }
        val s = Surface.makeRasterN32Premul((w * scale).toInt().coerceAtLeast(1), (h * scale).toInt().coerceAtLeast(1))
        s.canvas.scale(scale, scale)
        s.canvas.concat(codec.encodedOrigin.toMatrix(w, h))
        s.canvas.drawImageRect(full, Rect.makeWH(full.width.toFloat(), full.height.toFloat()), Rect.makeWH(full.width.toFloat(), full.height.toFloat()), smooth, null, true)
        return s.makeImageSnapshot()
    }

    fun icon(f: File, px: Int): ImageBitmap? {
        if (f.extension != "svg") return small(f.readBytes(), px)?.toComposeImageBitmap()
        return svg(f.readBytes(), px)?.toComposeImageBitmap()
    }

    fun svg(bytes: ByteArray, px: Int): Image? {
        val dom = SVGDOM(Data.makeFromBytes(bytes))
        val root = dom.root ?: return null
        val box = root.viewBox ?: Rect.makeWH(root.width.value, root.height.value).takeIf { root.width.unit != SVGLengthUnit.PERCENTAGE && it.width > 0 && it.height > 0 } ?: return null
        val scale = px / maxOf(box.width, box.height)
        val s = Surface.makeRasterN32Premul((box.width * scale).toInt().coerceAtLeast(1), (box.height * scale).toInt().coerceAtLeast(1))
        if (root.viewBox == null) root.viewBox = box
        root.width = SVGLength(s.width.toFloat()); root.height = SVGLength(s.height.toFloat())
        dom.setContainerSize(s.width.toFloat(), s.height.toFloat())
        dom.render(s.canvas as Canvas)
        return s.makeImageSnapshot()
    }
}

/** Small pictures of files, kept in memory and on disk. Ready ones from the desktop are used, too. */
class DesktopThumbnails(private val vfs: Vfs, private val folder: File = File(Folders.cache, "thumbs"), private val slow: (Location) -> Boolean) : Thumbnails {
    private val memory = object : LinkedHashMap<String, ImageBitmap>(64, .75f, true) {
        override fun removeEldestEntry(e: Map.Entry<String, ImageBitmap>) = size > 1500
    }
    private val hopeless = Collections.synchronizedSet(HashSet<String>())
    private val localWork = Semaphore(4)
    private val networkWork = Semaphore(1)
    private val drawn = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "ico", "svg")

    override fun possible(e: Entry): Boolean {
        if (e.isDir || e.size <= 0) return false
        val kind = FileKind.of(e)
        return if (e.location.isLocal) e.extension in drawn && e.size < 100_000_000 || (kind == FileKind.IMAGE || kind == FileKind.VIDEO || kind == FileKind.DOCUMENT && e.extension in setOf("pdf", "epub", "odt", "ods", "odp", "djvu", "ps"))
        else e.extension in drawn && e.size <= 12_000_000
    }

    private fun key(e: Entry, px: Int) = "$px ${e.modified} ${e.size} ${e.location}"
    override fun cached(e: Entry, px: Int) = synchronized(memory) { memory[key(e, px)] }

    override suspend fun load(e: Entry, px: Int): ImageBitmap? {
        val key = key(e, px)
        cached(e, px)?.let { return it }
        if (key in hopeless) return null
        if (!e.location.isLocal && withContext(Dispatchers.IO) { slow(e.location) }) return null
        return (if (e.location.isLocal) localWork else networkWork).withPermit {
            withContext(Dispatchers.IO) {
                val file = File(folder, hex("SHA-256", key))
                val stored = if (file.exists()) runCatching { Image.makeFromEncoded(file.readBytes()) }.getOrNull() else null
                // Broken pictures can fail in many ways; all of them only mean that there is no thumbnail.
                val made = stored ?: try { make(e, px) } catch (_: Exception) { null } catch (_: OutOfMemoryError) { null }
                if (made == null) { hopeless += key; return@withContext null }
                if (stored == null) runCatching { folder.makePrivateFolder(); file.writeBytes(made.encodeToData(EncodedImageFormat.PNG)!!.bytes) }
                made.toComposeImageBitmap().also { synchronized(memory) { memory[key] = it } }
            }
        }
    }

    private fun make(e: Entry, px: Int): Image? {
        if (e.extension in drawn) {
            val bytes = vfs[e.location].input(e.location).use { it.readBytes() }
            return if (e.extension == "svg") Pictures.svg(bytes, px) else Pictures.small(bytes, px)
        }
        val path = e.location.path
        ready(path, e.modified)?.let { return Pictures.small(it, px) }
        return foreign(path)?.let { Pictures.small(it, px) }
    }

    /** One that the desktop has made before. */
    private fun ready(path: String, modified: Long): ByteArray? {
        val name = hex("MD5", File(path).toPath().toUri().toString()) + ".png"
        return listOf("x-large", "large", "normal").map { File(Folders.cacheHome, "thumbnails/$it/$name") }.find { it.isFile && it.lastModified() >= modified }?.readBytes()
    }

    private class Maker(val types: Set<String>, val exec: List<String>)
    private val makers by lazy {
        Folders.shared.flatMap { File(it, "thumbnailers").listFiles().orEmpty().toList() }.filter { it.extension == "thumbnailer" }.mapNotNull { f ->
            val m = f.readLines().filter { '=' in it }.associate { it.substringBefore('=').trim() to it.substringAfter('=').trim() }
            val exec = DesktopApp.words(m["Exec"] ?: return@mapNotNull null)
            if (DesktopApp.find(m["TryExec"] ?: exec.first()) == null) null else Maker(m["MimeType"].orEmpty().split(';').filter { it.isNotBlank() }.toSet(), exec)
        }
    }

    /** Videos, PDFs and the like: by whatever program the desktop has for that. */
    private fun foreign(path: String): ByteArray? {
        val type = Mime.of(path.substringAfterLast('/'))
        val maker = makers.find { m -> type in m.types } ?: return null
        val out = File.createTempFile("thumb", ".png", folder.makePrivateFolder())
        try {
            val p = ProcessBuilder(maker.exec.map { w -> when (w) { "%i" -> path; "%u" -> File(path).toPath().toUri().toString(); "%o" -> out.path; "%s" -> "512"; "%%" -> "%"; else -> w } })
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
            if (!p.waitFor(15, TimeUnit.SECONDS)) { p.destroyForcibly(); return null }
            return if (p.exitValue() == 0 && out.length() > 0) out.readBytes() else null
        } finally {
            out.delete()
        }
    }

    private fun hex(kind: String, s: String) = MessageDigest.getInstance(kind).digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    /** Keeps the disk cache from growing without end. */
    fun trim() {
        var total = 0L
        for (f in folder.listFiles().orEmpty().sortedByDescending { it.lastModified() }) { total += f.length(); if (total > 200_000_000) f.delete() }
    }
}
