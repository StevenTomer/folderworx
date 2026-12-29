package org.folderworx

import org.folderworx.net.DavFileSystem
import org.folderworx.net.DriveFileSystem
import org.folderworx.net.FtpFileSystem
import org.folderworx.net.GoogleKey
import org.folderworx.net.HostKeyChanged
import org.folderworx.net.HostKeyUnknown
import org.folderworx.net.PasswordNeeded
import org.folderworx.net.Secrets
import org.folderworx.net.Server
import org.folderworx.net.ServerDirectory
import org.folderworx.net.SftpFileSystem
import org.folderworx.net.SmbFileSystem
import org.folderworx.ops.Control
import org.folderworx.ops.Transfer
import org.folderworx.vfs.ExistsException
import org.folderworx.vfs.FileSystem
import org.folderworx.vfs.LocalFileSystem
import org.folderworx.vfs.Location
import org.folderworx.vfs.NotFoundException
import org.folderworx.vfs.Vfs
import org.folderworx.vfs.listAll
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import kotlin.random.Random

/** In the test server: user "tester", password "secret", SMB shares "media" and "public". See testserver/. */
object TestServers : ServerDirectory {
    val available = System.getenv("FWX_TEST_SERVERS") != null
    val list = HashMap<String, Server>()
    val passwords = HashMap<String, String?>()
    val smb = add(Server("smb", Location.SMB, "", "127.0.0.1", 4445, "tester"))
    val guest = add(Server("guest", Location.SMB, "", "127.0.0.1", 4445))
    val sftp = add(Server("sftp", Location.SFTP, "", "127.0.0.1", 2222, "tester"))
    val oldSftp = add(Server("old sftp", Location.SFTP, "", "127.0.0.1", 2124, "tester"))
    val ftp = add(Server("ftp", Location.FTP, "", "127.0.0.1", 2122, "tester", encrypted = false))
    val ftps = add(Server("ftps", Location.FTP, "", "127.0.0.1", 2121, "tester"))
    val dav = add(Server("dav", Location.DAV, "", "127.0.0.1", 8080, "tester", encrypted = false))
    val davs = add(Server("davs", Location.DAV, "", "127.0.0.1", 8443, "tester"))
    fun add(s: Server, password: String? = "secret") = s.also { list[s.id] = s; passwords[s.id] = password }
    override fun find(id: String) = list[id]
    override fun secrets(server: Server) = passwords[server.id]?.let { Secrets(it) }

    /** Accepts whatever host key or certificate the server shows first. */
    fun trust(id: String, home: (String) -> Location) {
        if (list[id]!!.hostKey != null) return
        try { home(id) } catch (e: HostKeyUnknown) { list[id] = list[id]!!.copy(hostKey = e.fingerprint) }
    }
}

/** Every file system has to behave the same way, or features would break in some places only. */
@RunWith(Parameterized::class)
class FileSystemContractTest(private val kind: String) {
    companion object {
        @JvmStatic @Parameterized.Parameters(name = "{0}") fun kinds() = listOf("local", "sftp", "old sftp", "smb", "smb guest", "device", "drive", "ftp", "ftps", "dav", "davs")
    }

    private val sftp = SftpFileSystem(TestServers)
    private val smb = SmbFileSystem(TestServers, timeout = 5)
    private val local = LocalFileSystem()
    private val temp = { java.io.File.createTempFile("fwx", null) }
    private val ftp = FtpFileSystem(TestServers, temp)
    private val dav = DavFileSystem(TestServers, temp)
    private val google by lazy { FakeDrive() }
    private val drive by lazy { DriveFileSystem(object : ServerDirectory {
        val account = Server("drive", Location.GDRIVE, "", "www.googleapis.com", 443, "a@b.c")
        override fun find(id: String) = account
        override fun secrets(server: Server) = Secrets("again", GoogleKey("id", "secret").save())
    }, temp, google.addresses).also { vfs.register(Location.GDRIVE, it) } }
    private val vfs: Vfs = Vfs().register(Location.LOCAL, local).register(Location.SFTP, sftp).register(Location.SMB, smb).register(Location.FTP, ftp).register(Location.DAV, dav)
    private val device by lazy { Pair2(Files.createTempDirectory("fwx").toString()).also { vfs.register(Location.PEER, it.fs) } }

