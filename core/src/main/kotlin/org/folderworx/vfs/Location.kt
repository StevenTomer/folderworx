package org.folderworx.vfs

import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Where a file or folder is, in any file system.
 *
 * [authority] is empty for local files, the saved server's id for smb, sftp, ftp and dav, and the
 * archive file's own location (as a string) for paths inside an archive.
 * [path] is absolute, uses "/", and never ends in "/" except for the root itself.
 */
data class Location(val scheme: String, val authority: String, val path: String) {
    val isRoot get() = path == "/"
    val name get() = path.substringAfterLast('/')
    val isLocal get() = scheme == LOCAL
    val isNetwork get() = scheme == SMB || scheme == SFTP || scheme == FTP || scheme == DAV || scheme == GDRIVE

    val parent: Location?
        get() = if (isRoot) null else copy(path = path.substringBeforeLast('/').ifEmpty { "/" })

    fun child(name: String): Location {
        require(isSafeName(name)) { "Not a valid name: $name" }
        return copy(path = if (isRoot) "/$name" else "$path/$name")
    }

    fun sameTree(other: Location) = scheme == other.scheme && authority == other.authority

    /** True when [other] is this folder or somewhere below it. */
    fun contains(other: Location) =
        sameTree(other) && (isRoot || other.path == path || other.path.startsWith("$path/"))

    /** The steps from the root to here, root first. */
    fun ancestry(): List<Location> = generateSequence(this) { it.parent }.toList().asReversed()

    override fun toString() = "$scheme://${URLEncoder.encode(authority, "UTF-8")}$path"

    companion object {
        const val LOCAL = "file"
        const val SMB = "smb"
        const val SFTP = "sftp"
        const val FTP = "ftp"
        const val DAV = "dav"
        const val GDRIVE = "gdrive"
        const val SAF = "saf"
        /** Another device running FolderWorX. */
        const val PEER = "peer"
        const val ARCHIVE = "archive"

        fun local(path: String) = Location(LOCAL, "", normalize(path))

        fun parse(text: String): Location? {
            val i = text.indexOf("://")
            if (i <= 0) return if (text.startsWith("/")) local(text) else null
            val rest = text.substring(i + 3)
            val slash = rest.indexOf('/')
            if (slash < 0) return null
            val authority = runCatching { URLDecoder.decode(rest.substring(0, slash), "UTF-8") }.getOrNull() ?: return null
            return Location(text.substring(0, i), authority, normalize(rest.substring(slash)))
        }

        /** Collapses "//", "." and "..", without ever climbing above the root. */
        fun normalize(path: String): String {
            val out = ArrayDeque<String>()
            for (part in path.split('/')) when (part) {
                "", "." -> Unit
                ".." -> out.removeLastOrNull()
                else -> out.addLast(part)
            }
            return out.joinToString("/", prefix = "/")
        }

        fun isSafeName(name: String) = name.isNotEmpty() && name != "." && name != ".." && '/' !in name && '\u0000' !in name
    }
}
