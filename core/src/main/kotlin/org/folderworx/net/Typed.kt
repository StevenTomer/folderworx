package org.folderworx.net

import org.folderworx.vfs.Location
import org.folderworx.vfs.shownPath

/** What somebody typed to go somewhere: a path, or the address of something on a server. */
sealed interface Typed {
    data class Folder(val location: Location) : Typed
    /** A saved server, without saying where on it. */
    data class Start(val server: Server) : Typed
    /** A server that isn't in the list yet. */
    data class Unknown(val address: String) : Typed

    companion object {
        /** [here] is the folder that is shown, from which a path without a beginning counts. */
        fun parse(typed: String, here: Location?, home: Location, servers: List<Server>, windows: Boolean = Location.isWindows): Typed? {
            val text = typed.trim()
            val scheme = text.substringBefore("://", "").lowercase()
            return when {
                text.isEmpty() -> null
                windows && Location.startsWithDrive(text) -> Folder(Location(Location.LOCAL, "", Location.normalize(text.replace('\\', '/'))))
                windows && scheme.isEmpty() && (here ?: home).isLocal && '\\' in text && !text.startsWith("\\\\") -> parse(text.replace('\\', '/'), here, home, servers, windows)
                text == "~" || text.startsWith("~/") -> Folder(Location.local(home.path + text.drop(1)))
                text.startsWith("/") -> Folder(Location.local(text))
                // As other programs write it, with %20 for a space.
                scheme == Location.LOCAL -> text.substringAfter("://").let { if ('/' in it) Folder(Location.local(Address.unescape(it.substring(it.indexOf('/'))))) else null }
                scheme == Location.GDRIVE -> Location.parse(if ('/' in text.substringAfter("://")) text else "$text/")
                    ?.let { l -> Folder(servers.find { it.scheme == scheme && (it.id == l.authority || it.user.equals(l.authority, true)) }?.at(l.path) ?: l) }
                scheme.isEmpty() && !text.startsWith("\\\\") -> (here ?: home).let { Folder(it.copy(path = Location.normalize("${it.path}/$text"))) }
                else -> {
                    val a = Address.parse(text)
                    // Places that only this app has names for.
                    if (scheme.isNotEmpty() && a.scheme == null) return Location.parse(text)?.takeIf { it.scheme in OWN }?.let(::Folder)
                    if (a.host.isEmpty()) return null
                    val s = find(a, here, servers) ?: return Unknown(withoutPassword(text))
                    // "sftp://nas" is wherever that server begins, "sftp://nas/" its topmost folder.
                    if (a.path.isEmpty() && (s.scheme == Location.DAV || text.last() != '/')) Start(s) else Folder(s.at(a.path))
                }
            }
        }

        private val OWN = setOf(Location.PEER, Location.SAF, Location.ARCHIVE)

        private fun find(a: Address, here: Location?, servers: List<Server>): Server? {
            val scheme = a.scheme ?: Location.SMB
            return servers.filter { s ->
                s.scheme == scheme && (s.host.equals(a.host, true) || s.id == a.host) && (a.user == null || s.user.equals(a.user, true)) &&
                    // Who asks for an encrypted connection must not get another one.
                    (a.encrypted == null || s.encrypted == a.encrypted) && (a.port == null || s.port == a.port)
            }.minByOrNull { s -> if (s.id == here?.authority) 0 else if (s.port == Server.defaultPort(s.scheme, s.encrypted)) 1 else 2 }
        }

        private fun withoutPassword(text: String): String {
            val from = text.indexOf("://") + 3
            val host = text.substring(from).substringBefore('/')
            if (from < 3 || '@' !in host) return text
            return text.substring(0, from) + host.substringBeforeLast('@').substringBefore(':') + "@" + host.substringAfterLast('@') + text.substring(from + host.length)
        }

        /** The other way around: what to show for a place, so that typing it leads there again. */
        fun show(l: Location, servers: List<Server>): String {
            if (l.isLocal) return shownPath(l.path)
            val s = servers.find { it.id == l.authority && it.scheme == l.scheme } ?: return l.toString()
            if (s.scheme == Location.GDRIVE) return if (s.user.isEmpty()) l.toString() else "${s.scheme}://${s.user}${l.path}"
            val scheme = when (s.scheme) { Location.DAV -> if (s.encrypted) "https" else "http"; Location.FTP -> if (s.encrypted) "ftps" else "ftp"; else -> s.scheme }
            val user = if (s.user.isEmpty() || s.user.any { it in "/\\:" }) "" else "${s.user}@"
            val host = if (':' in s.host) "[${s.host}]" else s.host
            val port = if (s.port == Server.defaultPort(s.scheme, s.encrypted)) "" else ":${s.port}"
            val path = if (s.scheme == Location.DAV) l.path.split('/').joinToString("/") { java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20") } else l.path
            return "$scheme://$user$host$port$path"
        }
    }
}