    private fun test(block: (FileSystem, Location) -> Unit) {
        if (kind != "local" && kind != "device" && kind != "drive") assumeTrue("needs the test server", TestServers.available)
        when (kind) { "sftp", "old sftp" -> TestServers.trust(kind, sftp::home); "ftps" -> TestServers.trust(kind, ftp::home); "davs" -> TestServers.trust(kind, dav::home) }
        val parent = when (kind) {
            "local" -> Location.local(Files.createTempDirectory("fwx").toString())
            "sftp", "old sftp" -> sftp.home(kind).child("files")
            "smb" -> TestServers.smb.at("/media")
            "ftp", "ftps" -> ftp.home(kind).child("files")
            "dav", "davs" -> dav.home(kind)
            "device" -> device.at("/Internal storage")
            "drive" -> drive.home("drive")
            else -> TestServers.guest.at("/public")
        }
        val fs = vfs[parent]
        val dir = parent.child("t " + UUID.randomUUID().toString().take(8))
        fs.mkdir(dir)
        try {
            block(fs, dir)
        } finally {
            val o = Transfer(vfs, object : Control {}).delete(listOf(dir))
            assertTrue(o.failures.toString(), o.failures.isEmpty())
        }
    }

    /** Every test has its own connections, and servers only allow so many. */
    @org.junit.After fun hangUp() = TestServers.list.keys.toList().forEach { ftp.forget(it); dav.forget(it) }

    private fun FileSystem.put(l: Location, bytes: ByteArray) = output(l).use { it.write(bytes) }

    @Test fun basics() = test { fs, dir ->
        val f = dir.child("Ünï codé #1 %20.txt")
        assertNull(fs.stat(f))
        fs.put(f, "hello".toByteArray())
        assertEquals(5, fs.stat(f)!!.size)
        fs.put(f, "hi".toByteArray())
        assertEquals("hi", fs.input(f).use { it.readBytes() }.decodeToString())
        fs.setModified(f, 1_600_000_000_000)
        val times = fs.keepsTimes(dir)
        assertEquals(kind !in listOf("ftps", "dav", "davs"), times)
        if (times || kind == "ftps") assertEquals(1_600_000_000_000, fs.stat(f)!!.modified)
        else assertTrue(kotlin.math.abs(System.currentTimeMillis() - fs.stat(f)!!.modified) < 60_000)
        fs.mkdir(dir.child("sub"))
        assertTrue(fs.stat(dir.child("sub"))!!.isDir)
        assertEquals(listOf("sub", f.name), fs.listAll(dir).sortedBy { !it.isDir }.map { it.name })
        if (times) assertEquals(1_600_000_000_000, fs.listAll(dir).first { !it.isDir }.modified)
    }

    @Test fun refusals() = test { fs, dir ->
        val a = dir.child("a"); val b = dir.child("b"); val d = dir.child("d")
        fs.put(a, byteArrayOf(1)); fs.put(b, byteArrayOf(2)); fs.mkdir(d); fs.put(d.child("x"), byteArrayOf(3))
        assertTrue(runCatching { fs.rename(a, b) }.exceptionOrNull() is ExistsException)
        assertTrue(runCatching { fs.mkdir(d) }.exceptionOrNull() is ExistsException)
        assertTrue(runCatching { fs.input(dir.child("none")).close() }.exceptionOrNull() is NotFoundException)
        assertTrue(runCatching { fs.list(dir.child("none")) {} }.exceptionOrNull() is NotFoundException)
        assertTrue(runCatching { fs.delete(d, true) }.exceptionOrNull() is IOException)
        assertEquals(1, fs.stat(b)!!.size)
        assertNotNull(fs.stat(d.child("x")))
        fs.rename(a, d.child("moved"))
        assertNull(fs.stat(a))
        fs.rename(d, dir.child("e"))
        assertNotNull(fs.stat(dir.child("e").child("moved")))
    }

    @Test fun randomAccess() = test { fs, dir ->
        val f = dir.child("r")
        val data = Random(1).nextBytes(300_000)
        fs.put(f, data)
        fs.open(f).use { h ->
            assertEquals(300_000, h.size())
            val b = ByteArray(1000)
            var n = 0
            while (n < 1000) n += h.read(299_000L + n, b, n, 1000 - n)
            assertArrayEquals(data.copyOfRange(299_000, 300_000), b)
            assertEquals(-1, h.read(300_000, b, 0, 10))
        }
        fs.open(f, write = true).use { h -> h.write(10, "XYZ".toByteArray(), 0, 3); h.truncate(20) }
        val now = fs.input(f).use { it.readBytes() }
        assertEquals(20, now.size)
        assertEquals("XYZ", now.copyOfRange(10, 13).decodeToString())
    }

