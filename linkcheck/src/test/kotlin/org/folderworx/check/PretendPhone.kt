package org.folderworx.check

import org.folderworx.link.Peer
import org.folderworx.link.greet
import org.folderworx.link.peerId
import org.folderworx.link.secure
import org.folderworx.link.text
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.ServerSocket

/**
 * Plays the phone in a virtual machine: `listen name password address port` or `call bluetooth-address`.
 * The network it "opens" is a real one from hostapd.
 */
fun main(a: Array<String>) {
    val radio = LinuxRadio()
    radio.check()
    val me = passingIdentity()
    fun write(w: DataOutputStream.() -> Unit) = ByteArrayOutputStream().also { DataOutputStream(it).w() }.toByteArray()
    if (a[0] == "call") {
        radio.find(6)
        val tls = secure(radio.routes.getValue(a.getOrElse(2) { "direct" })(a[1]), true, me)
        val g = greet(tls, true, me, "Phone", { true }, { true }) { _, code -> println("code $code"); true }
        val p = Peer(g.id, g.name, noFiles) {}
        p.attach(tls, false)
        p.ask(org.folderworx.link.Op.WAYS) { writeByte(0); writeInt(0); writeByte(0) }
        p.ask(org.folderworx.link.Op.WAYS) { writeByte(1); text("n"); text("p"); text("1.2.3.4"); writeInt(1) }
        println("called")
        Thread.sleep(40_000)
        kotlin.system.exitProcess(0)
    }
    val peers = HashMap<String, Peer>()
    val door = ServerSocket(a[4].toInt())
    Thread { while (true) { val s = door.accept(); Thread { runCatching { val tls = secure(s, false, me); peers.getValue(peerId(tls)).attach(tls, true); println("fast") } }.start() } }.start()
    radio.listen { s ->
        runCatching {
            val tls = secure(s, false, me)
            val g = greet(tls, false, me, "Phone", { false }, { true }) { _, code -> println("code $code"); true }
            val p = Peer(g.id, g.name, noFiles) { println("ended") }
            peers[g.id] = p
            p.ways = { i ->
                when (i.readUnsignedByte()) {
                    0 -> write { writeInt(a[4].toInt()); writeByte(2); text("10.99.9.9"); text("10.77.0.2") }
                    else -> write { writeBoolean(true); text(a[1]); text(a[2]); text(a[3]); writeInt(a[4].toInt()) }
                }
            }
            p.attach(tls, false)
            println("connected")
        }.onFailure { println("phone: $it") }
    }
    println("ready")
}
