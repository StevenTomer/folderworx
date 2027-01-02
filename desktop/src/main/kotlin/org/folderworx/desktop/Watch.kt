package org.folderworx.desktop

import java.io.IOException
import java.nio.file.FileSystems
import java.nio.file.Path
import java.nio.file.StandardWatchEventKinds.ENTRY_CREATE
import java.nio.file.StandardWatchEventKinds.ENTRY_DELETE
import java.nio.file.StandardWatchEventKinds.ENTRY_MODIFY
import java.nio.file.WatchKey

/** Tells when something in a folder changes. */
object Watch {
    private val service by lazy { FileSystems.getDefault().newWatchService().also { s -> Thread({ run(s) }, "folder watch").apply { isDaemon = true }.start() } }
    private val listeners = HashMap<WatchKey, MutableList<() -> Unit>>()

    private fun run(s: java.nio.file.WatchService) {
        while (true) {
            val key = s.take()
            // Our own unfinished files are nobody's business.
            val matters = key.pollEvents().any { (it.context() as? Path)?.toString()?.contains(".fwx") != true }
            key.reset()
            if (matters) synchronized(listeners) { listeners[key]?.toList().orEmpty() }.forEach { runCatching { it() } }
        }
    }

    /** Returns what ends it. Folders that can't be watched, as on some network drives, just stay as they are until refreshed. */
    fun start(path: String, changed: () -> Unit): () -> Unit {
        val listener = { changed() }
        val key = synchronized(listeners) {
            // The same folder gives the same key again.
            val k = try { org.folderworx.vfs.localFile(path).toPath().register(service, ENTRY_CREATE, ENTRY_DELETE, ENTRY_MODIFY) } catch (_: IOException) { return {} }
            listeners.getOrPut(k) { ArrayList() } += listener
            k
        }
        return {
            synchronized(listeners) {
                val l = listeners[key]
                if (l != null && l.remove(listener) && l.isEmpty()) { listeners.remove(key); key.cancel() }
            }
        }
    }
}
