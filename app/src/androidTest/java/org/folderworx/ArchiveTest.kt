package org.folderworx

import androidx.test.platform.app.InstrumentationRegistry
import org.folderworx.archive.AndroidArchives
import org.folderworx.archive.ArchiveFileSystem
import org.folderworx.archive.ArchiveLocked
import org.folderworx.archive.Packing
import org.folderworx.ops.Control
import org.folderworx.ops.Outcome
import org.folderworx.vfs.LocalFileSystem
import org.folderworx.vfs.Location
import org.folderworx.vfs.Vfs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.security.MessageDigest

class ArchiveTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val assets = InstrumentationRegistry.getInstrumentation().context.assets
    private val dir = File(context.cacheDir, "archive-test")
    private val vfs = Vfs().register(Location.LOCAL, LocalFileSystem())
    private val archives = ArchiveFileSystem(vfs, File(context.cacheDir, "archive-test-unpacked"), AndroidArchives).also { vfs.register(Location.ARCHIVE, it) }
    private val packing = Packing(vfs, archives)
    private val none = object : Control {}
    private val bigHash = "689ee8f9f3f1747f0a2315f7a5a9774824428f88a269ae58b7b2884bcbf8af31"

    @Before fun clean() { dir.deleteRecursively(); dir.mkdirs() }

    private fun sample(name: String): Location {
        val f = File(dir, name)
        // The build tools unpack anything called .gz.
        assets.open(if (name.endsWith(".gz")) name + "_" else name).use { i -> f.outputStream().use { i.copyTo(it) } }
        return Location.local(f.path)
    }

    private fun hash(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
    private fun ok(o: Outcome) = assertEquals(emptyList<Any>(), o.failures)
    private fun at(l: Location, path: String) = ArchiveFileSystem.root(l).copy(path = path)

    private fun checkTree(archive: Location) {
        val fs = archives
        assertEquals(archive.name, setOf("a.txt", "sub"), fs.index(archive).children["/tree"]!!.map { it.path.substringAfterLast('/') }.toSet())
        assertEquals("hello\n", fs.input(at(archive, "/tree/a.txt")).use { it.readBytes() }.decodeToString())
        val o = packing.extractAll(archive, Location.local(dir.path), none)
        ok(o)
        val out = File(o.created.single().path, "tree")
        assertEquals(archive.name, bigHash, hash(File(out, "sub/big.txt").readBytes()))
        assertEquals("x\n", File(out, "sub/ü 1.txt").readText())
        assertTrue(File(out, "a.txt").lastModified() > 1_600_000_000_000)
        assertFalse(out.walk().any { it.name.contains("fwx") })
    }

    @Test fun commonFormats() = listOf("plain.zip", "plain.7z", "plain.tar.gz", "plain.tar.zst", "plain.txz").forEach { checkTree(sample(it)) }

    @Test fun passwords() {
        for (name in listOf("crypt.zip", "aes.zip")) {
            val l = sample(name)
            assertTrue(archives.needsPassword(l))
            assertTrue(name, runCatching { archives.input(at(l, "/tree/a.txt")).use { it.readBytes() } }.exceptionOrNull() is ArchiveLocked)
            archives.setPassword(l, "wrong")
            assertTrue(archives.needsPassword(l))
            archives.setPassword(l, "secret")
            assertFalse(archives.needsPassword(l))
            checkTree(l)
        }
    }

    @Test fun unsupportedEncryptionSaysSo() {
        for (name in listOf("crypt.7z", "test_read_format_rar5_encrypted.rar", "test_read_format_rar_encryption_data.rar")) {
            val l = sample(name)
            val e = runCatching {
                val files = archives.index(l).items.values.filter { !it.isDir }
                archives.setPassword(l, "secret")
                files.forEach { i -> archives.input(at(l, i.path)).use { it.readBytes() } }
            }.exceptionOrNull()
            assertTrue("$name: $e", e is IOException && e !is ArchiveLocked && "not supported" in e.message.orEmpty())
        }
    }

    @Test fun rar() {
        val four = sample("test_read_format_rar.rar")
        assertEquals("test text document\r\n", archives.input(at(four, "/testdir/test.txt")).use { it.readBytes() }.decodeToString())
        val five = sample("test_read_format_rar5_compressed.rar")
        val i = archives.index(five).items.values.single { !it.isDir }
        assertEquals(i.size, archives.input(at(five, i.path)).use { it.readBytes() }.size.toLong())
    }

    @Test fun singleCompressedFile() {
        val l = sample("a.txt.gz")
        assertEquals("hello\n", archives.input(at(l, "/a.txt")).use { it.readBytes() }.decodeToString())
        ok(packing.extractSome(l, listOf("/a.txt"), Location.local(dir.path), none))
        assertEquals("hello\n", File(dir, "a.txt").readText())
    }

    @Test fun nestedAndRandomAccess() {
        val inner = at(sample("nested.zip"), "/inner.tgz")
        checkTree(inner)
        archives.open(at(inner, "/tree/a.txt")).use { h ->
            val b = ByteArray(3)
            assertEquals(3, h.read(2, b, 0, 3))
            assertEquals("llo", b.decodeToString())
        }
    }

    @Test fun badArchives() {
        val evil = packing.extractAll(sample("evil.zip"), Location.local(dir.path), none)
        assertEquals(1, evil.failures.size)
        assertEquals(listOf("ok.txt"), File(evil.created.single().path).list()!!.toList())
        val broken = sample("broken.zip")
        val o = runCatching { packing.extractAll(broken, Location.local(dir.path), none) }
        assertTrue(o.exceptionOrNull() is IOException || o.getOrThrow().failures.isNotEmpty())
        assertFalse(dir.walk().any { it.name == "big.txt" && hash(it.readBytes()) != bigHash })
        File(dir, "text.zip").writeText("this is no archive")
        assertTrue(runCatching { archives.index(Location.local("$dir/text.zip")) }.exceptionOrNull() is IOException)
    }

    /** A file with two names is stored once. The second one must not come out empty. */
    @Test fun twoNamesForOneFile() {
        val l = sample("twin.tar")
        for (n in listOf("a.txt", "twin.txt", "link")) assertEquals(n, "hello\n", archives.input(at(l, "/t/$n")).use { it.readBytes() }.decodeToString())
        val o = packing.extractAll(l, Location.local(dir.path), none)
        assertEquals(listOf("link"), o.failures.map { it.location.name })
        val out = File(o.created.single().path, "t")
        assertEquals(listOf("a.txt", "twin.txt"), out.list()!!.sorted())
        assertEquals("hello\n", File(out, "twin.txt").readText())
    }

    @Test fun zipRoundTrip() {
        val first = packing.extractAll(sample("plain.zip"), Location.local(dir.path), none).created.single()
        val o = packing.zip(listOf(first.child("tree")), Location.local("$dir/made.zip"), none)
        ok(o)
        checkTree(o.created.single())
        // Never over an existing file.
        assertEquals("made (2).zip", packing.zip(listOf(first), Location.local("$dir/made.zip"), none).created.single().name)
    }
}
