package org.folderworx.check

import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.folderworx.link.Channel
import org.folderworx.link.ChannelLost
import org.folderworx.link.Host
import org.folderworx.link.Identity
import org.folderworx.link.Op
import org.folderworx.link.Peer
import org.folderworx.link.greet
import org.folderworx.link.peerId
import org.folderworx.link.secure
import org.folderworx.link.text
import org.folderworx.vfs.Entry
import org.folderworx.vfs.FileHandle
import org.folderworx.vfs.FileSystem
import org.folderworx.vfs.Location
import java.io.DataInputStream
import java.io.IOException
import java.math.BigInteger
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.Date
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/** A key for this one run. */
fun passingIdentity(): Identity {
    val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    val name = X500Name("CN=FolderWorX")
    val now = System.currentTimeMillis()
    val c = JcaX509v3CertificateBuilder(name, BigInteger.ONE, Date(now - 86_400_000), Date(now + 30 * 86_400_000L), name, pair.public).build(JcaContentSignerBuilder("SHA256withECDSA").build(pair.private))
    return Identity(pair.private, JcaX509CertificateConverter().getCertificate(c))
}

/** The phone is shown nothing of this computer: there is no file system behind this. */
private object Nothing : FileSystem {
    private fun no(): kotlin.Nothing = throw IOException("The connection check shares no files.")
    override fun list(dir: Location, onBatch: (List<Entry>) -> Unit) = no()
    override fun stat(location: Location) = no()
    override fun open(location: Location, write: Boolean): FileHandle = no()
    override fun output(location: Location) = no()
    override fun mkdir(location: Location) = no()
    override fun rename(from: Location, to: Location) = no()
    override fun delete(location: Location, isDir: Boolean) = no()
    override fun setModified(location: Location, time: Long) = no()
}
val noFiles = Host(Nothing) { emptyList() }

private val results = ArrayList<Pair<String, String>>()
private fun result(what: String, how: String) { results += what to plain(how); println("  => $what: ${plain(how)}") }
private fun plain(s: String) = s.replace('“', '"').replace('”', '"').replace('’', '\'')
private fun words(e: Throwable) = e.message ?: e.javaClass.simpleName

/** One reader for the keyboard, because in the last step a question can come up while the person may also give up. */
private val lines = java.util.concurrent.LinkedBlockingQueue<String>()
@Volatile private var asking = false
private val reader = Thread { while (true) lines.put(readlnOrNull()?.trim() ?: break); ended = true }.apply { isDaemon = true }
@Volatile private var ended = false

private fun question(text: String): String {
    asking = true
    try {
        lines.clear()
        lines.clear()
        print("$text "); System.out.flush()
        while (true) { lines.poll(200, TimeUnit.MILLISECONDS)?.let { return it }; if (ended && lines.isEmpty()) exitProcess(1) }
    } finally { asking = false }
}
private fun yes(text: String) = question("$text [y/n]").startsWith("y", true)

/**
 * How fast the phone takes data, in MB/s. It is sent as a question the phone doesn't know, which it
 * receives in full and then declines, so no file is involved.
 */
private fun speed(c: Channel, seconds: Int): Double {
    val piece = ByteArray(c.chunk).also { java.util.Random(1).nextBytes(it) }
    fun settle(f: CompletableFuture<ByteArray>) = try { f.get(60, TimeUnit.SECONDS) } catch (e: ExecutionException) { if (e.cause is ChannelLost) throw e.cause!! else null }
    val going = ArrayDeque<CompletableFuture<ByteArray>>()
    val start = System.nanoTime()
    var sent = 0L
    while (System.nanoTime() - start < seconds * 1_000_000_000L) {
        while (going.size < c.window) going.addLast(c.ask(99, piece))
        settle(going.removeFirst())
        sent += piece.size
    }
    while (going.isNotEmpty()) { settle(going.removeFirst()); sent += piece.size }
    return sent / 1e6 / ((System.nanoTime() - start) / 1e9)
}

private fun Double.shown() = if (this < 1) "%.0f KB/s".format(this * 1000) else "%.1f MB/s".format(this)

private fun fast(p: Peer, me: Identity, host: String, port: Int, seconds: Int): Channel {
    val end = System.nanoTime() + seconds * 1_000_000_000L
    var last: IOException? = null
    while (System.nanoTime() < end) try {
        val s = Socket()
        try {
            s.connect(InetSocketAddress(host, port), 3000)
            s.tcpNoDelay = true
            val tls = secure(s, true, me)
            if (peerId(tls) != p.id) throw IOException("Another device answered.")
            return p.attach(tls, true)
        } catch (e: IOException) { s.close(); throw e }
    } catch (e: IOException) { last = e; Thread.sleep(700) }
    throw last ?: IOException("No answer")
}

