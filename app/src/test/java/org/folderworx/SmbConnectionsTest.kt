package org.folderworx

import org.folderworx.net.SmbFileSystem
import org.folderworx.vfs.listAll
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Many routers allow about five connections to a share, all devices together. */
class SmbConnectionsTest {
    // Only this test uses the share "few".
    private fun connections(): Int {
        val p = ProcessBuilder("docker", "exec", "fwx-test", "smbstatus", "-S").start()
        return p.inputStream.bufferedReader().readLines().count { it.startsWith("few ") }.also { p.waitFor(10, TimeUnit.SECONDS) }
    }

    @Test fun oneConnectionIsEnoughAndIsGivenBack() {
        assumeTrue(TestServers.available)
        val fs = SmbFileSystem(TestServers, 5, idle = 2)
        val root = TestServers.guest.at("/few")
        val pool = Executors.newFixedThreadPool(16)
        // The share takes two connections at most, so opening it once per call would fail.
        pool.invokeAll(List(64) { Callable { fs.listAll(root).size } }).forEach { it.get() }
        pool.shutdown()
        assertEquals(1, connections())

        val file = root.child("held.txt")
        fs.output(file).use { it.write(ByteArray(1000)) }
        val open = fs.open(file, false)
        Thread.sleep(4500)
        assertEquals("an open file keeps the connection", 1, connections())
        assertEquals(1000, open.read(0, ByteArray(2000), 0, 2000))
        open.close()

        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        while (connections() > 0 && System.nanoTime() < end) Thread.sleep(300)
        assertEquals("an idle connection is closed", 0, connections())
        assertTrue(fs.listAll(root).any { it.location == file })
        fs.delete(file, false)
        fs.forget("guest")
    }
}
