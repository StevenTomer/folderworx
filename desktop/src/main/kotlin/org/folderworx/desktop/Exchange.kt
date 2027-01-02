package org.folderworx.desktop

import org.folderworx.ui.Clipboard
import org.folderworx.vfs.Location
import org.folderworx.vfs.file
import org.folderworx.vfs.shownPath
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.datatransfer.UnsupportedFlavorException
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** Files on their way to another program, in the ways that GNOME, KDE and others understand. */
class FilesTransfer private constructor(val original: Clipboard, private val bring: () -> List<File>) : Transferable {
    /** What comes from elsewhere is a copy, so taking it away would do nothing to the original. */
    private val cut = original.cut && original.items.all { it.isLocal }
    private val files by lazy { bring() }
    private val uris get() = files.map { it.toPath().toUri().toString().let { u -> if (u.endsWith("/")) u.dropLast(1) else u } }
    private val kinds: Map<DataFlavor, () -> Any> = linkedMapOf(
        DataFlavor.javaFileListFlavor to { files },
    ) + (if (Location.isWindows) mapOf(WINDOWS to { ByteArrayInputStream(byteArrayOf(if (cut) 2 else 1, 0, 0, 0)) }) else linkedMapOf(
        GNOME to { stream((listOf(if (cut) "cut" else "copy") + uris).joinToString("\n")) },
        URIS to { stream(uris.joinToString("") { "$it\r\n" }) },
        KDE to { stream(if (cut) "1" else "0") },
    )) + linkedMapOf<DataFlavor, () -> Any>(
        DataFlavor.stringFlavor to { original.items.joinToString("\n") { if (it.isLocal) shownPath(it.path) else it.toString() } },
    ) + if (Location.isWindows || original.items.all { it.isLocal }) emptyMap() else mapOf(HINT to { stream("secret") })
    private fun stream(s: String) = ByteArrayInputStream(s.toByteArray())
    override fun getTransferDataFlavors() = kinds.keys.toTypedArray()
    override fun isDataFlavorSupported(f: DataFlavor) = f in kinds
    override fun getTransferData(f: DataFlavor): Any = (kinds[f] ?: throw UnsupportedFlavorException(f))()

    companion object {
        val GNOME = DataFlavor("x-special/gnome-copied-files;class=java.io.InputStream")
        val URIS = DataFlavor("text/uri-list;class=java.io.InputStream")
        val KDE = DataFlavor("application/x-kde-cutselection;class=java.io.InputStream")
        /** Whether pasting moves or copies, as a number of four bytes. */
        val WINDOWS = DataFlavor("application/x-folderworx-dropeffect;class=java.io.InputStream")
        /** Clipboard histories otherwise fetch everything at once, even if nobody wants to paste it. */
        private val HINT = DataFlavor("x-kde-passwordManagerHint/secret;class=java.io.InputStream")

        /** Files from servers are only fetched when another program wants to have them. */
        fun of(c: Clipboard, fetch: ((List<Location>) -> CompletableFuture<List<File>>)?): FilesTransfer = FilesTransfer(c) {
            val away = c.items.filter { !it.isLocal }
            val here = c.items.filter { it.isLocal }.map { it.file }
            // The other program gives up after a while. What is fetched by then is there for the next try.
            here + if (away.isEmpty()) emptyList() else try { fetch!!(away).get(20, TimeUnit.SECONDS) } catch (e: Exception) { throw java.io.IOException("The files are not here yet.", e) }
        }

        init {
            // Otherwise Java hides what other programs offer under these names.
            (java.awt.datatransfer.SystemFlavorMap.getDefaultFlavorMap() as? java.awt.datatransfer.SystemFlavorMap)?.let { m ->
                if (Location.isWindows) { m.addFlavorForUnencodedNative("Preferred DropEffect", WINDOWS); m.addUnencodedNativeForFlavor(WINDOWS, "Preferred DropEffect"); return@let }
                m.addFlavorForUnencodedNative("x-kde-passwordManagerHint", HINT); m.addUnencodedNativeForFlavor(HINT, "x-kde-passwordManagerHint")
                for (f in listOf(GNOME, KDE)) { m.addFlavorForUnencodedNative("${f.primaryType}/${f.subType}", f); m.addUnencodedNativeForFlavor(f, "${f.primaryType}/${f.subType}") }
            }
        }

        private fun text(t: Transferable, f: DataFlavor) = runCatching { if (t.isDataFlavorSupported(f)) (t.getTransferData(f) as InputStream).use { it.readBytes().decodeToString().trimEnd('\u0000') } else null }.getOrNull()

        /** The files another program is offering. Null if it offers something else. */
        fun read(t: Transferable): Clipboard? {
            (t as? FilesTransfer)?.let { return it.original }
            val files = runCatching { if (t.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) (t.getTransferData(DataFlavor.javaFileListFlavor) as List<*>).filterIsInstance<File>() else null }.getOrNull()
                ?: (text(t, URIS) ?: text(t, GNOME)?.substringAfter('\n'))?.lines()?.mapNotNull { l -> runCatching { File(java.net.URI(l.trim()).also { require(it.scheme == "file") }.path) }.getOrNull() }
            if (files.isNullOrEmpty()) return null
            val cut = text(t, GNOME)?.startsWith("cut") == true || text(t, KDE)?.startsWith("1") == true || Location.isWindows && text(t, WINDOWS)?.firstOrNull() == '\u0002'
            return Clipboard(files.map { Location.local(it.path) }, cut)
        }
    }
}

object SystemClipboard {
    private val board by lazy { runCatching { Toolkit.getDefaultToolkit().systemClipboard }.getOrNull() }
    fun offer(c: Clipboard?, fetch: ((List<Location>) -> CompletableFuture<List<File>>)? = null) {
        runCatching {
            if (c == null) board?.setContents(java.awt.datatransfer.StringSelection(""), null)
            else board?.setContents(FilesTransfer.of(c, fetch), null)
        }
    }
    fun files(): Clipboard? = runCatching { board?.getContents(null)?.let(FilesTransfer::read) }.getOrNull()
}
