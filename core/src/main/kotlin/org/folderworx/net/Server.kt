package org.folderworx.net

import org.folderworx.vfs.Location
import java.io.IOException

/** A saved server. Secrets are kept apart from this, encrypted. */
data class Server(
    val id: String,
    /** [Location.SMB], [Location.SFTP], [Location.FTP], [Location.DAV] or [Location.GDRIVE]. */
    val scheme: String,
    val label: String,
    val host: String,
    val port: Int = defaultPort(scheme),
    val user: String = "",
    val domain: String = "",
    /** Where to start, or empty for the server's own idea of home. */
    val start: String = "",
    val useKey: Boolean = false,
    val askPassword: Boolean = false,
    /** SHA-256 fingerprint of the host key, or of a certificate nobody vouches for, accepted earlier. */
    val hostKey: String? = null,
    /** FTP and WebDAV only; the others always are. */
    val encrypted: Boolean = true,
) {
    val name get() = label.ifBlank { host }
    val isGuest get() = scheme != Location.SFTP && user.isBlank()
    val kind get() = when (scheme) { Location.SMB -> "Windows share"; Location.SFTP -> "SFTP"; Location.FTP -> "FTP"; Location.GDRIVE -> "Google Drive"; else -> "WebDAV" }
    /** On the same network, as far as the address tells. */
    val seemsLocal get() = '.' !in host || Regex("""(10|127|169\.254|192\.168|172\.(1[6-9]|2\d|3[01]))\..*[\d.]+""").matches(host) || Regex("""(?i).*\.(local|lan|home|internal|localdomain|home\.arpa|box)""").matches(host)
    fun at(path: String) = Location(scheme, id, Location.normalize(path))

    companion object {
        fun defaultPort(scheme: String, encrypted: Boolean = true) = when (scheme) {
            Location.SMB -> 445
            Location.SFTP -> 22
            Location.FTP -> 21
            else -> if (encrypted) 443 else 80
        }
    }
}

data class Secrets(val password: String = "", val privateKey: String = "")

/** What somebody typed or pasted as an address, taken apart. What it doesn't say is null. */
data class Address(val host: String, val port: Int?, val path: String, val scheme: String?, val encrypted: Boolean?, val user: String? = null) {
    companion object {
        private val kinds = mapOf(
            "smb" to (Location.SMB to null), "sftp" to (Location.SFTP to null), "ssh" to (Location.SFTP to null), "ftp" to (Location.FTP to null),
            "ftps" to (Location.FTP to true), "ftpes" to (Location.FTP to true), "http" to (Location.DAV to false), "https" to (Location.DAV to true),
            "dav" to (Location.DAV to false), "davs" to (Location.DAV to true), "webdav" to (Location.DAV to false), "webdavs" to (Location.DAV to true),
        )

        fun parse(text: String): Address {
            var rest = text.trim()
            // Windows writes them the other way around. Elsewhere they can be part of a name.
            if ("://" !in rest || rest.startsWith("smb:", true)) rest = rest.replace('\\', '/')
            val kind = kinds[rest.substringBefore("://", "").lowercase()]
            if ("://" in rest) rest = rest.substringAfter("://")
            rest = rest.trimStart('/')
            val raw = rest.substringAfter('/', "").trim('/')
            // Web addresses spell special characters as %20 and the like; the others are typed as they are.
            val path = if (kind?.first == Location.DAV) unescape(raw.substringBefore('?').substringBefore('#').trim('/')) else raw
            var host = rest.substringBefore('/')
            // A password in an address is left out on purpose: it would be on screen, and kept without asking.
            val user = if ('@' in host) host.substringBeforeLast('@').substringBefore(':').trim().ifEmpty { null } else null
            host = host.substringAfterLast('@')
            var port: Int? = null
            // An IPv6 address has colons of its own.
            Regex("""^(\[.*]|[^:]*):(\d{1,5})$""").find(host)?.let { host = it.groupValues[1]; port = it.groupValues[2].toInt() }
            return Address(host.removeSurrounding("[", "]"), port, if (path.isEmpty()) "" else "/$path", kind?.first, kind?.second, user)
        }

        internal fun unescape(s: String): String = runCatching { java.net.URLDecoder.decode(s.replace("+", "%2B"), "UTF-8") }.getOrDefault(s)
    }
}

/** What the file systems need to know. Kept small so they can be tested without Android. */
interface ServerDirectory {
    fun find(id: String): Server?
    fun secrets(server: Server): Secrets?
}

/** Something only the person can settle before the connection can go on. */
sealed class ConnectionQuestion(val server: Server, message: String) : IOException(message)
class PasswordNeeded(server: Server, val wrong: Boolean) :
    ConnectionQuestion(server, if (wrong) "${server.name} did not accept the user name and password." else "${server.name} needs a password.")
class HostKeyUnknown(server: Server, val fingerprint: String) : ConnectionQuestion(server, "${server.name} has not been used before.")
class HostKeyChanged(server: Server, val fingerprint: String) :
    ConnectionQuestion(server, "The identity of ${server.name} has changed. Connection refused.")

class ServerGone : IOException("This server is no longer in your list.")

internal fun unreachable(server: Server, e: Throwable): IOException = when (generateSequence(e) { it.cause }.last()) {
    is java.net.UnknownHostException -> IOException("“${server.host}” was not found on the network.", e)
    is java.net.ConnectException, is java.net.NoRouteToHostException -> IOException("${server.host} refused the connection or is turned off.", e)
    is java.net.SocketTimeoutException, is java.util.concurrent.TimeoutException -> IOException("${server.host} did not answer.", e)
    else -> IOException("Lost the connection to ${server.name}: ${e.message ?: e.javaClass.simpleName}", e)
}
