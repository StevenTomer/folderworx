package org.folderworx

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.folderworx.link.Host
import org.folderworx.link.AndroidLinkHome
import org.folderworx.link.Links
import org.folderworx.link.Peer
import org.folderworx.link.PeerFileSystem
import org.folderworx.link.SharedVolume
import org.folderworx.link.StreamSocket
import org.folderworx.link.greet
import org.folderworx.link.secure
import org.folderworx.vfs.LocalFileSystem
import org.folderworx.vfs.listAll
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/** Android's own TLS and Keystore, which differ between versions, over plain streams as with Bluetooth. */
@RunWith(AndroidJUnit4::class)
class LinkOnDeviceTest {
    @Test fun pairsAndCopies() {
        val a = AndroidLinkHome.identity("test-a"); val b = AndroidLinkHome.identity("test-b")
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "link").apply { deleteRecursively(); mkdirs() }
        val (x, y) = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { l -> val c = Socket(l.inetAddress, l.localPort); c to l.accept() }
        fun wrap(s: Socket) = StreamSocket(s.getInputStream(), s.getOutputStream()) { s.close() }
        val codes = java.util.concurrent.ConcurrentLinkedQueue<String>()
        fun side(s: Socket, client: Boolean) = CompletableFuture.supplyAsync {
            val me = if (client) a else b
            val t = secure(wrap(s), client, me)
            t to greet(t, client, me, if (client) "A" else "B", { false }, { true }) { _, c -> codes.add(c) }
        }
        val one = side(x, true); val two = side(y, false)
        val (ta, ga) = one.get(30, TimeUnit.SECONDS); val (tb, gb) = two.get(30, TimeUnit.SECONDS)
        assertEquals(b.id, ga.id); assertEquals(a.id, gb.id)
        assertEquals(1, codes.toSet().size)
        val pa = Peer(b.id, "B", Host(LocalFileSystem()) { emptyList() }) {}
        val pb = Peer(a.id, "A", Host(LocalFileSystem()) { listOf(SharedVolume("S", root.path)) }) {}
        pb.attach(tb, false); pa.attach(ta, false)
        val fs = PeerFileSystem { pa }
        val data = Random(1).nextBytes(3_000_000)
        val f = Links.at(b.id, "/S/a.bin")
        fs.output(f).use { it.write(data) }
        assertArrayEquals(data, fs.input(f).use { it.readBytes() })
        assertEquals(listOf("a.bin"), fs.listAll(f.parent!!).map { it.name })
        fs.delete(f, false)
        assertTrue(root.list()!!.isEmpty())
        pa.close()
    }
}
