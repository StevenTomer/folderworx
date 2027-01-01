package org.folderworx.desktop

import org.folderworx.ui.Clipboard
import org.folderworx.vfs.Location
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.datatransfer.UnsupportedFlavorException
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream

/** Files on their way to another program, in the ways that GNOME, KDE and others understand. */
class FilesTransfer(val files: List<File>, val cut: Boolean) : Transferable {
    private val uris = files.map { it.toPath().toUri().toString().let { u -> if (u.endsWith("/")) u.dropLast(1) else u } }
    private val kinds: Map<DataFlavor, () -> Any> = linkedMapOf(
        DataFlavor.javaFileListFlavor to { files },
        GNOME to { stream((listOf(if (cut) "cut" else "copy") + uris).joinToString("\n")) },
        URIS to { stream(uris.joinToString("") { "$it\r\n" }) },
        KDE to { stream(if (cut) "1" else "0") },
        DataFlavor.stringFlavor to { files.joinToString("\n") { it.path } },
    )
    private fun stream(s: String) = ByteArrayInputStream(s.toByteArray())
    override fun getTransferDataFlavors() = kinds.keys.toTypedArray()
    override fun isDataFlavorSupported(f: DataFlavor) = f in kinds
    override fun getTransferData(f: DataFlavor): Any = (kinds[f] ?: throw UnsupportedFlavorException(f))()

    companion object {
        val GNOME = DataFlavor("x-special/gnome-copied-files;class=java.io.InputStream")
        val URIS = DataFlavor("text/uri-list;class=java.io.InputStream")
        val KDE = DataFlavor("application/x-kde-cutselection;class=java.io.InputStream")

        init {
            // Otherwise Java hides what other programs offer under these names.
            (java.awt.datatransfer.SystemFlavorMap.getDefaultFlavorMap() as? java.awt.datatransfer.SystemFlavorMap)?.let { m ->
                for (f in listOf(GNOME, KDE)) { m.addFlavorForUnencodedNative("${f.primaryType}/${f.subType}", f); m.addUnencodedNativeForFlavor(f, "${f.primaryType}/${f.subType}") }
            }
        }

        private fun text(t: Transferable, f: DataFlavor) = runCatching { if (t.isDataFlavorSupported(f)) (t.getTransferData(f) as InputStream).use { it.readBytes().decodeToString().trimEnd('\u0000') } else null }.getOrNull()

        /** The files another program is offering. Null if it offers something else. */
        fun read(t: Transferable): Clipboard? {
            val files = runCatching { if (t.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) (t.getTransferData(DataFlavor.javaFileListFlavor) as List<*>).filterIsInstance<File>() else null }.getOrNull()
                ?: (text(t, URIS) ?: text(t, GNOME)?.substringAfter('\n'))?.lines()?.mapNotNull { l -> runCatching { File(java.net.URI(l.trim()).also { require(it.scheme == "file") }.path) }.getOrNull() }
            if (files.isNullOrEmpty()) return null
            val cut = text(t, GNOME)?.startsWith("cut") == true || text(t, KDE)?.startsWith("1") == true
            return Clipboard(files.map { Location.local(it.path) }, cut)
        }
    }
}

object SystemClipboard {
    private val board by lazy { runCatching { Toolkit.getDefaultToolkit().systemClipboard }.getOrNull() }
    /** Files from servers can't be given to other programs this way; those stay inside the app. */
    fun offer(c: Clipboard?) {
        runCatching {
            if (c == null) board?.setContents(java.awt.datatransfer.StringSelection(""), null)
            else if (c.items.all { it.isLocal }) board?.setContents(FilesTransfer(c.items.map { File(it.path) }, c.cut), null)
            // So that older files there are not taken for these.
            else board?.setContents(java.awt.datatransfer.StringSelection(c.items.joinToString("\n")), null)
        }
    }
    fun files(): Clipboard? = runCatching { board?.getContents(null)?.let(FilesTransfer::read) }.getOrNull()
}
