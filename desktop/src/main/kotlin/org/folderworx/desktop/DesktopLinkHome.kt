package org.folderworx.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.folderworx.link.Identity
import org.folderworx.link.LinkHome
import org.folderworx.net.Vault
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.math.BigInteger
import java.net.InetAddress
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date

class DesktopLinkHome(private val file: File, private val vault: Vault) : LinkHome {
    override val name: String by lazy {
        // The name people gave their computer, or else the one it has in the network.
        runCatching { File("/etc/machine-info").readLines().firstOrNull { it.startsWith("PRETTY_HOSTNAME=") }?.substringAfter('=')?.trim('"')?.ifBlank { null } }.getOrNull()
            ?: runCatching { File("/etc/hostname").readText().trim().ifBlank { null } }.getOrNull() ?: runCatching { InetAddress.getLocalHost().hostName }.getOrDefault("PC")
    }
    override val system get() = "Linux"

    /** While this is on, closing the window leaves the app running. */
    var staysOn by mutableStateOf(false); private set
    override fun stayOn(on: Boolean) { staysOn = on }
    override fun stayAwake() {}

    @Synchronized
    override fun identity(): Identity {
        // Without its key it is lost for good. Other devices then ask for the code once more.
        if (file.exists()) try { return read() } catch (_: java.security.GeneralSecurityException) {}
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val n = X500Name("CN=FolderWorX")
        val c = JcaX509CertificateConverter().getCertificate(
            // Nobody looks at the dates. What counts is the key.
            JcaX509v3CertificateBuilder(n, BigInteger.ONE, Date(0), Date(4_102_444_800_000), n, pair.public).build(JcaContentSignerBuilder("SHA256withECDSA").build(pair.private)),
        )
        file.parentFile.makePrivateFolder()
        val fresh = File(file.path + ".new")
        DataOutputStream(fresh.outputStream()).use { o ->
            for (b in listOf(c.encoded, vault.seal(pair.private.encoded, TIE))) { o.writeInt(b.size); o.write(b) }
        }
        fresh.renameTo(file)
        return Identity(pair.private, c)
    }

    private fun read(): Identity = DataInputStream(file.inputStream()).use { i ->
        fun part() = ByteArray(i.readInt().also { require(it in 1..10_000) }).also(i::readFully)
        val c = CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(part())) as X509Certificate
        Identity(KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(vault.open(part(), TIE))), c)
    }

    private companion object { val TIE = "device key".toByteArray() }
}