/** What only matters when something doesn't work. It names addresses, so it stays in a file of its own on this computer. */
private val details by lazy { java.io.File("details.txt").printWriter() }
private val began = System.nanoTime()
private fun detail(what: String) = synchronized(details) { details.println("%.2f ".format((System.nanoTime() - began) / 1e9) + what); details.flush() }

private fun sameNetwork(p: Peer, me: Identity) {
    println("\n3. Is the phone on the same network?")
    try {
        val i = p.ask(Op.WAYS) { writeByte(0); writeInt(0); writeByte(0) }
        val port = i.readInt()
        val hosts = List(i.readUnsignedByte()) { i.text() }
        detail("phone: port $port, addresses $hosts")
        java.net.NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp }.forEach { n -> detail("here: ${n.name} ${n.inetAddresses.toList().filterIsInstance<java.net.Inet4Address>().map { it.hostAddress }}") }
        if (port == 0 || hosts.isEmpty()) return result("Same network", "The phone is not on Wi-Fi.")
        println("  Trying for up to 25 seconds...")
        val start = System.nanoTime()
        fun passed() = (System.nanoTime() - start) / 1e9
        // All addresses at once, again and again, to tell "never" from "not at once".
        val won = CompletableFuture<Pair<String, Socket>>()
        val tries = hosts.map { h ->
            Thread {
                var n = 0
                while (!won.isDone && passed() < 25) {
                    val t = System.nanoTime()
                    val s = Socket()
                    val r = try { s.connect(InetSocketAddress(h, port), 1500); if (!won.complete(h to s)) s.close(); "connected" } catch (e: IOException) { s.close(); words(e) }
                    detail("$h try ${++n}: $r after ${(System.nanoTime() - t) / 1_000_000} ms")
                    if (r != "connected") Thread.sleep(300)
                }
            }.apply { isDaemon = true; start() }
        }
        tries.forEach { it.join(28_000) }
        if (!won.isDone) return result("Same network", "no answer in 25 s at any of ${hosts.size} addresses")
        val (h, s) = won.get()
        val after = passed()
        detail("using $h")
        s.tcpNoDelay = true
        val tls = secure(s, true, me)
        if (peerId(tls) != p.id) throw IOException("Another device answered.")
        val c = p.attach(tls, true)
        val one = speed(c, 5)
        detail("speed $one")
        result("Same network", "works after %.1f s, ".format(after) + one.shown() + " (${hosts.size} addresses)")
        c.close()
    } catch (e: Exception) { detail("failed: $e"); result("Same network", "failed: ${words(e)}") }
}

private fun privateWifi(p: Peer, me: Identity, wifi: PrivateWifi) {
    println("\n4. A private Wi-Fi network, without a router")
    try { wifi.check() } catch (e: IOException) { return result("Private Wi-Fi", "not possible here: ${words(e)}") }
    println("  If this computer's internet comes over Wi-Fi, it stops for about a minute.")
    if (!yes("  Go ahead?")) return result("Private Wi-Fi", "skipped")
    try {
        println("  Waiting for the phone to open its network...")
        val i: DataInputStream = p.ask(Op.WAYS, again = false) { writeByte(2) }
        if (!i.readBoolean()) return result("Private Wi-Fi", "The phone did not open a network. Is Wi-Fi switched on there, and allowed for FolderWorX?")
        val name = i.text(); val password = i.text(); val address = i.text(); val port = i.readInt()
        println("  Joining it...")
        val start = System.nanoTime()
        wifi.join(name, password)
        val c = fast(p, me, address, port, 25)
        result("Private Wi-Fi", "works after %.0f s, ".format((System.nanoTime() - start) / 1e9) + speed(c, 5).shown())
        c.close()
    } catch (e: Exception) {
        result("Private Wi-Fi", "failed: ${words(e)}")
    } finally {
        println("  Going back to the earlier network...")
        try { wifi.leave(); result("Back to the earlier network", "works") } catch (e: Exception) { result("Back to the earlier network", words(e)) }
    }
}

