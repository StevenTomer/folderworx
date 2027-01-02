package org.folderworx.vfs

import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Where a file or folder is, in any file system.
 *
 * [authority] is empty for local files, the saved server's id for smb, sftp, ftp and dav, and the
 * archive file's own location (as a string) for paths inside an archive.
 * [path] is absolute, uses "/", and never ends in "/" except for the root itself.
 * On Windows, "C:\\Users" is "/C:/Users", and the root holds the drives.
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

        /** Takes the system's own way to write a path, too. */
        fun local(path: String) = Location(LOCAL, "", normalize(if (isWindows) path.replace('\\', '/') else path))

        val isWindows = File.separatorChar == '\\'
        private val drive = Regex("^/?[A-Za-z]:([/\\\\].*)?$")
        /** Whether this is how a whole path is written on Windows: "C:", "C:/x" or "C:\\x". */
        fun startsWithDrive(text: String) = drive.matches(text)

        fun parse(text: String): Location? {
            val i = text.indexOf("://")
            if (i <= 0) return if (text.startsWith("/") || isWindows && startsWithDrive(text)) local(text) else null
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

/** What Java and the system call this local place. */
val Location.file: File get() = localFile(path)

fun localFile(path: String): File = when {
    !Location.isWindows -> File(path)
    // "C:" alone would be whatever folder is current on that drive.
    path.length == 3 && path[2] == ':' -> File(path.drop(1) + "\\")
    else -> File(path)
}

/** How people on this system write the path of a local place. */
fun shownPath(path: String, windows: Boolean = Location.isWindows): String = if (!windows || !Location.startsWithDrive(path)) path else path.trimStart('/').replace('/', '\\').let { if (it.length == 2) "$it\\" else it }

/**
 * Where a path really leads, with every link in it followed. What does not exist yet is taken as it is written.
 * File.canonicalPath is no use for this: on Windows it leaves links as they are.
 */
fun File.leadsTo(): String {
    if (!Location.isWindows) return canonicalPath
    var there = toPath().toAbsolutePath().normalize()
    val rest = ArrayList<String>()
    // Only what is certainly not there is skipped. Anything else that can't be followed is an error.
    while (java.nio.file.Files.notExists(there, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
        rest += there.fileName?.toString() ?: break
        there = there.parent
    }
    return rest.asReversed().fold(there.toRealPath()) { p, n -> p.resolve(n) }.toString()
}

/** Puts a finished file in the place of an older one. Plain renaming refuses that on Windows. */
fun File.moveOver(to: File) { java.nio.file.Files.move(toPath(), to.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING) }
