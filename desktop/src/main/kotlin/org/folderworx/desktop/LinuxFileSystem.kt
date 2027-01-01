package org.folderworx.desktop

import org.folderworx.vfs.LocalFileSystem
import org.folderworx.vfs.Location
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission

/** Local files with what Linux adds: access rights, links, and disks that are mounted inside others. */
class LinuxFileSystem(private val mounts: () -> List<Mount> = { Mount.all() }) : LocalFileSystem({ "You don’t have permission for “$it”." }) {
    override val linksAsLinks get() = true

    override fun copyRights(from: Location, to: Location) {
        // A copy never becomes more open than a new file would be, apart from being a program.
        val original = Files.getPosixFilePermissions(path(from))
        val fresh = Files.getPosixFilePermissions(path(to))
        val run = setOf(PosixFilePermission.OWNER_EXECUTE, PosixFilePermission.GROUP_EXECUTE, PosixFilePermission.OTHERS_EXECUTE)
        Files.setPosixFilePermissions(path(to), original.filter { it in fresh || it in run || it == PosixFilePermission.OWNER_READ || it == PosixFilePermission.OWNER_WRITE }.toSet())
    }

    override fun copyLink(from: Location, to: Location): Boolean {
        link(to, Files.readSymbolicLink(path(from)), from.name)
        return true
    }

    override fun makeLink(at: Location, target: String): Boolean {
        link(at, java.nio.file.Path.of(target), at.name)
        return true
    }

    private fun link(to: Location, target: java.nio.file.Path, name: String) {
        try {
            Files.createSymbolicLink(path(to), target)
        } catch (e: UnsupportedOperationException) {
            throw IOException("Links can’t be stored there.", e)
        } catch (e: java.nio.file.FileSystemException) {
            throw IOException("The link “$name” could not be copied there.", e)
        }
    }

    override fun isProgram(location: Location) = runCatching { PosixFilePermission.OWNER_EXECUTE in Files.getPosixFilePermissions(path(location)) }.getOrDefault(false)

    /** Whoever may read it may run it, as with any newly made program. */
    override fun makeProgram(location: Location) {
        val now = Files.getPosixFilePermissions(path(location))
        val run = mapOf(PosixFilePermission.OWNER_READ to PosixFilePermission.OWNER_EXECUTE, PosixFilePermission.GROUP_READ to PosixFilePermission.GROUP_EXECUTE, PosixFilePermission.OTHERS_READ to PosixFilePermission.OTHERS_EXECUTE)
        Files.setPosixFilePermissions(path(location), now + now.mapNotNull { run[it] })
    }

    private class Known(val at: Long, val places: Set<String>)
    @Volatile private var known = Known(0, emptySet())
    override fun belongs(dir: Location): Boolean {
        val now = System.nanoTime()
        // Your own folder may be a disk of its own, but is a part of the whole.
        if (known.at == 0L || now - known.at > 5_000_000_000) known = Known(now, mounts().filter { it.path !in parts && (it.isPretend || it.isNetwork || it.source.startsWith("/dev/") || it.type == "tmpfs") }.map { it.path }.toSet())
        return dir.path !in known.places
    }
    private val parts = setOf("/", "/home", "/usr", "/var", "/opt", "/boot", "/srv", Folders.home)
}
