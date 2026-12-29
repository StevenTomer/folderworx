package org.folderworx.net

import okhttp3.OkHttpClient
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSession
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Decides whether a server with TLS is the right one. A certificate that Android accepts and that is
 * made out to this address is fine. Servers at home rarely have one, so otherwise the person is asked
 * once, and from then on it has to be exactly the certificate they accepted.
 */
class Certificates(private val server: Server) : X509TrustManager, HostnameVerifier {
    /** Why the last connection was refused, if it was up to the person. */
    @Volatile var question: ConnectionQuestion? = null
        private set

    private fun accepted(c: X509Certificate): Boolean {
        val seen = fingerprint(c)
        question = when (server.hostKey) {
            seen -> null
            null -> HostKeyUnknown(server, seen)
            else -> HostKeyChanged(server, seen)
        }
        return question == null
    }

    override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
        try {
            system.checkServerTrusted(chain, authType)
        } catch (e: CertificateException) {
            if (!accepted(chain[0])) throw e
        }
    }

    /** The first check does not look at the name in the certificate, so this has to follow every handshake. */
    override fun verify(host: String, session: SSLSession): Boolean {
        val c = session.peerCertificates[0] as X509Certificate
        if (server.hostKey == fingerprint(c)) return true
        return names.verify(host, session) || accepted(c)
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) = throw CertificateException()
    override fun getAcceptedIssuers(): Array<X509Certificate> = system.acceptedIssuers

    fun context(): SSLContext = SSLContext.getInstance("TLS").apply { init(null, arrayOf(this@Certificates), null) }

    companion object {
        private val system by lazy {
            TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(null as KeyStore?) }
                .trustManagers.filterIsInstance<X509TrustManager>().first()
        }
        private val names by lazy { OkHttpClient().hostnameVerifier }

        /** The form browsers and openssl show. */
        fun fingerprint(c: X509Certificate) = MessageDigest.getInstance("SHA-256").digest(c.encoded).joinToString(":") { "%02X".format(it) }
    }
}
