package org.folderworx.desktop

import org.folderworx.integration.Mime
import java.io.File
import java.util.concurrent.TimeUnit

/** Uses pictures that the desktop has made before, and the programs that it makes them with. */
object LinuxPainter : Painter {
    override val documents = setOf("pdf", "epub", "odt", "ods", "odp", "djvu", "ps")
    override fun draw(path: String, modified: Long, px: Int, folder: File) = (ready(path, modified) ?: foreign(path, folder))?.let { Pictures.small(it, px) }

    /** One that the desktop has made before. */
    private fun ready(path: String, modified: Long): ByteArray? {
        val name = Pictures.hex("MD5", File(path).toPath().toUri().toString()) + ".png"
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
    private fun foreign(path: String, folder: File): ByteArray? {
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
}
