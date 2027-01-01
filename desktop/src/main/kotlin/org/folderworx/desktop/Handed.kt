package org.folderworx.desktop

import org.folderworx.ops.Control
import org.folderworx.ops.Jobs
import org.folderworx.ops.Transfer
import org.folderworx.ops.Work
import org.folderworx.vfs.Location
import org.folderworx.vfs.Vfs
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CompletableFuture

/** Files from servers that were copied or dragged into other programs, which only take files on this computer. */
class Handed(private val folder: File, private val vfs: Vfs, private val jobs: Jobs) {
    private val coming = HashMap<List<Location>, Pair<Long, CompletableFuture<List<File>>>>()

    /** Asking for the same again soon gives the same copies. */
    @Synchronized
    fun fetch(items: List<Location>): CompletableFuture<List<File>> {
        coming.values.removeAll { (at, f) -> f.isCompletedExceptionally || f.isDone && System.nanoTime() - at > 30_000_000_000 }
        return coming.getOrPut(items) {
            val done = CompletableFuture<List<File>>()
            val dir = File(folder.makePrivateFolder(), UUID.randomUUID().toString()).apply { mkdir() }
            val title = if (items.size == 1) "“${items[0].name}”" else "${items.size} items"
            jobs.start(Work.Custom("Fetching $title for another program", emptyList(), aside = true, done = "") { c ->
                try {
                    Transfer(vfs, object : Control by c {
                        // Two with the same name, from different folders.
                        override fun conflict(source: org.folderworx.vfs.Entry, existing: org.folderworx.vfs.Entry) = org.folderworx.ops.Decision(org.folderworx.ops.Resolution.KEEP_BOTH)
                    }).copy(items, Location.local(dir.path)).also { o ->
                        if (o.failures.isEmpty()) done.complete(dir.listFiles().orEmpty().sortedBy { it.name }) else done.completeExceptionally(IOException(o.failures[0].reason))
                    }
                } catch (e: Exception) {
                    done.completeExceptionally(e)
                    throw e
                }
            })
            System.nanoTime() to done
        }.second
    }

    /** The other program may take a while to copy them, so they stay for a day. */
    fun tidy() { folder.listFiles()?.filter { it.lastModified() < System.currentTimeMillis() - 86_400_000 }?.forEach { it.deleteRecursively() } }
}
