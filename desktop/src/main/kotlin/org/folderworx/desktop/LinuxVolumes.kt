package org.folderworx.desktop

import org.folderworx.data.Volume
import org.folderworx.data.Volumes
import org.folderworx.link.SharedVolume
import org.folderworx.vfs.Location
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

class Mount(val source: String, val path: String, val type: String, val writable: Boolean) {
    val isNetwork get() = type in network
    /** Only looks like files. */
    val isPretend get() = type in pretend

    companion object {
        private val network = setOf("cifs", "smb3", "nfs", "nfs4", "sshfs", "fuse.sshfs", "fuse.rclone", "davfs", "fuse.davfs2", "9p", "ceph", "fuse.glusterfs", "afs")
        private val pretend = setOf("proc", "sysfs", "devtmpfs", "devpts", "cgroup", "cgroup2", "securityfs", "debugfs", "tracefs", "configfs", "bpf", "pstore", "efivarfs", "mqueue", "hugetlbfs", "fusectl", "binfmt_misc", "autofs", "rpc_pipefs", "nsfs", "fuse.portal", "fuse.gvfsd-fuse")

        fun all(text: String = runCatching { File("/proc/self/mounts").readText() }.getOrDefault("")): List<Mount> = text.lines().mapNotNull { l ->
            val p = l.split(' ')
            if (p.size < 4) null else Mount(plain(p[0]), plain(p[1]), p[2], "rw" in p[3].split(','))
        }

        /** Spaces and the like are written as "\040". */
        private fun plain(s: String) = Regex("""\\(\d{3})""").replace(s) { it.groupValues[1].toInt(8).toChar().toString() }
        fun of(path: String, all: List<Mount> = all()) = all.filter { it.path == "/" || path == it.path || path.startsWith(it.path + "/") }.maxByOrNull { it.path.length }
    }
}

/** The person's own folder, the whole disk, and whatever else is plugged in or mounted. */
class LinuxVolumes(private val home: String = Folders.home, private val mounts: () -> List<Mount> = { Mount.all() }) : Volumes {
    private val space = ConcurrentHashMap<String, Pair<Long, Long>>()
    private val asking = Executors.newCachedThreadPool { Thread(it, "free space").apply { isDaemon = true } }

    /** A network drive whose server is gone can take minutes to say so. Nobody waits for that; its last answer has to do. */
    private fun space(m: Mount?, path: String): Pair<Long, Long> {
        val ask = { File(path).let { it.totalSpace to it.usableSpace }.also { space[path] = it } }
        if (m?.isNetwork != true) return ask()
        asking.execute { ask() }
        return space[path] ?: (0L to 0L)
    }

    private fun isShown(m: Mount): Boolean {
        if (m.isPretend || m.path == "/" || m.path == home || m.path == "/home") return false
        if (listOf("/boot", "/efi", "/snap", "/var/", "/run/", "/sys", "/proc", "/dev", "/tmp", "/opt").any { m.path == it || m.path.startsWith(it.trimEnd('/') + "/") } && !m.path.startsWith("/run/media/")) return false
        // Containers put single files in place this way, too.
        if (!m.isNetwork && File(m.path).isFile) return false
        return m.isNetwork || m.source.startsWith("/dev/") || m.path.startsWith("/media/") || m.path.startsWith("/run/media/") || m.path.startsWith("/mnt/")
    }

    override fun list(): List<Volume> {
        val all = mounts()
        fun volume(name: String, path: String, removable: Boolean) = space(Mount.of(path, all), path).let { (total, free) -> Volume(name, Location.local(path), removable, total, free) }
        val more = all.filter(::isShown).distinctBy { it.path }.sortedBy { it.path.lowercase() }
        return (listOf(volume("Home", home, false), volume("Whole disk", "/", false)) +
            more.map { volume(it.path.substringAfterLast('/'), it.path, it.path.startsWith("/media/") || it.path.startsWith("/run/media/")) }).also { cached = it }
    }

    @Volatile private var cached: List<Volume>? = null
    private fun known() = cached ?: list()

    /** Searched when nothing else is asked for. The whole disk would take too long, and is mostly not the person's. */
    /** What other devices see: everything, by its name here. Two disks can have the same name. */
    fun shared(): List<SharedVolume> {
        val used = HashSet<String>()
        return known().map { v -> var n = v.name; var i = 2; while (!used.add(n)) n = "${v.name} ${i++}"; SharedVolume(n, v.location.path) }
    }

    override fun roots() = known().map { it.location.path }.filter { it != "/" }
    override fun volumeOf(l: Location) = if (!l.isLocal) null else known().filter { it.location.contains(l) }.maxByOrNull { it.location.path.length }
    override val internal = Location.local(home)
    override fun real(l: Location) = if (l.isLocal && (l.path == "/~" || l.path.startsWith("/~/"))) Location.local(home + l.path.drop(2)) else l
}
