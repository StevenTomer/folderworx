package org.folderworx

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.folderworx.net.DavFileSystem
import org.folderworx.net.FtpFileSystem
import org.folderworx.net.HostKeyUnknown
import org.folderworx.net.Secrets
import org.folderworx.net.Server
import org.folderworx.net.ServerDirectory
import org.folderworx.vfs.FileSystem
import org.folderworx.vfs.Location
import org.folderworx.vfs.listAll
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.random.Random

/** Android's TLS and XML code is not the one the unit tests run on. Needs the test server on the computer with the emulator. */
@RunWith(AndroidJUnit4::class)
class WebOnDeviceTest {
    private var server = Server("s", Location.FTP, "", "10.0.2.2", 0, "tester")
    private val directory = object : ServerDirectory {
        override fun find(id: String) = server
        override fun secrets(server: Server) = Secrets("secret")
    }
    private val temp = { File.createTempFile("fwx", null, InstrumentationRegistry.getInstrumentation().targetContext.cacheDir) }
    private val ftp = FtpFileSystem(directory, temp)
    private val dav = DavFileSystem(directory, temp)

    private fun roundTrip(s: Server, fs: FileSystem, home: (String) -> Location, inside: (Location) -> Location) {
        assumeTrue("needs the test server", runCatching { Socket().use { it.connect(InetSocketAddress(s.host, s.port), 2000) } }.isSuccess)
        server = s
        if (s.encrypted) server = try { home("s"); error("trusted a stranger") } catch (e: HostKeyUnknown) { s.copy(hostKey = e.fingerprint) }
        val dir = inside(home("s")).child("device ü ${s.scheme}${s.port} ${System.nanoTime()}")
        fs.mkdir(dir)
        val data = Random(5).nextBytes(2_000_000)
        val f = dir.child("a b#%.bin")
        // Several data connections one after the other: each has to be accepted as belonging to the first.
        repeat(3) { fs.output(f, data.size.toLong()).use { it.write(data) } }
        assertArrayEquals(data, fs.input(f).use { it.readBytes() })
        assertEquals(listOf(f.name to 2_000_000L), fs.listAll(dir).map { it.name to it.size })
        fs.open(f, true).use { it.truncate(0); it.write(0, "x".toByteArray(), 0, 1) }
        assertEquals(1L, fs.stat(f)!!.size)
        fs.delete(f, false)
        fs.delete(dir, true)
    }

    @Test fun strictFtps() = roundTrip(server.copy(port = 2123), ftp, ftp::home) { it.child("files") }
    @Test fun plainFtp() = roundTrip(server.copy(port = 2122, encrypted = false), ftp, ftp::home) { it.child("files") }
    @Test fun webDavWithDigest() = roundTrip(server.copy(scheme = Location.DAV, port = 8080, encrypted = false), dav, dav::home) { it }
    @Test fun webDavWithTls() = roundTrip(server.copy(scheme = Location.DAV, port = 8443), dav, dav::home) { it }
}
