package org.folderworx.link

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import java.io.Closeable
import java.net.Inet4Address

/** Other devices on the same network, by Android's own mDNS. */
@Suppress("DEPRECATION") // The newer resolve call needs API 34.
class AndroidLan(private val context: Context) : Lan {
    private val nsd get() = context.getSystemService(NsdManager::class.java)
    override val isAllowed get() = Build.VERSION.SDK_INT < 37 || context.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED

    override fun announce(name: String, port: Int, mark: String): Closeable {
        val info = NsdServiceInfo().apply { serviceName = "FolderWorX-${mark.take(8)}"; serviceType = Lan.TYPE; this.port = port; setAttribute("n", name.take(60)); setAttribute("m", mark) }
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(i: NsdServiceInfo) = Unit
            override fun onRegistrationFailed(i: NsdServiceInfo, code: Int) = Unit
            override fun onServiceUnregistered(i: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(i: NsdServiceInfo, code: Int) = Unit
        }
        nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, l)
        return Closeable { runCatching { nsd.unregisterService(l) } }
    }

    override fun look(now: (List<LanDevice>) -> Unit): Closeable {
        val there = LinkedHashMap<String, LanDevice>()
        val waiting = ArrayDeque<NsdServiceInfo>()
        var busy = false
        fun tell() = now(synchronized(there) { there.values.toList() })
        // Older versions of Android can only look up one name at a time.
        fun next() {
            val i = synchronized(waiting) { if (busy) return; waiting.removeFirstOrNull()?.also { busy = true } ?: return }
            fun done() { synchronized(waiting) { busy = false }; next() }
            nsd.resolveService(i, object : NsdManager.ResolveListener {
                override fun onResolveFailed(i: NsdServiceInfo, code: Int) = done()
                override fun onServiceResolved(i: NsdServiceInfo) {
                    val host = (if (Build.VERSION.SDK_INT >= 34) i.hostAddresses.firstOrNull { it is Inet4Address } ?: i.host else i.host)?.hostAddress
                    fun text(k: String) = i.attributes[k]?.decodeToString().orEmpty()
                    val name = text("n").filter { !it.isISOControl() }.take(60)
                    if (host != null && name.isNotBlank()) { synchronized(there) { there[i.serviceName] = LanDevice(name, host, i.port, text("m")) }; tell() }
                    done()
                }
            })
        }
        val l = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(i: NsdServiceInfo) { synchronized(waiting) { waiting += i }; next() }
            override fun onServiceLost(i: NsdServiceInfo) { synchronized(there) { there.remove(i.serviceName) }; tell() }
            override fun onDiscoveryStarted(t: String) = Unit
            override fun onDiscoveryStopped(t: String) = Unit
            override fun onStartDiscoveryFailed(t: String, code: Int) = Unit
            override fun onStopDiscoveryFailed(t: String, code: Int) = Unit
        }
        val lock = context.applicationContext.getSystemService(WifiManager::class.java)?.createMulticastLock("folderworx-devices")
        runCatching { lock?.acquire() }
        nsd.discoverServices(Lan.TYPE, NsdManager.PROTOCOL_DNS_SD, l)
        return Closeable { runCatching { nsd.stopServiceDiscovery(l) }; runCatching { lock?.release() } }
    }
}
