package org.folderworx.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.media.ThumbnailUtils
import android.os.ParcelFileDescriptor
import android.util.LruCache
import android.util.Size
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.createBitmap
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.folderworx.vfs.Entry
import org.folderworx.vfs.FileKind
import org.folderworx.vfs.Location
import org.folderworx.vfs.Vfs
import java.io.File
import java.security.MessageDigest
import java.util.Collections

/** Small pictures of files, kept in memory and on disk. */
class AndroidThumbnails(private val context: Context, private val vfs: Vfs, private val slow: (Location) -> Boolean) : Thumbnails {
    private val memory = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 8).toInt()) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val hopeless = Collections.synchronizedSet(HashSet<String>())
    private val localWork = Semaphore(4)
    private val networkWork = Semaphore(1)
    private val folder = File(context.cacheDir, "thumbs").apply { mkdirs() }

    override fun possible(e: Entry): Boolean {
        if (e.isDir) return false
        val kind = FileKind.of(e)
        return if (e.location.isLocal) {
            kind == FileKind.IMAGE || kind == FileKind.VIDEO || kind == FileKind.AUDIO || kind == FileKind.APK && e.extension == "apk" || e.extension == "pdf"
        } else kind == FileKind.IMAGE && e.size in 1..NETWORK_LIMIT
    }

    private fun key(e: Entry, px: Int) = "$px ${e.modified} ${e.size} ${e.location}"
    override fun cached(e: Entry, px: Int) = memory[key(e, px)]?.asImageBitmap()
    override suspend fun load(e: Entry, px: Int) = picture(e, px)?.asImageBitmap()

    private suspend fun picture(e: Entry, px: Int): Bitmap? {
        val key = key(e, px)
        memory[key]?.let { return it }
        if (key in hopeless) return null
        // Over Bluetooth, pictures would hold up what was actually asked for.
        if (!e.location.isLocal && withContext(Dispatchers.IO) { slow(e.location) }) return null
        return (if (e.location.isLocal) localWork else networkWork).withPermit {
            withContext(Dispatchers.IO) {
                val file = File(folder, MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).joinToString("") { "%02x".format(it) })
                val stored = if (file.exists()) BitmapFactory.decodeFile(file.path) else null
                val made = stored ?: runCatching { make(e, px) }.getOrNull()
                if (made == null) hopeless += key
                else {
                    memory.put(key, made)
                    if (stored == null) runCatching {
                        file.outputStream().use { made.compress(if (made.hasAlpha()) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, 85, it) }
                    }
                }
                made
            }
        }
    }

    private fun make(e: Entry, px: Int): Bitmap? {
        if (!e.location.isLocal) return sampled(e, px)
        val file = File(e.location.path)
        val size = Size(px, px)
        return when {
            e.extension == "pdf" -> pdf(file, px)
            e.extension == "apk" -> context.packageManager.getPackageArchiveInfo(file.path, 0)?.applicationInfo?.let {
                it.sourceDir = file.path
                it.publicSourceDir = file.path
                it.loadIcon(context.packageManager).toBitmap(px, px)
            }
            FileKind.of(e) == FileKind.IMAGE -> ThumbnailUtils.createImageThumbnail(file, size, null)
            FileKind.of(e) == FileKind.VIDEO -> ThumbnailUtils.createVideoThumbnail(file, size, null)
            else -> ThumbnailUtils.createAudioThumbnail(file, size, null)
        }
    }

    private fun sampled(e: Entry, px: Int): Bitmap? {
        val bytes = vfs[e.location].input(e.location).use { it.readBytes() }
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
        o.inJustDecodeBounds = false
        o.inSampleSize = maxOf(1, Integer.highestOneBit(maxOf(1, minOf(o.outWidth, o.outHeight) / px)))
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
    }

    private fun pdf(file: File, px: Int): Bitmap? = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
        PdfRenderer(fd).use { doc ->
            doc.openPage(0).use { page ->
                val scale = px.toFloat() / minOf(page.width, page.height)
                val w = (page.width * scale).toInt().coerceIn(1, px * 3)
                val h = (page.height * scale).toInt().coerceIn(1, px * 3)
                val bitmap = createBitmap(w, h)
                bitmap.eraseColor(Color.WHITE)
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                bitmap.setHasAlpha(false)
                bitmap
            }
        }
    }

    /** Keeps the disk cache from growing without end. */
    fun trim() {
        val files = folder.listFiles().orEmpty().sortedByDescending { it.lastModified() }
        var total = 0L
        for (f in files) {
            total += f.length()
            if (total > DISK_LIMIT) f.delete()
        }
    }

    private companion object {
        const val NETWORK_LIMIT = 12_000_000L
        const val DISK_LIMIT = 100_000_000L
    }
}
