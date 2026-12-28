package org.folderworx.data

import android.os.FileObserver
import java.io.File

/**
 * Tells when something in a folder changes. Android keeps a single watch per folder for the whole app,
 * so if two views each had their own observer, the first to stop would silence the other.
 */
object FolderWatch {
    private class Watched(path: String) {
        val listeners = LinkedHashSet<() -> Unit>()
        val observer = object : FileObserver(File(path), CREATE or DELETE or MOVED_FROM or MOVED_TO or CLOSE_WRITE) {
            override fun onEvent(event: Int, name: String?) {
                // Our own unfinished files are nobody's business.
                if (name?.contains(".fwx") == true && event and MOVED_TO == 0) return
                synchronized(FolderWatch) { listeners.toList() }.forEach { it() }
            }
        }
    }

    private val folders = HashMap<String, Watched>()

    /** Returns what ends it. */
    fun start(path: String, changed: () -> Unit): () -> Unit = synchronized(this) {
        // Not the caller's own object, in case it is used twice.
        val listener = { changed() }
        val w = folders.getOrPut(path) { Watched(path).also { it.observer.startWatching() } }
        w.listeners += listener
        val stop: () -> Unit = {
            synchronized(this) {
                if (w.listeners.remove(listener) && w.listeners.isEmpty()) {
                    w.observer.stopWatching()
                    folders.remove(path, w)
                }
            }
        }
        stop
    }
}
