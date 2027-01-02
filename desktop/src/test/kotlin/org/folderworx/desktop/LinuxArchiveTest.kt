package org.folderworx.desktop

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import org.folderworx.archive.ArchiveFileSystem
import org.folderworx.archive.ArchiveLocked
import org.folderworx.archive.Packing
import org.folderworx.ops.Control
import org.folderworx.ops.Outcome
import org.folderworx.vfs.Location
import org.folderworx.vfs.Vfs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The same checks as on Android, with the libarchive of this system. */
class LinuxArchiveTest {
    private val dir = Files.createTempDirectory("fwx-out").toFile()
    private val cache = Files.createTempDirectory("fwx-cache").toFile()
    private val vfs = Vfs().register(Location.LOCAL, LinuxFileSystem())
    private val archives = ArchiveFileSystem(vfs, cache, NativeArchives).also { vfs.register(Location.ARCHIVE, it) }
    private val packing = Packing(vfs, archives)
    private val none = object : Control {}
    private val bigHash = "689ee8f9f3f1747f0a2315f7a5a9774824428f88a269ae58b7b2884bcbf8af31"

    @After fun clean() { dir.deleteRecursively(); cache.deleteRecursively() }

    private fun sample(name: String): Location {
        val f = File(dir, name)
        // The build tools unpack anything called .gz.
        File(System.getProperty("folderworx.samples") ?: "../app/src/androidTest/assets", if (name.endsWith(".gz")) name + "_" else name).inputStream().use { i -> f.outputStream().use { i.copyTo(it) } }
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

    private fun run(vararg c: String) = assertEquals(0, ProcessBuilder(*c).directory(dir).redirectErrorStream(true).start().also { it.inputStream.readBytes() }.waitFor())

    @Test fun linksAndPrograms() {
        org.junit.Assume.assumeFalse(Location.isWindows) // It has no marks for programs, and links only for administrators.
        File(dir, "t/bin").mkdirs()
        File(dir, "t/bin/tool").apply { writeText("#!/bin/sh\necho hi\n"); setExecutable(true) }
        File(dir, "t/plain.txt").writeText("text")
        run("ln", "t/bin/tool", "t/twin"); run("ln", "-s", "bin/tool", "t/inside"); run("ln", "-s", "../../etc", "t/outside"); run("ln", "-s", "/etc/passwd", "t/absolute"); run("ln", "-s", "bin", "t/folder")
        run("tar", "czf", "t.tar.gz", "t")
        val l = Location.local("$dir/t.tar.gz")
        for (n in listOf("bin/tool", "twin", "inside")) assertEquals(n, "#!/bin/sh\necho hi\n", archives.input(at(l, "/t/$n")).use { it.readBytes() }.decodeToString())
        assertTrue(runCatching { archives.input(at(l, "/t/absolute")) }.exceptionOrNull() is IOException)
        val o = packing.extractAll(l, Location.local(dir.path), none)
        assertEquals(setOf("outside", "absolute"), o.failures.map { it.location.name }.toSet())
        val out = File(o.created.single().path, "t")
        assertEquals(setOf("bin", "plain.txt", "twin", "inside", "folder"), out.list()!!.toSet())
        assertEquals("bin/tool", Files.readSymbolicLink(File(out, "inside").toPath()).toString())
        for (n in listOf("bin/tool", "twin")) { assertTrue(n, File(out, n).canExecute()); assertEquals(18, File(out, n).length()) }
        assertFalse(File(out, "plain.txt").canExecute())
        // Only the second name of a file.
        File(dir, "one").mkdir()
        ok(packing.extractSome(l, listOf("/t/twin", "/t/bin/tool").sorted().takeLast(1), Location.local("$dir/one"), none))
        assertEquals(18, File(dir, "one/twin").length())

        // Through a ZIP and back, also with another program.
        val z = packing.zip(listOf(Location.local(out.path)), Location.local("$dir/made.zip"), none)
        assertEquals(listOf("folder"), z.failures.map { it.location.name })
        val again = packing.extractAll(z.created.single(), Location.local(dir.path), none).also(::ok)
        assertTrue(File(again.created.single().path, "t/bin/tool").canExecute())
        assertFalse(File(again.created.single().path, "t/plain.txt").canExecute())
        run("python3", "-c", "import zipfile; z=zipfile.ZipFile('made.zip'); assert z.testzip() is None; assert z.getinfo('t/bin/tool').external_attr>>16==0o100755; assert z.getinfo('t/plain.txt').external_attr>>16==0o100644; assert z.getinfo('t/bin/').is_dir()")
    }

    @Test fun zipRoundTrip() {
        val first = packing.extractAll(sample("plain.zip"), Location.local(dir.path), none).created.single()
        val o = packing.zip(listOf(first.child("tree")), Location.local("$dir/made.zip"), none)
        ok(o)
        checkTree(o.created.single())
        // Never over an existing file.
        assertEquals("made (2).zip", packing.zip(listOf(first), Location.local("$dir/made.zip"), none).created.single().name)
    }

    /** From before everyone used UTF-8. A wrong letter is fine, a missing file is not. */
    @Test fun oldNames() {
        val name = byteArrayOf('M'.code.toByte(), 0x81.toByte()) + "ll.txt".toByteArray() // "Müll.txt", as DOS wrote it
        val tar = ByteArray(2048)
        name.copyInto(tar); "0000644".toByteArray().copyInto(tar, 100); "00000000002".toByteArray().copyInto(tar, 124); "00000000000".toByteArray().copyInto(tar, 136)
        tar[156] = '0'.code.toByte(); "        ".toByteArray().copyInto(tar, 148)
        "%06o".format(tar.take(512).sumOf { it.toInt() and 255 }).toByteArray().copyInto(tar, 148); tar[154] = 0
        "hi".toByteArray().copyInto(tar, 512)
        File(dir, "old.tar").writeBytes(tar)
        java.util.zip.ZipOutputStream(File(dir, "old.zip").outputStream(), java.nio.charset.Charset.forName("IBM437")).use { it.putNextEntry(java.util.zip.ZipEntry("Müll.txt")); it.write("hi".toByteArray()); it.closeEntry() }
        for (n in listOf("old.tar", "old.zip")) {
            val o = packing.extractAll(Location.local("$dir/$n"), Location.local(dir.path), none).also(::ok)
            val f = File(o.created.single().path).let { c -> if (c.isDirectory) c.listFiles()!!.single() else c }
            println("$n: ${f.name}")
            assertTrue(f.name, f.name.startsWith("M") && f.name.endsWith("ll.txt"))
            assertEquals("hi", f.readText())
        }
    }
}
