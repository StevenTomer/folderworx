package org.folderworx

import org.folderworx.ops.Control
import org.folderworx.ops.Decision
import org.folderworx.ops.RenamePlan
import org.folderworx.ops.Resolution
import org.folderworx.ops.Transfer
import org.folderworx.ops.Trash
import org.folderworx.vfs.Entry
import org.folderworx.vfs.FileSystem
import org.folderworx.vfs.LocalFileSystem
import org.folderworx.vfs.Location
import org.folderworx.vfs.Vfs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CancellationException

class TransferTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var a: File
    private lateinit var b: File
    private val local = LocalFileSystem()

    /** The same disk under another scheme, so moves have to copy and delete, with faults on demand. */
    private class Other(val fs: LocalFileSystem) : FileSystem by fs {
        var failAfter = Long.MAX_VALUE
        var loseBytes = false
        private fun l(x: Location) = x.copy(scheme = Location.LOCAL)
        override fun list(dir: Location, onBatch: (List<Entry>) -> Unit) =
            fs.list(l(dir)) { b -> onBatch(b.map { it.copy(location = it.location.copy(scheme = "other")) }) }
        override fun stat(location: Location) = fs.stat(l(location))?.copy(location = location)
        override fun output(location: Location, size: Long) = output(location)
        override fun output(location: Location): OutputStream {
            val out = fs.output(l(location))
            var n = 0L
            return object : OutputStream() {
                override fun write(b: Int) = write(byteArrayOf(b.toByte()))
                override fun write(b: ByteArray, off: Int, len: Int) {
                    n += len
                    if (n > failAfter) throw IOException("connection lost")
                    out.write(b, off, if (loseBytes) len - 1 else len)
                }
                override fun close() = out.close()
            }
        }
    }

    private val other = Other(local)
    private val vfs = Vfs().register(Location.LOCAL, local).register("other", other)

    @Before fun setUp() {
        a = tmp.newFolder("a")
        b = tmp.newFolder("b")
    }

    private fun File.loc(scheme: String = Location.LOCAL) = Location.local(path).copy(scheme = scheme)
    private fun File.put(name: String, text: String = name) = File(this, name).apply { parentFile!!.mkdirs(); writeText(text) }
    private fun run(answer: Resolution = Resolution.SKIP) = Transfer(vfs, object : Control {
        override fun conflict(source: Entry, existing: Entry) = Decision(answer)
    })
    private fun File.tree() = walkTopDown().filter { it != this }.map { it.relativeTo(this).invariantSeparatorsPath }.sorted().toList()

    @Test fun copiesTreesAndKeepsTimes() {
        a.put("d/x/1.txt").setLastModified(1_000_000_000_000)
        a.put("d/2.txt")
        val o = run().copy(listOf(File(a, "d").loc()), b.loc("other"))
        assertTrue(o.failures.toString(), o.failures.isEmpty())
        assertEquals(listOf("d", "d/2.txt", "d/x", "d/x/1.txt"), b.tree())
        assertEquals(1_000_000_000_000, File(b, "d/x/1.txt").lastModified())
        assertEquals(4, a.tree().size)
    }

    @Test fun movesAcrossByCopyThenDelete() {
        a.put("d/x/1.txt")
        val o = run().move(listOf(File(a, "d").loc()), b.loc("other"))
        assertTrue(o.failures.isEmpty())
        assertEquals(emptyList<String>(), a.tree())
        assertEquals("d/x/1.txt", File(b, "d/x/1.txt").readText())
    }

    @Test fun lostConnectionKeepsTheSourceAndLeavesNoHalfFile() {
        a.put("big", "x".repeat(1_000_000))
        other.failAfter = 300_000
        val o = run().move(listOf(File(a, "big").loc()), b.loc("other"))
        assertEquals("connection lost", o.failures.single().reason)
        assertEquals(1_000_000, File(a, "big").length())
        assertEquals(emptyList<String>(), b.tree())
    }

    @Test fun shortCopyIsNoticed() {
        a.put("f", "hello")
        other.loseBytes = true
        assertEquals(1, run().move(listOf(File(a, "f").loc()), b.loc("other")).failures.size)
        assertTrue(File(a, "f").exists())
        assertEquals(emptyList<String>(), b.tree())
    }

    @Test fun failedReplaceKeepsTheOldFile() {
        a.put("f", "new"); b.put("f", "old")
        other.failAfter = 1
        assertEquals(1, run(Resolution.REPLACE).copy(listOf(File(a, "f").loc()), b.loc("other")).failures.size)
        assertEquals("old", File(b, "f").readText())
        assertEquals(listOf("f"), b.tree())
    }

    @Test fun conflicts() {
        fun reset() { a.put("f.txt", "new").setLastModified(2_000_000); b.deleteRecursively(); b.mkdir(); b.put("f.txt", "old").setLastModified(9_000_000) }
        fun go(r: Resolution) { reset(); run(r).copy(listOf(File(a, "f.txt").loc()), b.loc()) }
        go(Resolution.SKIP); assertEquals("old", File(b, "f.txt").readText())
        go(Resolution.REPLACE_OLDER); assertEquals("old", File(b, "f.txt").readText())
        go(Resolution.REPLACE); assertEquals("new", File(b, "f.txt").readText()); assertEquals(listOf("f.txt"), b.tree())
        go(Resolution.KEEP_BOTH); assertEquals(listOf("f (2).txt", "f.txt"), b.tree())
    }

    @Test fun skippedChildKeepsItsSourceFolderOnMove() {
        a.put("d/same", "new"); a.put("d/fresh"); b.put("d/same", "old")
        run(Resolution.SKIP).move(listOf(File(a, "d").loc()), b.loc())
        assertEquals(listOf("d", "d/same"), a.tree())
        assertEquals("old", File(b, "d/same").readText())
        assertTrue(File(b, "d/fresh").exists())
    }

    @Test fun folderIntoItselfIsRefused() {
        a.put("d/e/f")
        assertEquals(1, run().move(listOf(File(a, "d").loc()), File(a, "d/e").loc()).failures.size)
        assertEquals(1, run().copy(listOf(File(a, "d").loc()), File(a, "d").loc()).failures.size)
        assertEquals(listOf("d", "d/e", "d/e/f"), a.tree())
    }

    @Test fun copyInPlaceMakesADuplicate() {
        a.put("f.txt")
        run().copy(listOf(File(a, "f.txt").loc()), a.loc())
        assertEquals(listOf("f (2).txt", "f.txt"), a.tree())
        run().move(listOf(File(a, "f.txt").loc()), a.loc())
        assertEquals(listOf("f (2).txt", "f.txt"), a.tree())
    }

    @Test fun deleteNeverFollowsLinks() {
        b.put("keep")
        a.put("d/x")
        java.nio.file.Files.createSymbolicLink(File(a, "d/link").toPath(), b.toPath())
        assertTrue(run().delete(listOf(File(a, "d").loc())).failures.isEmpty())
        assertEquals(emptyList<String>(), a.tree())
        assertEquals(listOf("keep"), b.tree())
    }

    @Test fun cancelMidMoveKeepsTheSource() {
        a.put("big", "x".repeat(2_000_000))
        var calls = 0
        val t = Transfer(vfs, object : Control { override fun checkpoint() { if (++calls > 5) throw CancellationException() } })
        assertTrue(runCatching { t.move(listOf(File(a, "big").loc()), b.loc("other")) }.exceptionOrNull() is CancellationException)
        assertEquals(2_000_000, File(a, "big").length())
        assertEquals(emptyList<String>(), b.tree())
    }

    @Test fun trashAndRestore() {
        val trash = org.folderworx.ops.FolderTrash(local) { listOf(Location.local(tmp.root.path).path) }
        val f = a.put("d/f", "data")
        val t = trash.put(File(a, "d").loc())
        assertFalse(f.exists())
        val listed = trash.list().single()
        assertEquals(t.original, listed.original)
        a.put("d/other")
        assertEquals("d (2)", trash.restore(listed).name)
        assertEquals("data", File(a, "d (2)/f").readText())
        assertTrue(trash.list().isEmpty())
        assertFalse(trash.covers(tmp.root.loc()))
        assertNull(runCatching { trash.put(File(a, "none").loc()) }.getOrNull())
        assertNotNull(trash)
    }

    @Test fun batchNames() {
        val e = listOf("a.jpg", "b $1.jpg").map { Entry(Location.local("/x").child(it), false) }
        assertEquals(listOf("Trip 1.jpg", "Trip 2.jpg"), RenamePlan("Trip {n}").preview(e).map { it.second })
        assertEquals(listOf("a.jpg", "c $1.jpg"), RenamePlan(find = "b", replace = "c").preview(e).map { it.second })
        assertNotNull(RenamePlan.problem(RenamePlan("same").preview(e), emptySet()))
        assertNotNull(RenamePlan.problem(RenamePlan("Trip {n}").preview(e), setOf("trip 1.JPG")))
        assertNull(RenamePlan.problem(RenamePlan("Trip {n}").preview(e), setOf("z")))
    }
}
