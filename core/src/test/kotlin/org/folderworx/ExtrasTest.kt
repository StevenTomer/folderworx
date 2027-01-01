package org.folderworx

import org.folderworx.archive.ArchiveIndex
import org.folderworx.archive.ArchiveNames
import org.folderworx.archive.RawItem
import org.folderworx.compare.Action
import org.folderworx.compare.Compare
import org.folderworx.compare.Difference
import org.folderworx.compare.SyncPlan
import org.folderworx.ops.Control
import org.folderworx.text.LineEnd
import org.folderworx.text.TextFile
import org.folderworx.usage.Usage
import org.folderworx.vfs.LocalFileSystem
import org.folderworx.vfs.Location
import org.folderworx.vfs.Vfs
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.charset.Charset
import java.nio.file.Files

class ExtrasTest {
    private val vfs = Vfs().register(Location.LOCAL, LocalFileSystem())
    private val tmp: File = Files.createTempDirectory("fwx").toFile()
    private fun loc(f: File) = Location.local(f.path)
    private fun put(path: String, text: String, time: Long = 1_700_000_000_000) = File(tmp, path).apply { parentFile!!.mkdirs(); writeText(text); setLastModified(time) }

    private fun raw(i: Int, name: String, dir: Boolean = false, bytes: ByteArray = name.toByteArray(), known: Boolean = true) =
        RawItem(i, bytes, name.takeIf { known }, dir, false, 1, 0, false)

    @Test fun archivesCantReachOutside() {
        val x = ArchiveIndex.build(listOf(raw(0, "../../etc/passwd"), raw(1, "a/../../b"), raw(2, "/abs/file"), raw(3, "./ok/x.txt"), raw(4, "deep/er/y")))
        assertEquals(2, x.unsafe)
        assertEquals(setOf("/", "/abs", "/abs/file", "/ok", "/ok/x.txt", "/deep", "/deep/er", "/deep/er/y"), x.items.keys)
        assertTrue(x.items["/deep/er"]!!.isDir)
        assertEquals(setOf("/abs", "/ok", "/deep"), x.children["/"]!!.map { it.path }.toSet())
    }

    @Test fun aNameIsEitherFileOrFolder() {
        val x = ArchiveIndex.build(listOf(raw(0, "a"), raw(1, "a/b")))
        assertTrue(x.items["/a"]!!.isDir)
        assertEquals(1, x.children["/a"]!!.size)
    }

    @Test fun oldArchiveNames() {
        val cp = Charset.forName("windows-1251")
        val name = "Документы и фотографии с отдыха/Письмо.txt"
        val x = ArchiveIndex.build(listOf(raw(0, name, bytes = name.toByteArray(cp), known = false)))
        assertTrue(x.items.containsKey("/$name"))
        assertTrue(ArchiveNames.isSingleFile("notes.txt.gz"))
        assertFalse(ArchiveNames.isSingleFile("x.tar.GZ"))
        assertFalse(ArchiveNames.isSingleFile("x.tgz"))
        assertEquals("x", ArchiveNames.withoutExtension("x.tar.gz"))
    }

    @Test fun textComesBackTheSame() {
        val samples = listOf(
            "a\r\nb\r\nc".toByteArray(), "ä\nö".toByteArray(), ByteArray(0),
            byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "mit BOM".toByteArray(),
            byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "weit".toByteArray(Charsets.UTF_16LE),
            "Fünf Bücher über Österreich".toByteArray(Charset.forName("windows-1252")),
            "mixed\r\nends\nhere\r".toByteArray(),
        )
        for (b in samples) { val t = TextFile.decode(b); assertArrayEquals(b, t.encode(t.text)) }
        assertEquals("Fünf Bücher über Österreich", TextFile.decode(samples[5]).text)
        assertEquals(LineEnd.CRLF, TextFile.decode(samples[0]).lineEnd)
        assertNull(TextFile.decode("ü".toByteArray(Charsets.ISO_8859_1), Charsets.ISO_8859_1).encode("日本"))
        assertTrue(TextFile.decode(byteArrayOf(1, 0, 2)).binary)
    }

    @Test fun bigTextIsCutBetweenCharacters() {
        val b = "é".repeat(50).toByteArray()
        assertEquals(50, TextFile.cut(b, 51, Charsets.UTF_8, false))
        assertEquals(50, TextFile.cut(b, 50, Charsets.UTF_8, false))
        val lines = "one\ntwo\nthr".toByteArray()
        assertEquals(8, TextFile.cut(lines, lines.size, Charsets.UTF_8, false))
    }

    @Test fun compareAndSync() {
        put("l/same", "1"); put("r/same", "1", 1_700_000_001_500)
        put("l/new", "22", 1_700_000_100_000); put("r/new", "1")
        put("l/old", "1"); put("r/old", "22", 1_700_000_100_000)
        put("l/sub/only", "x"); put("r/sub/extra", "y"); put("l/tree/a/b", "z")
        put("l/quiet", "abc"); put("r/quiet", "abd")
        val l = loc(File(tmp, "l")); val r = loc(File(tmp, "r"))
        fun compare(content: Boolean = false) = Compare(vfs, object : Control {}).run(l, r, content, true)
        val c = compare()
        assertEquals(
            mapOf("same" to Difference.SAME, "new" to Difference.LEFT_NEWER, "old" to Difference.RIGHT_NEWER, "sub/only" to Difference.ONLY_LEFT,
                "sub/extra" to Difference.ONLY_RIGHT, "tree" to Difference.ONLY_LEFT, "quiet" to Difference.SAME),
            c.pairs.associate { it.path to it.difference },
        )
        assertEquals(Difference.DIFFERENT, compare(true).pairs.first { it.path == "quiet" }.difference)

        val careful = SyncPlan.make(c, l, r, toRight = true, deleteExtras = false, overwriteNewer = false)
        assertEquals(mapOf("new" to Action.REPLACE, "sub/only" to Action.ADD, "tree" to Action.ADD), careful.steps.associate { it.path to it.action })
        val o = careful.run(vfs, object : Control {}) { throw AssertionError("nothing is to be deleted") }
        assertEquals(emptyList<Any>(), o.failures)
        assertEquals("22", File(tmp, "r/new").readText())
        assertEquals("22", File(tmp, "r/old").readText())
        assertTrue(File(tmp, "r/sub/extra").exists())
        assertEquals("z", File(tmp, "r/tree/a/b").readText())

        val full = SyncPlan.make(compare(), l, r, toRight = true, deleteExtras = true, overwriteNewer = true)
        assertEquals(emptyList<Any>(), full.run(vfs, object : Control {}) { File(it.path).delete() }.failures)
        assertTrue(compare().pairs.all { it.difference == Difference.SAME })
        assertEquals("1", File(tmp, "l/old").readText())
    }

    @Test fun usageAddsUp() {
        put("u/a/big", "x".repeat(10_000)); put("u/a/b/mid", "x".repeat(5000)); put("u/tiny", "x")
        val u = Usage(vfs, loc(File(tmp, "u"))).apply { scan {} }
        assertEquals(15_001, u.bytes)
        assertEquals(listOf("a" to 15_000L), u.inside(u.root).map { it.entry.name to it.bytes })
        assertEquals(1, u.smallFiles(u.root))
        assertEquals("big", u.largest().first().name)
        assertEquals(2, u.of(u.root.child("a")).files)
    }
}
