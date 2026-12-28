package org.folderworx.net

import org.folderworx.vfs.Location
import java.io.IOException

/** A saved server. Secrets are kept apart from this, encrypted. */
data class Server(
    val id: String,
    /** [Location.SMB] or [Location.SFTP]. */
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
    /** SHA-256 fingerprint of the host key accepted earlier. SFTP only. */
    val hostKey: String? = null,
) {
    val name get() = label.ifBlank { host }
    val isGuest get() = scheme == Location.SMB && user.isBlank()
    fun at(path: String) = Location(scheme, id, Location.normalize(path))

    companion object {
        fun defaultPort(scheme: String) = if (scheme == Location.SMB) 445 else 22
    }
}

data class Secrets(val password: String = "", val privateKey: String = "")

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
