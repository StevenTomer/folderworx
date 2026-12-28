package org.folderworx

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
    fun add(s: Server, password: String? = "secret") = s.also { list[s.id] = s; passwords[s.id] = password }
    override fun find(id: String) = list[id]
    override fun secrets(server: Server) = passwords[server.id]?.let { Secrets(it) }

    /** Accepts whatever host key the server shows first. */
    fun trust(fs: SftpFileSystem) {
        if (list["sftp"]!!.hostKey != null) return
        try { fs.home("sftp") } catch (e: HostKeyUnknown) { list["sftp"] = list["sftp"]!!.copy(hostKey = e.fingerprint) }
    }
}

/** Every file system has to behave the same way, or features would break in some places only. */
@RunWith(Parameterized::class)
class FileSystemContractTest(private val kind: String) {
    companion object {
        @JvmStatic @Parameterized.Parameters(name = "{0}") fun kinds() = listOf("local", "sftp", "smb", "smb guest", "device")
    }

    private val sftp = SftpFileSystem(TestServers)
    private val smb = SmbFileSystem(TestServers, timeout = 5)
    private val local = LocalFileSystem()
    private val vfs = Vfs().register(Location.LOCAL, local).register(Location.SFTP, sftp).register(Location.SMB, smb)
    private val device by lazy { Pair2(Files.createTempDirectory("fwx").toString()).also { vfs.register(Location.PEER, it.fs) } }

    private fun test(block: (FileSystem, Location) -> Unit) {
        if (kind != "local" && kind != "device") assumeTrue("needs the test server", TestServers.available)
        if (kind == "sftp") TestServers.trust(sftp)
        val parent = when (kind) {
            "local" -> Location.local(Files.createTempDirectory("fwx").toString())
            "sftp" -> sftp.home("sftp").child("files")
            "smb" -> TestServers.smb.at("/media")
            "device" -> device.at("/Internal storage")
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

    private fun FileSystem.put(l: Location, bytes: ByteArray) = output(l).use { it.write(bytes) }

    @Test fun basics() = test { fs, dir ->
        val f = dir.child("Ünï codé #1 %20.txt")
        assertNull(fs.stat(f))
        fs.put(f, "hello".toByteArray())
        assertEquals(5, fs.stat(f)!!.size)
        fs.put(f, "hi".toByteArray())
        assertEquals("hi", fs.input(f).use { it.readBytes() }.decodeToString())
        fs.setModified(f, 1_600_000_000_000)
        assertEquals(1_600_000_000_000, fs.stat(f)!!.modified)
        fs.mkdir(dir.child("sub"))
        assertTrue(fs.stat(dir.child("sub"))!!.isDir)
        assertEquals(listOf("sub", f.name), fs.listAll(dir).sortedBy { !it.isDir }.map { it.name })
        assertEquals(1_600_000_000_000, fs.listAll(dir).first { !it.isDir }.modified)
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
        assertEquals(1_500_000_000_000, fs.stat(dir.child("tree").child("big.bin"))!!.modified)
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
        val drop = { sftp.forget(dir.authority); smb.forget(dir.authority); if (kind == "device") device.raw.last().close() }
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
                TestServers.trust(sftp)
                val bad = TestServers.add(TestServers.find("sftp")!!.copy(id = "bad"), "wrong")
                assertTrue(runCatching { sftp.home(bad.id) }.exceptionOrNull().let { it is PasswordNeeded && it.wrong })
            }
        }
    }
}
