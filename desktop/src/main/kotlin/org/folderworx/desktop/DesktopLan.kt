package org.folderworx.desktop

import org.folderworx.link.Lan
import org.folderworx.link.LanDevice
import java.io.Closeable
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.Executors
import javax.jmdns.JmDNS
import javax.jmdns.ServiceEvent
import javax.jmdns.ServiceInfo
import javax.jmdns.ServiceListener

/** Other devices on the same network, by mDNS on every network that this computer is on. */
class DesktopLan : Lan {
    private val type = "${Lan.TYPE}.local."
    private val work = Executors.newCachedThreadPool { Thread(it, "mdns").apply { isDaemon = true } }

    /** Starting and ending can take seconds, so each has its own thread. */
    private fun everywhere(use: (JmDNS) -> Unit): Closeable {
        var ended = false
        val all = ArrayList<JmDNS>()
        for (a in addresses()) work.execute {
            val j = runCatching { JmDNS.create(a, "folderworx-${a.hashCode().toUInt()}") }.getOrNull() ?: return@execute
            val keep = synchronized(all) { if (!ended) all += j; !ended }
            if (keep) runCatching { use(j) } else j.close()
        }
        return Closeable { synchronized(all) { ended = true; all.toList() }.forEach { j -> work.execute { runCatching { j.unregisterAllServices(); j.close() } } } }
    }

    override fun announce(name: String, port: Int, mark: String): Closeable =
        everywhere { it.registerService(ServiceInfo.create(type, "FolderWorX-${mark.take(8)}", port, 0, 0, mapOf("n" to name.take(60), "m" to mark))) }

    override fun look(now: (List<LanDevice>) -> Unit): Closeable {
        val there = LinkedHashMap<String, LanDevice>()
        fun tell() = now(synchronized(there) { there.values.toList() })
        return everywhere { j ->
            j.addServiceListener(type, object : ServiceListener {
                override fun serviceAdded(e: ServiceEvent) { work.execute { runCatching { e.dns.requestServiceInfo(e.type, e.name, true) } } }
                override fun serviceRemoved(e: ServiceEvent) { synchronized(there) { there.remove(e.name) }; tell() }
                override fun serviceResolved(e: ServiceEvent) {
                    val host = e.info.inet4Addresses.firstOrNull()?.hostAddress ?: return
                    val name = e.info.getPropertyString("n").orEmpty().filter { !it.isISOControl() }.take(60)
                    if (name.isBlank()) return
                    synchronized(there) { there[e.name] = LanDevice(name, host, e.info.port, e.info.getPropertyString("m").orEmpty()) }
                    tell()
                }
            })
        }
    }

    companion object {
        /** Networks that only exist inside this computer, for containers and virtual machines. */
        fun addresses(): List<InetAddress> = runCatching {
            NetworkInterface.getNetworkInterfaces().toList().filter { i -> i.isUp && !i.isLoopback && !i.isPointToPoint && i.supportsMulticast() && !org.folderworx.link.Links.isInner(i.name) }
                .flatMap { it.inetAddresses.toList() }.filter { it is Inet4Address && (it.isSiteLocalAddress || it.isLinkLocalAddress) }.take(6)
        }.getOrDefault(emptyList())
    }
}
