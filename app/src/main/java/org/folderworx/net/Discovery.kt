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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.folderworx.vfs.Location
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.UUID

data class Found(val scheme: String, val name: String, val host: String, val port: Int)

/** Servers that announce themselves on the local network, for as long as somebody is looking. */
@SuppressLint("MissingPermission")
@Suppress("DEPRECATION") // The newer resolve call needs API 34.
fun discover(context: Context): Flow<Found> = callbackFlow {
    val nsd = context.getSystemService(NsdManager::class.java)
    val listeners = ArrayList<NsdManager.DiscoveryListener>()
    val waiting = ArrayDeque<Pair<NsdServiceInfo, String>>()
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
                i.host?.hostAddress?.let { trySend(Found(scheme, i.serviceName, it, i.port)) }
                done()
            }
        })
    }

    for ((type, scheme) in listOf("_smb._tcp" to Location.SMB, "_sftp-ssh._tcp" to Location.SFTP, "_ssh._tcp" to Location.SFTP)) {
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
    if (socket != null) launch(Dispatchers.IO) {
        val probe = """<?xml version="1.0" encoding="utf-8"?><soap:Envelope xmlns:soap="http://www.w3.org/2003/05/soap-envelope" xmlns:wsa="http://schemas.xmlsoap.org/ws/2004/08/addressing" xmlns:wsd="http://schemas.xmlsoap.org/ws/2005/04/discovery" xmlns:wsdp="http://schemas.xmlsoap.org/ws/2006/02/devprof"><soap:Header><wsa:To>urn:schemas-xmlsoap-org:ws:2005:04:discovery</wsa:To><wsa:Action>http://schemas.xmlsoap.org/ws/2005/04/discovery/Probe</wsa:Action><wsa:MessageID>urn:uuid:${UUID.randomUUID()}</wsa:MessageID></soap:Header><soap:Body><wsd:Probe><wsd:Types>wsdp:Device</wsd:Types></wsd:Probe></soap:Body></soap:Envelope>""".toByteArray()
        runCatching {
            repeat(2) { socket.send(DatagramPacket(probe, probe.size, InetAddress.getByName("239.255.255.250"), 3702)) }
            val buffer = ByteArray(16_384)
            while (isActive) {
                val p = DatagramPacket(buffer, buffer.size)
                try { socket.receive(p) } catch (_: java.net.SocketTimeoutException) { continue }
                val answer = String(p.data, 0, p.length)
                // Printers and cameras answer as well. Computers call themselves "Computer".
                if ("Computer" !in answer) continue
                val host = p.address.hostAddress ?: continue
                val name = runCatching { p.address.canonicalHostName.takeIf { it != host }?.substringBefore('.') }.getOrNull()
                trySend(Found(Location.SMB, name ?: "Windows computer", host, 445))
            }
        }
    }
    awaitClose {
        listeners.forEach { runCatching { nsd.stopServiceDiscovery(it) } }
        socket?.close()
        runCatching { lock?.release() }
    }
}
