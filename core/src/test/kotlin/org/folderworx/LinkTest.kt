package org.folderworx

import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.folderworx.link.Greeted
import org.folderworx.link.Host
import org.folderworx.link.Identity
import org.folderworx.link.NotConfirmed
import org.folderworx.link.NotExpected
import org.folderworx.link.Peer
import org.folderworx.link.PeerFileSystem
import org.folderworx.link.SharedVolume
import org.folderworx.link.StreamSocket
import org.folderworx.link.greet
import org.folderworx.link.secure
import org.folderworx.vfs.AccessException
import org.folderworx.vfs.LocalFileSystem
import org.folderworx.vfs.Location
import org.folderworx.vfs.NotFoundException
import org.folderworx.vfs.listAll
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.Date
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/** Two devices in one process, joined the way Bluetooth joins them: by a pair of streams. */
class Pair2(root: String) {
    val a = newIdentity()
    val b = newIdentity()
    private val hostA = Host(LocalFileSystem()) { emptyList() }
    private val hostB = Host(LocalFileSystem()) { listOf(SharedVolume("Internal storage", root)) }
    @Volatile var there: Peer? = null
    @Volatile private var back: Peer? = null
    val raw = ArrayList<Socket>()

    fun connect(fast: Boolean = false) {
        val (x, y) = wires()
        raw += x
        val other = CompletableFuture.supplyAsync { secure(y, false, b) }
        val s = secure(x, true, a)
        val p = there?.takeIf { it.isUp } ?: Peer(b.id, "B", hostA) {}.also { there = it }
        val q = back?.takeIf { it.isUp } ?: Peer(a.id, "A", hostB) {}.also { back = it }
        q.attach(other.get(10, TimeUnit.SECONDS), fast)
        p.attach(s, fast)
    }

    /** Connects again when needed, as the app does. */
    val fs = PeerFileSystem { synchronized(this) { if (there?.isUp != true) connect(); there!! } }
    fun at(path: String) = Location(Location.PEER, b.id, path)

    companion object {
        fun wires(): kotlin.Pair<StreamSocket, StreamSocket> = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { l ->
            val x = Socket(l.inetAddress, l.localPort); val y = l.accept()
            fun wrap(s: Socket) = StreamSocket(s.getInputStream(), s.getOutputStream()) { s.close() }
            wrap(x) to wrap(y)
        }

        fun newIdentity(): Identity {
            val k = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
            val n = X500Name("CN=FolderWorX")
            val c = JcaX509v3CertificateBuilder(n, BigInteger.ONE, Date(0), Date(4_000_000_000_000), n, k.public).build(JcaContentSignerBuilder("SHA256withECDSA").build(k.private))
            return Identity(k.private, JcaX509CertificateConverter().getCertificate(c))
        }
    }
}

class LinkTest {
    private class Side(val known: Boolean = false, val open: Boolean = true, val says: Boolean = true) { var code = "" }

    private fun meet(one: Side, two: Side): List<Result<Greeted>> {
        val a = Pair2.newIdentity(); val b = Pair2.newIdentity()
        val (x, y) = Pair2.wires()
        fun go(s: Socket, client: Boolean, me: Identity, name: String, side: Side) = CompletableFuture.supplyAsync {
            runCatching { greet(secure(s, client, me), client, me, name, { side.known }, { side.open }) { _, c -> side.code = c; side.says } }
        }
        val r = listOf(go(x, true, a, "Phone", one), go(y, false, b, "Tablet", two)).map { it.get(20, TimeUnit.SECONDS) }
        r[0].getOrNull()?.let { assertEquals(b.id, it.id); assertEquals("Tablet", it.name) }
        r[1].getOrNull()?.let { assertEquals(a.id, it.id); assertEquals("Phone", it.name) }
        return r
    }