    @Test fun transfersBothWaysIntact() = test { fs, dir ->
        val here = Location.local(Files.createTempDirectory("fwx").toString())
        val big = Random(2).nextBytes(20_000_000)
        local.mkdir(here.child("tree")); local.mkdir(here.child("tree").child("in"))
        local.put(here.child("tree").child("big.bin"), big)
        repeat(20) { local.put(here.child("tree").child("in").child("f$it"), "n$it".toByteArray()) }
        local.setModified(here.child("tree").child("big.bin"), 1_500_000_000_000)
        val t = { Transfer(vfs, object : Control {}) }
        assertEquals(emptyList<Any>(), t().copy(listOf(here.child("tree")), dir).failures)
        if (fs.keepsTimes(dir)) assertEquals(1_500_000_000_000, fs.stat(dir.child("tree").child("big.bin"))!!.modified)
        // A copy within the same place, which SMB can do on the server.
        fs.mkdir(dir.child("again"))
        assertEquals(emptyList<Any>(), t().copy(listOf(dir.child("tree")), dir.child("again")).failures)
        local.mkdir(here.child("back"))
        assertEquals(emptyList<Any>(), t().move(listOf(dir.child("again").child("tree")), here.child("back")).failures)
        assertNull(fs.stat(dir.child("again").child("tree")))
        val sum = { b: ByteArray -> MessageDigest.getInstance("SHA-256").digest(b).toList() }
        assertEquals(sum(big), sum(local.input(here.child("back").child("tree").child("big.bin")).use { it.readBytes() }))
        assertEquals(20, local.listAll(here.child("back").child("tree").child("in")).size)
    }

    @Test fun aLostConnectionLosesNothing() = test { fs, dir ->
        assumeTrue(kind != "local")
        val here = Location.local(Files.createTempDirectory("fwx").toString())
        val data = Random(3).nextBytes(8_000_000)
        val drop = { sftp.forget(dir.authority); smb.forget(dir.authority); ftp.forget(dir.authority); dav.forget(dir.authority); if (kind == "device") device.raw.last().close(); if (kind == "drive") drive.forget("drive") }
        fun cut(after: Long) = object : Control {
            var cut = false
            override fun progress(p: org.folderworx.ops.Progress) { if (!cut && p.bytes > after) { cut = true; drop() } }
        }
        // Sending: the source stays, and nothing half done carries the real name.
        val a = here.child("a.bin")
        local.put(a, data)
        val up = Transfer(vfs, cut(3_000_000)).move(listOf(a), dir)
        assertEquals(1, up.failures.size)
        assertEquals(8_000_000, local.stat(a)!!.size)
        assertNull(fs.stat(dir.child("a.bin")))
        // It works again by itself, without signing in anew.
        assertEquals(emptyList<Any>(), Transfer(vfs, object : Control {}).move(listOf(a), dir).failures)
        assertNull(local.stat(a))
        // Fetching
        val down = Transfer(vfs, cut(3_000_000)).move(listOf(dir.child("a.bin")), here)
        assertEquals(1, down.failures.size)
        assertEquals(8_000_000, fs.stat(dir.child("a.bin"))!!.size)
        assertNull(local.stat(a))
        assertEquals(emptyList<String>(), local.listAll(here).map { it.name })
    }

    @Test fun cancellingAMoveKeepsTheSource() = test { fs, dir ->
        assumeTrue("on one disk a move is only a rename", kind != "local")
        val here = Location.local(Files.createTempDirectory("fwx").toString())
        val a = here.child("a.bin")
        local.put(a, ByteArray(6_000_000))
        val stop = object : Control {
            var stop = false
            override fun progress(p: org.folderworx.ops.Progress) { if (p.bytes > 2_000_000) stop = true }
            override fun checkpoint() { if (stop) throw java.util.concurrent.CancellationException() }
        }
        assertTrue(runCatching { Transfer(vfs, stop).move(listOf(a), dir) }.exceptionOrNull() is java.util.concurrent.CancellationException)
        assertEquals(6_000_000, local.stat(a)!!.size)
        assertEquals(emptyList<String>(), fs.listAll(dir).map { it.name })
    }

