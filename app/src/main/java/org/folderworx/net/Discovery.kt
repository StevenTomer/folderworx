package org.folderworx.net

import android.annotation.SuppressLint
import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import org.folderworx.vfs.Location
import java.net.DatagramSocket
import java.net.Inet4Address

/** Servers on the local network, for as long as somebody is looking. A null says that every address has been tried. */
@SuppressLint("MissingPermission")
@Suppress("DEPRECATION") // The newer resolve call needs API 34.
fun discover(context: Context): Flow<Found?> = callbackFlow {
    val nsd = context.getSystemService(NsdManager::class.java)
    val listeners = ArrayList<NsdManager.DiscoveryListener>()
    val waiting = ArrayDeque<Pair<NsdServiceInfo, String>>()
    val plain = "_webdav._tcp"
    var busy = false

    // Older versions of Android can only look up one name at a time.
    fun next() {
        val (info, scheme) = synchronized(waiting) {
            if (busy) return
            waiting.removeFirstOrNull()?.also { busy = true } ?: return
        }
        fun done() {
            synchronized(waiting) { busy = false }
            next()
        }
        nsd.resolveService(info, object : NsdManager.ResolveListener {
            override fun onResolveFailed(i: NsdServiceInfo, code: Int) = done()
            override fun onServiceResolved(i: NsdServiceInfo) {
                val address = if (android.os.Build.VERSION.SDK_INT >= 34) i.hostAddresses.firstOrNull { it is Inet4Address } ?: i.host else i.host
                address?.hostAddress?.let { trySend(Found(scheme, i.serviceName, it, i.port, plain !in i.serviceType)) }
                done()
            }
        })
    }

    for ((type, scheme) in listOf("_smb._tcp" to Location.SMB, "_sftp-ssh._tcp" to Location.SFTP, "_ssh._tcp" to Location.SFTP, "_ftp._tcp" to Location.FTP, plain to Location.DAV, "_webdavs._tcp" to Location.DAV)) {
        val l = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(i: NsdServiceInfo) {
                synchronized(waiting) { waiting += i to scheme }
                next()
            }
            override fun onServiceLost(i: NsdServiceInfo) = Unit
            override fun onDiscoveryStarted(t: String) = Unit
            override fun onDiscoveryStopped(t: String) = Unit
            override fun onStartDiscoveryFailed(t: String, code: Int) = Unit
            override fun onStopDiscoveryFailed(t: String, code: Int) = Unit
        }
        runCatching { nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, l) }.onSuccess { listeners += l }
    }

    // Windows computers answer to WS-Discovery instead.
    val lock = context.applicationContext.getSystemService(WifiManager::class.java)?.createMulticastLock("folderworx")
    runCatching { lock?.acquire() }
    val socket = runCatching { DatagramSocket().apply { soTimeout = 1000 } }.getOrNull()
    if (socket != null) launch(Dispatchers.IO) { askWindows(socket) { trySend(it) } }
    // Many computers and routers announce nothing at all, so knock on every door in the house too.
    launch(Dispatchers.IO) { knock { trySend(it) }; trySend(null) }

    awaitClose {
        listeners.forEach { runCatching { nsd.stopServiceDiscovery(it) } }
        socket?.close()
        runCatching { lock?.release() }
    }
}