    @Test fun pairingShowsTheSameCode() {
        val one = Side(); val two = Side()
        assertTrue(meet(one, two).all { it.getOrThrow().isNew })
        assertEquals(one.code, two.code)
        assertTrue(one.code, one.code.matches(Regex("\\d{3} \\d{3}")))
        val again = Side(); meet(again, Side())
        assertNotEquals(one.code, again.code)
    }

    @Test fun strangersAreRefused() {
        // Nobody confirmed on one of the two.
        assertTrue(meet(Side(), Side(says = false)).all { it.exceptionOrNull() is NotConfirmed })
        // Not waiting for a new device: nothing is even asked.
        val one = Side(); val two = Side(open = false)
        assertTrue(meet(one, two).all { it.exceptionOrNull() is NotExpected })
        assertEquals("", one.code + two.code)
        // One side has forgotten the other: that alone must not be enough.
        assertTrue(meet(Side(known = true), Side(open = false)).all { it.exceptionOrNull() is NotExpected })
        assertFalse(meet(Side(known = true, open = false), Side(known = true, open = false)).any { it.getOrThrow().isNew })
    }

    @Test fun nothingOutsideTheVolumesCanBeReached() {
        val base = Files.createTempDirectory("fwx").toFile()
        val root = File(base, "shared").apply { mkdir() }
        File(base, "secret.txt").writeText("no")
        File(root, "ok.txt").writeText("yes")
        Files.createSymbolicLink(File(root, "way out").toPath(), base.toPath())
        val p = Pair2(root.path)
        val v = p.at("/Internal storage")
        assertEquals(listOf("Internal storage"), p.fs.listAll(p.at("/")).map { it.name })
        assertEquals("yes", p.fs.input(v.child("ok.txt")).use { it.readBytes() }.decodeToString())
        for (path in listOf("/Internal storage/../secret.txt", "/secret.txt", "/etc/passwd", "/Internal storage/../../etc/passwd"))
            assertTrue(path, runCatching { p.fs.input(Location(Location.PEER, p.b.id, path)).close() }.exceptionOrNull() is NotFoundException)
        assertTrue(runCatching { p.fs.input(v.child("way out").child("secret.txt")).close() }.exceptionOrNull() is AccessException)
        assertTrue(runCatching { p.fs.output(v.child("way out").child("new.txt")).close() }.exceptionOrNull() is AccessException)
        assertTrue(runCatching { p.fs.delete(v, true) }.exceptionOrNull() is AccessException)
        assertTrue(runCatching { p.fs.rename(v, p.at("/x")) }.isFailure)
        assertEquals("no", File(base, "secret.txt").readText())
        p.there!!.close()
    }

    @Test fun losingWifiGoesOnOverBluetooth() {
        val root = Files.createTempDirectory("fwx").toFile()
        val p = Pair2(root.path)
        p.connect(); p.connect(fast = true)
        val v = p.at("/Internal storage")
        assertFalse(p.fs.isSlow(v))
        val data = Random(5).nextBytes(12_000_000)
        p.fs.output(v.child("a")).use { o ->
            o.write(data, 0, 5_000_000)
            p.raw[1].close()
            o.write(data, 5_000_000, 7_000_000)
        }
        assertTrue(p.fs.isSlow(v))
        assertArrayEquals(data, File(root, "a").readBytes())
        p.connect(fast = true)
        p.fs.input(v.child("a")).use { i ->
            val first = ByteArray(4_000_000); var n = 0
            while (n < first.size) n += i.read(first, n, first.size - n)
            p.raw.last().close()
            assertArrayEquals(data, first + i.readBytes())
        }
        p.there!!.close()
    }

    @Test fun aBigFolderArrivesWhole() {
        val root = Files.createTempDirectory("fwx").toFile()
        repeat(3000) { File(root, "file number $it.txt").writeText("$it") }
        val p = Pair2(root.path)
        assertEquals(3000, p.fs.listAll(p.at("/Internal storage")).map { it.name }.toSet().size)
        p.there!!.close()
    }
}
