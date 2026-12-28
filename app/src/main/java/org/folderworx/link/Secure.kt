package org.folderworx.link

import android.annotation.SuppressLint
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509ExtendedTrustManager

/** This device's own key. Its fingerprint is how other devices recognize it. */
class Identity(val key: PrivateKey, val certificate: X509Certificate) {
    val id = fingerprint(certificate)
}

fun fingerprint(c: X509Certificate): String = sha256(c.publicKey.encoded).joinToString("") { "%02x".format(it) }
private fun sha256(vararg parts: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").run { parts.forEach(::update); digest() }

/** Lets TLS run over any pair of streams, such as a Bluetooth connection. */
class StreamSocket(private val input: InputStream, private val output: OutputStream, private val shut: () -> Unit) : Socket() {
    @Volatile private var closed = false
    override fun getInputStream() = input
    override fun getOutputStream() = output
    override fun isConnected() = true
    override fun isBound() = true
    override fun isClosed() = closed
    override fun close() { if (!closed) { closed = true; shut() } }
    override fun getInetAddress(): InetAddress = InetAddress.getLoopbackAddress()
    override fun getPort() = 1
    override fun setSoTimeout(timeout: Int) = Unit
    override fun getSoTimeout() = 0
    override fun setTcpNoDelay(on: Boolean) = Unit
}

/** TLS 1.3 in which both sides show their key. Whose key it is has to be checked by the caller. */
fun secure(raw: Socket, client: Boolean, me: Identity): SSLSocket {
    val context = SSLContext.getInstance("TLSv1.3")
    context.init(arrayOf(OwnKey(me)), arrayOf(AnyKey), SecureRandom())
    val s = context.socketFactory.createSocket(raw, "folderworx", raw.port, true) as SSLSocket
    s.useClientMode = client
    if (!client) s.needClientAuth = true
    s.enabledProtocols = arrayOf("TLSv1.3")
    s.startHandshake()
    return s
}

fun peerId(s: SSLSocket): String = fingerprint(s.session.peerCertificates[0] as X509Certificate)

private class OwnKey(private val me: Identity) : X509ExtendedKeyManager() {
    override fun getClientAliases(type: String?, issuers: Array<out Principal>?) = arrayOf(NAME)
    override fun chooseClientAlias(types: Array<out String>?, issuers: Array<out Principal>?, s: Socket?) = NAME
    override fun getServerAliases(type: String?, issuers: Array<out Principal>?) = arrayOf(NAME)
    override fun chooseServerAlias(type: String?, issuers: Array<out Principal>?, s: Socket?) = NAME
    override fun chooseEngineClientAlias(types: Array<out String>?, issuers: Array<out Principal>?, e: SSLEngine?) = NAME
    override fun chooseEngineServerAlias(type: String?, issuers: Array<out Principal>?, e: SSLEngine?) = NAME
    override fun getCertificateChain(alias: String?) = arrayOf(me.certificate)
    override fun getPrivateKey(alias: String?) = me.key
    private companion object { const val NAME = "folderworx" }
}

/**
 * No authority vouches for a phone, so TLS only proves that the other side owns its key.
 * [greet] then decides whether that key belongs to a device the person has confirmed.
 */
@SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
private object AnyKey : X509ExtendedTrustManager() {
    override fun checkClientTrusted(c: Array<out X509Certificate>?, a: String?) = Unit
    override fun checkServerTrusted(c: Array<out X509Certificate>?, a: String?) = Unit
    override fun checkClientTrusted(c: Array<out X509Certificate>?, a: String?, s: Socket?) = Unit
    override fun checkServerTrusted(c: Array<out X509Certificate>?, a: String?, s: Socket?) = Unit
    override fun checkClientTrusted(c: Array<out X509Certificate>?, a: String?, e: SSLEngine?) = Unit
    override fun checkServerTrusted(c: Array<out X509Certificate>?, a: String?, e: SSLEngine?) = Unit
    override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
}

class Greeted(val id: String, val name: String, val isNew: Boolean)

/** The other device doesn't know this one, and nobody there is waiting for a new device. */
class NotExpected(name: String) : IOException("“$name” is not waiting for a new device. On it, open “Connect a device” in FolderWorX and try again.")
class NotConfirmed : IOException("The code was not confirmed on both devices.")

/**
 * The first words on a new connection. Devices that know each other go straight on. Otherwise both
 * screens show a code made from both keys. The first side commits to its random number before it sees
 * the other's, so somebody in between cannot search for keys that give the same code.
 */
fun greet(
    s: SSLSocket, client: Boolean, me: Identity, myName: String,
    knows: (String) -> Boolean, mayPair: () -> Boolean, confirm: (name: String, code: String) -> Boolean,
): Greeted {
    val out = DataOutputStream(s.outputStream.buffered())
    val input = DataInputStream(s.inputStream)
    val other = peerId(s)
    if (other == me.id) throw IOException("This is the same device.")
    val known = knows(other)
    val open = known || mayPair()
    out.writeInt(MAGIC); out.writeByte(VERSION); out.writeUTF(myName.take(60)); out.writeBoolean(known); out.writeBoolean(open); out.flush()
    if (input.readInt() != MAGIC) throw IOException("The other side is not FolderWorX.")
    val version = input.readUnsignedByte()
    val name = input.readUTF().filter { !it.isISOControl() }.take(60).ifBlank { "Device" }
    val theyKnow = input.readBoolean()
    val theyOpen = input.readBoolean()
    if (version != VERSION) throw IOException("“$name” has a different version of FolderWorX. Update both devices.")
    if (known && theyKnow) return Greeted(other, name, false)
    if (!open || !theyOpen) throw NotExpected(name)

    val mine = ByteArray(32).also(SecureRandom()::nextBytes)
    val theirs = ByteArray(32)
    if (client) {
        out.write(sha256(mine)); out.flush()
        input.readFully(theirs)
        out.write(mine); out.flush()
    } else {
        val promise = ByteArray(32).also(input::readFully)
        out.write(mine); out.flush()
        input.readFully(theirs)
        if (!MessageDigest.isEqual(promise, sha256(theirs))) throw IOException("The connection was tampered with.")
    }
    val (first, second) = if (client) me.id to other else other to me.id
    val (n1, n2) = if (client) mine to theirs else theirs to mine
    val hash = sha256("FolderWorX pairing".toByteArray(), first.toByteArray(), second.toByteArray(), n1, n2)
    val number = java.nio.ByteBuffer.wrap(hash).long.toULong() % 1_000_000uL
    val yes = confirm(name, number.toString().padStart(6, '0').chunked(3).joinToString(" "))
    out.writeBoolean(yes); out.flush()
    if (!yes || !input.readBoolean()) throw NotConfirmed()
    return Greeted(other, name, true)
}

private const val MAGIC = 0x46575831 // "FWX1"
private const val VERSION = 1