/** With the word "network", only the first three steps are done. */
fun main(arguments: Array<String>) {
    val windows = System.getProperty("os.name").startsWith("Windows")
    val radio: Radio = if (windows) WindowsRadio() else LinuxRadio()
    val wifi: PrivateWifi = if (windows) WindowsWifi() else LinuxWifi()
    // Ctrl+C must not leave the computer on the phone's network.
    Runtime.getRuntime().addShutdownHook(Thread { wifi.close(); radio.close() })
    reader.start()
    println("""
        FolderWorX connection check

        This finds out how this computer can connect to your phone. It reads and
        changes no files, here or on the phone.

        On the phone: switch on Bluetooth and Wi-Fi, open FolderWorX, and tap
        "Connect a device" in the list of places. Keep that screen open.
    """.trimIndent())
    question("\nPress Enter when it is open.")
    try { check(radio, wifi, "network" in arguments) } catch (e: Exception) { result("Stopped", words(e)) }
    val version = if (windows) "${System.getProperty("os.name")} (${System.getProperty("os.version")})" else
        runCatching { java.io.File("/etc/os-release").readLines().first { it.startsWith("PRETTY_NAME=") }.substringAfter('=').trim('"') }.getOrDefault("Linux") + ", kernel " + System.getProperty("os.version")
    println("\n\n----- Copy from here -----\nSystem: $version")
    results.forEach { (a, b) -> println("$a: $b") }
    println("----- to here -----\n\nIt contains no names, addresses or passwords.")
    println("You can now remove this computer from the phone's list of devices.")
    exitProcess(0)
}

private fun check(radio: Radio, wifi: PrivateWifi, short: Boolean) {
    println("\n1. Finding the phone over Bluetooth")
    try { radio.check() } catch (e: IOException) { return result("Bluetooth", "not possible here: ${words(e)}") }
    val me = passingIdentity()
    val myName = "Connection check"
    var found = emptyList<Found>()
    var chosen: Found? = null
    while (chosen == null) {
        println("  Looking around, about 12 seconds...")
        found = radio.find(12)
        found.forEachIndexed { i, f -> println("  ${i + 1}. ${f.name}") }
        if (found.isEmpty()) println("  Nothing found. On the phone, tap \"Let the other device see this one\".")
        val a = question("  Number of the phone, Enter to look again, or x to give up:")
        if (a == "x") break
        chosen = a.toIntOrNull()?.let { found.getOrNull(it - 1) }
    }
    result("Finding the phone", if (chosen != null) "works" else "not found (${found.size} other devices seen)")

    if (chosen != null) println("\n2. Connecting over Bluetooth")
    var peer: Peer? = null
    var known: String? = null
    val confirm = { name: String, code: String -> println("\n  The phone \"$name\" should now show this code:  $code"); yes("  Is it the same? Confirm it on the phone too.") }
    if (chosen != null) for ((name, route) in radio.routes) try {
        val s = route(chosen.address)
        val tls = secure(s, true, me)
        val g = greet(tls, true, me, myName, { false }, { true }, confirm)
        known = g.id
        val p = Peer(g.id, g.name, noFiles) {}
        val c = p.attach(tls, false)
        peer = p
        println("  Connected. Measuring for 10 seconds...")
        result("Bluetooth ($name)", "works, " + speed(c, 10).shown())
        break
    } catch (e: Exception) { result("Bluetooth ($name)", "failed: ${words(e)}") }

    peer?.let { p ->
        sameNetwork(p, me)
        if (!short) privateWifi(p, me, wifi)
        p.close()
        Thread.sleep(1500)
    }

    if (short) return
    println("\n5. The other way round: the phone connects to this computer")
    val done = CompletableFuture<String>()
    var busy = false
    val door = try {
        radio.listen { s ->
            busy = true
            try {
                val tls = secure(s, false, me)
                val g = greet(tls, false, me, myName, { it == known }, { true }, confirm)
                val offered = CompletableFuture<Boolean>()
                val p = Peer(g.id, g.name, noFiles) { done.complete("connects, but the connection ended at once") }
                p.ways = { i ->
                    when (i.readUnsignedByte()) {
                        0 -> byteArrayOf(0, 0, 0, 0, 0)
                        1 -> { offered.complete(true); ByteArray(0) }
                        else -> byteArrayOf(0)
                    }
                }
                val c = p.attach(tls, false)
                println("  Connected. One moment...")
                val network = runCatching { offered.get(25, TimeUnit.SECONDS) }.getOrDefault(false)
                val fast = speed(c, 8)
                done.complete("works, " + fast.shown() + if (network) ", and the phone offers its private network" else "")
                p.close()
            } catch (e: Exception) { done.complete("failed: ${words(e)}") }
            busy = false
        }
    } catch (e: Exception) { return result("Phone to computer", "failed: ${words(e)}") }
    door.use {
        println("  On the phone, stay on \"Connect a device\" and let it look for devices again.\n  Then tap this computer's name. Waiting up to 3 minutes.\n  If it doesn't appear, press Enter here.")
        lines.clear()
        Thread { while (!done.isDone) { Thread.sleep(100); if (!asking && !busy && lines.poll() != null) done.complete("The computer did not appear on the phone.") } }.apply { isDaemon = true }.start()
        result("Phone to computer", runCatching { done.get(180, TimeUnit.SECONDS) }.getOrDefault("The phone did not connect within 3 minutes."))
    }
}
