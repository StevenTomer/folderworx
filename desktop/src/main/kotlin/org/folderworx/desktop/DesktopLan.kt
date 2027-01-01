package org.folderworx.desktop

import org.folderworx.link.Lan
import org.folderworx.link.LanDevice
import org.folderworx.net.Found
import org.folderworx.vfs.Location
import java.io.Closeable
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import javax.jmdns.JmDNS
import javax.jmdns.ServiceEvent
import javax.jmdns.ServiceInfo
import javax.jmdns.ServiceListener

/** Other devices on the same network, by mDNS on every network that this computer is on. */
class DesktopLan : Lan {
    override val staysAwake get() = true
    private val type = "${Lan.TYPE}.local."
    private val work = Executors.newCachedThreadPool { Thread(it, "mdns").apply { isDaemon = true } }

    /** Starting one takes seconds, so they are kept. Networks come and go, so each use looks which there are now. */
    private val kept = HashMap<InetAddress, CompletableFuture<JmDNS>>()
    private fun all(): List<CompletableFuture<JmDNS>> = synchronized(kept) {
        val now = addresses()
        kept.keys.filter { it !in now }.forEach { a -> kept.remove(a)?.thenAccept { j -> work.execute { runCatching { j.close() } } } }
        now.map { a -> kept.getOrPut(a) { CompletableFuture.supplyAsync({ JmDNS.create(a, "folderworx-${a.hashCode().toUInt()}") }, work) } }
    }

    fun warmUp() { all() }

    private fun everywhere(begin: (JmDNS) -> Unit, end: (JmDNS) -> Unit): Closeable {
        var ended = false
        val used = all()
        for (f in used) f.thenAcceptAsync({ j -> synchronized(used) { if (!ended) runCatching { begin(j) } } }, work)
        return Closeable { for (f in used) f.thenAcceptAsync({ j -> synchronized(used) { ended = true; runCatching { end(j) } } }, work) }
    }

    override fun announce(name: String, port: Int, mark: String): Closeable {
        val each = ConcurrentHashMap<JmDNS, ServiceInfo>()
        return everywhere({ j -> j.registerService(ServiceInfo.create(type, "FolderWorX-${mark.take(8)}", port, 0, 0, mapOf("n" to name.take(60), "m" to mark)).also { each[j] = it }) }, { j -> each.remove(j)?.let(j::unregisterService) })
    }

    override fun look(now: (List<LanDevice>) -> Unit): Closeable {
        val there = LinkedHashMap<String, LanDevice>()
        fun tell() = now(synchronized(there) { there.values.toList() })
        fun take(key: String, i: ServiceInfo) {
            val host = i.inet4Addresses.firstOrNull()?.hostAddress ?: return
            val name = i.getPropertyString("n").orEmpty().filter { !it.isISOControl() }.take(60)
            if (name.isBlank()) return
            synchronized(there) { there[key] = LanDevice(name, host, i.port, i.getPropertyString("m").orEmpty()) }
            tell()
        }
        val listener = object : ServiceListener {
            // What JmDNS knows from before is only told to those who ask.
            override fun serviceAdded(e: ServiceEvent) { work.execute { runCatching { e.dns.getServiceInfo(e.type, e.name, true, 4000)?.let { take(e.name, it) } } } }
            override fun serviceRemoved(e: ServiceEvent) { synchronized(there) { there.remove(e.name) }; tell() }
            override fun serviceResolved(e: ServiceEvent) = take(e.name, e.info)
        }
        return everywhere({ it.addServiceListener(type, listener) }, { it.removeServiceListener(type, listener) })
    }

    /** Servers that announce themselves. */
    fun servers(found: (Found) -> Unit): Closeable {
        val ends = SERVERS.map { (type, scheme) ->
            val t = "$type.local."
            fun take(i: ServiceInfo) { i.inet4Addresses.firstOrNull()?.hostAddress?.let { found(Found(scheme, i.name, it, i.port, type != "_webdav._tcp")) } }
            val listener = object : ServiceListener {
                override fun serviceAdded(e: ServiceEvent) { work.execute { runCatching { e.dns.getServiceInfo(e.type, e.name, true, 4000)?.let(::take) } } }
                override fun serviceRemoved(e: ServiceEvent) {}
                override fun serviceResolved(e: ServiceEvent) = take(e.info)
            }
            everywhere({ it.addServiceListener(t, listener) }, { it.removeServiceListener(t, listener) })
        }
        return Closeable { ends.forEach { it.close() } }
    }

    companion object {
        private val SERVERS = listOf("_smb._tcp" to Location.SMB, "_sftp-ssh._tcp" to Location.SFTP, "_ssh._tcp" to Location.SFTP, "_ftp._tcp" to Location.FTP, "_webdav._tcp" to Location.DAV, "_webdavs._tcp" to Location.DAV)

        /** Networks that only exist inside this computer, for containers and virtual machines. */
        fun addresses(): List<InetAddress> = runCatching {
            NetworkInterface.getNetworkInterfaces().toList().filter { i -> i.isUp && !i.isLoopback && !i.isPointToPoint && i.supportsMulticast() && !org.folderworx.link.Links.isInner(i.name) }
                .flatMap { it.inetAddresses.toList() }.filter { it is Inet4Address && (it.isSiteLocalAddress || it.isLinkLocalAddress) }.take(6)
        }.getOrDefault(emptyList())
    }
}