    @Test fun signIn() {
        assumeTrue(TestServers.available)
        when (kind) {
            "smb" -> {
                assertEquals(setOf("media", "public", "few"), smb.listAll(TestServers.smb.at("/")).map { it.name }.toSet())
                val bad = TestServers.add(TestServers.smb.copy(id = "bad"), "wrong")
                assertTrue(runCatching { smb.stat(bad.at("/media/x")) }.exceptionOrNull().let { it is PasswordNeeded && it.wrong })
                val none = TestServers.add(TestServers.smb.copy(id = "none"), null)
                assertTrue(runCatching { smb.stat(none.at("/media/x")) }.exceptionOrNull().let { it is PasswordNeeded && !it.wrong })
                assertTrue(runCatching { smb.stat(TestServers.smb.at("/nothere/x")) }.exceptionOrNull()!!.message!!.contains("no share"))
                val off = TestServers.add(TestServers.smb.copy(id = "off", port = 4999))
                assertTrue(runCatching { smb.stat(off.at("/media/x")) }.exceptionOrNull()!!.message!!.contains("turned off"))
            }
            "sftp" -> {
                assertTrue(runCatching { sftp.home(TestServers.add(TestServers.sftp.copy(id = "new")).id) }.exceptionOrNull() is HostKeyUnknown)
                val changed = TestServers.add(TestServers.sftp.copy(id = "changed", hostKey = "SHA256:other"))
                assertTrue(runCatching { sftp.home(changed.id) }.exceptionOrNull() is HostKeyChanged)
                TestServers.trust("sftp", sftp::home)
                val bad = TestServers.add(TestServers.find("sftp")!!.copy(id = "bad"), "wrong")
                assertTrue(runCatching { sftp.home(bad.id) }.exceptionOrNull().let { it is PasswordNeeded && it.wrong })
            }
            "ftps", "davs" -> {
                val home = { id: String -> if (kind == "ftps") ftp.home(id) else dav.home(id) }
                val s = TestServers.find(kind)!!.copy(hostKey = null)
                // Whatever is behind an unknown certificate must not get to see the password.
                assertTrue(runCatching { home(TestServers.add(s.copy(id = "new$kind")).id) }.exceptionOrNull() is HostKeyUnknown)
                assertTrue(runCatching { home(TestServers.add(s.copy(id = "changed$kind", hostKey = "AB:CD")).id) }.exceptionOrNull() is HostKeyChanged)
                TestServers.trust(kind, home)
                wrongPassword(home)
            }
            "ftp", "dav" -> {
                val home = { id: String -> if (kind == "ftp") ftp.home(id) else dav.home(id) }
                wrongPassword(home)
                val off = TestServers.add(TestServers.find(kind)!!.copy(id = "off$kind", port = 4999))
                assertTrue(runCatching { home(off.id) }.exceptionOrNull()!!.message!!.contains("turned off"))
                // Never quietly without encryption when it was asked for.
                val tls = TestServers.add(TestServers.find(kind)!!.copy(id = "tls$kind", encrypted = true))
                assertTrue(runCatching { home(tls.id) }.exceptionOrNull()!!.message!!.contains("ncrypt"))
            }
        }
    }

    private fun wrongPassword(home: (String) -> Location) {
        val bad = TestServers.add(TestServers.find(kind)!!.copy(id = "bad$kind"), "wrong")
        assertTrue(runCatching { home(bad.id) }.exceptionOrNull().let { it is PasswordNeeded && it.wrong })
        val none = TestServers.add(TestServers.find(kind)!!.copy(id = "none$kind"), null)
        assertTrue(runCatching { home(none.id) }.exceptionOrNull().let { it is PasswordNeeded && !it.wrong })
    }

    /** Text editors, zip readers and players jump about; other apps save piece by piece. */
    @Test fun jumpingAboutAndEditing() = test { fs, dir ->
        val f = dir.child("v.bin")
        val data = Random(4).nextBytes(3_000_000)
        fs.put(f, data)
        fs.open(f).use { h ->
            for (at in listOf(2_900_000L, 0L, 1_500_000L, 1_600_000L, 10L, 2_999_990L)) {
                val b = ByteArray(minOf(5000, (3_000_000 - at).toInt()))
                var n = 0
                while (n < b.size) n += h.read(at + n, b, n, b.size - n).also { assertTrue(it > 0) }
                assertArrayEquals(data.copyOfRange(at.toInt(), at.toInt() + b.size), b)
            }
        }
        fs.open(f, write = true).use { h -> h.truncate(0); h.write(0, "new".toByteArray(), 0, 3); h.sync(); h.write(3, "er".toByteArray(), 0, 2) }
        assertEquals("newer", fs.input(f).use { it.readBytes() }.decodeToString())
        // Opened for writing, but nothing written.
        fs.open(f, write = true).close()
        assertEquals(listOf("v.bin"), fs.listAll(dir).map { it.name })
    }

    /** Thumbnails, a search and a copy can all want something at once, more than some servers allow. */
    @Test fun manyAtOnce() = test { fs, dir ->
        repeat(12) { fs.put(dir.child("f$it"), ByteArray(200_000) { i -> (i * (it + 1)).toByte() }) }
        val pool = java.util.concurrent.Executors.newFixedThreadPool(12)
        try {
            val all = (0 until 12).map { n -> pool.submit<Boolean> { fs.input(dir.child("f$n")).use { it.readBytes() }.contentEquals(ByteArray(200_000) { i -> (i * (n + 1)).toByte() }) && fs.stat(dir.child("f$n")) != null } }
            assertTrue(all.all { it.get(60, java.util.concurrent.TimeUnit.SECONDS) })
        } finally { pool.shutdownNow() }
    }
}
