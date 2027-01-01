package org.folderworx.check

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import org.folderworx.link.StreamSocket
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket

// The layouts below are those of 64-bit Windows, the only one there is a version for.

@Suppress("FunctionName")
private interface Winsock : Library {
    fun WSAStartup(version: Short, data: Pointer): Int
    fun socket(family: Int, type: Int, protocol: Int): Pointer
    fun connect(s: Pointer, address: Pointer, size: Int): Int
    fun bind(s: Pointer, address: Pointer, size: Int): Int
    fun listen(s: Pointer, waiting: Int): Int
    fun getsockname(s: Pointer, address: Pointer, size: IntByReference): Int
    fun accept(s: Pointer, address: Pointer?, size: Pointer?): Pointer
    fun recv(s: Pointer, b: ByteArray, n: Int, flags: Int): Int
    fun send(s: Pointer, b: ByteArray, n: Int, flags: Int): Int
    fun shutdown(s: Pointer, how: Int): Int
    fun closesocket(s: Pointer): Int
    fun WSASetServiceW(query: Pointer, operation: Int, flags: Int): Int
}

@Suppress("FunctionName")
private interface BluetoothApi : Library {
    fun BluetoothFindFirstRadio(parameters: Pointer, radio: PointerByReference): Pointer?
    fun BluetoothFindRadioClose(find: Pointer): Boolean
    fun BluetoothFindFirstDevice(parameters: Pointer, device: Pointer): Pointer?
    fun BluetoothFindNextDevice(find: Pointer, device: Pointer): Boolean
    fun BluetoothFindDeviceClose(find: Pointer): Boolean
    fun BluetoothIsDiscoverable(radio: Pointer?): Boolean
    fun BluetoothEnableDiscovery(radio: Pointer?, on: Boolean): Boolean
    fun BluetoothEnableIncomingConnections(radio: Pointer?, on: Boolean): Boolean
}

@Suppress("FunctionName")
private interface Wlan : Library {
    fun WlanOpenHandle(version: Int, reserved: Pointer?, negotiated: IntByReference, handle: PointerByReference): Int
    fun WlanCloseHandle(h: Pointer, reserved: Pointer?): Int
    fun WlanEnumInterfaces(h: Pointer, reserved: Pointer?, list: PointerByReference): Int
    fun WlanQueryInterface(h: Pointer, id: Pointer, what: Int, reserved: Pointer?, size: IntByReference, data: PointerByReference, type: Pointer?): Int
    fun WlanSetProfile(h: Pointer, id: Pointer, flags: Int, xml: WString, security: WString?, overwrite: Boolean, reserved: Pointer?, reason: IntByReference): Int
    fun WlanDeleteProfile(h: Pointer, id: Pointer, name: WString, reserved: Pointer?): Int
    fun WlanConnect(h: Pointer, id: Pointer, parameters: Pointer, reserved: Pointer?): Int
    fun WlanDisconnect(h: Pointer, id: Pointer, reserved: Pointer?): Int
    fun WlanFreeMemory(p: Pointer)
}

private fun zeros(n: Long) = Memory(n).apply { clear() }

private const val FAILED = -1
private val NO_SOCKET: Long = Pointer.nativeValue(Pointer.createConstant(-1L))

/** Bluetooth through Windows' own sockets. */
class WindowsRadio : Radio {
    private val ws by lazy { Native.load("ws2_32", Winsock::class.java).also { it.WSAStartup(0x0202, zeros(512)) } }
    private val bt by lazy { try { Native.load("bluetoothapis", BluetoothApi::class.java) } catch (e: UnsatisfiedLinkError) { throw NotPossible("This Windows has no Bluetooth support.", e) } }

    override fun check() {
        val radio = PointerByReference()
        val f = bt.BluetoothFindFirstRadio(zeros(4).apply { setInt(0, 4) }, radio) ?: throw NotPossible("This computer has no Bluetooth adapter, or Bluetooth is switched off.")
        bt.BluetoothFindRadioClose(f)
    }

    override fun find(seconds: Int): List<Found> {
        val p = zeros(40).apply {
            setInt(0, 40)
            for (i in 4L..20L step 4) setInt(i, 1)
            setByte(24, (seconds / 1.28).toInt().coerceIn(1, 48).toByte())
        }
        val d = zeros(560).apply { setInt(0, 560) }
        val found = ArrayList<Found>()
        val f = bt.BluetoothFindFirstDevice(p, d) ?: return found
        do {
            val kind = d.getInt(16) shr 8 and 0x1f
            val a = d.getLong(8)
            val address = (5 downTo 0).joinToString(":") { "%02X".format(a shr (8 * it) and 0xff) }
            if (kind in listOf(0, 1, 2, 31)) found += Found(d.getWideString(64).ifBlank { "(no name)" }, address)
        } while (bt.BluetoothFindNextDevice(f, d))
        bt.BluetoothFindDeviceClose(f)
        return found
    }

    private fun uuid(at: Memory, from: Long) {
        at.setInt(from, (SERVICE.mostSignificantBits ushr 32).toInt())
        at.setShort(from + 4, (SERVICE.mostSignificantBits ushr 16).toShort())
        at.setShort(from + 6, SERVICE.mostSignificantBits.toShort())
        for (i in 0..7) at.setByte(from + 8 + i, (SERVICE.leastSignificantBits ushr (56 - 8 * i)).toByte())
    }

    private fun open(): Pointer = ws.socket(32, 1, 3).also { if (Pointer.nativeValue(it) == NO_SOCKET) throw IOException("Windows did not open a Bluetooth socket (${Native.getLastError()}).") }

    override val routes: Map<String, (String) -> Socket> = mapOf("Windows" to { address ->
        val s = open()
        val a = zeros(30)
        a.setShort(0, 32)
        a.setLong(2, address.replace(":", "").toLong(16))
        uuid(a, 10)
        if (ws.connect(s, a, 30) == FAILED) { val e = Native.getLastError(); ws.closesocket(s); throw IOException("The phone did not answer ($e).") }
        streams(s)
    })

    private fun streams(s: Pointer): Socket {
        val input = object : InputStream() {
            override fun read(): Int { val one = ByteArray(1); return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                val t = ByteArray(minOf(len, 16384))
                val n = ws.recv(s, t, t.size, 0)
                if (n < 0) throw IOException("The Bluetooth connection ended (${Native.getLastError()}).")
                if (n == 0) return -1
                t.copyInto(b, off, 0, n)
                return n
            }
        }
        val output = object : OutputStream() {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
            override fun write(b: ByteArray, off: Int, len: Int) {
                var at = off
                while (at < off + len) {
                    val t = b.copyOfRange(at, minOf(off + len, at + 16384))
                    val n = ws.send(s, t, t.size, 0)
                    if (n < 0) throw IOException("The Bluetooth connection ended (${Native.getLastError()}).")
                    at += n
                }
            }
        }
        return StreamSocket(input, output) { ws.shutdown(s, 2); ws.closesocket(s) }
    }

    override fun listen(arrived: (Socket) -> Unit): Closeable {
        val s = open()
        val a = zeros(30)
        a.setShort(0, 32)
        a.setInt(26, -1)
        if (ws.bind(s, a, 30) == FAILED || ws.listen(s, 4) == FAILED) { val e = Native.getLastError(); ws.closesocket(s); throw IOException("Windows does not let programs listen over Bluetooth ($e).") }
        ws.getsockname(s, a, IntByReference(30))
        // Tells other devices under which number to find this.
        val id = zeros(16).also { uuid(it, 0) }
        val name = Memory(64).apply { setWideString(0, "FolderWorX") }
        val where = zeros(40).apply { setPointer(0, a); setInt(8, 30); setInt(32, 1); setInt(36, 3) }
        val q = zeros(120).apply { setInt(0, 120); setPointer(8, name); setPointer(16, id); setInt(40, 16); setInt(88, 1); setPointer(96, where) }
        if (ws.WSASetServiceW(q, 0, 0) == FAILED) { val e = Native.getLastError(); ws.closesocket(s); throw IOException("Windows did not announce FolderWorX over Bluetooth ($e).") }
        val before = bt.BluetoothIsDiscoverable(null)
        if (!before) {
            bt.BluetoothEnableIncomingConnections(null, true)
            bt.BluetoothEnableDiscovery(null, true)
            if (!bt.BluetoothIsDiscoverable(null)) println("  Windows did not make this computer visible. If the phone can't see it, open\n  Settings > Bluetooth & devices > Add device on this computer meanwhile.")
        }
        Thread {
            while (true) {
                val n = ws.accept(s, null, null)
                if (Pointer.nativeValue(n) == NO_SOCKET) break
                Thread { arrived(streams(n)) }.apply { isDaemon = true }.start()
            }
        }.apply { isDaemon = true }.start()
        return Closeable {
            ws.WSASetServiceW(q, 2, 0)
            ws.closesocket(s)
            if (!before) bt.BluetoothEnableDiscovery(null, false)
            listOf(id, name, where, a).forEach { it.size() } // Windows reads these until now.
        }
    }

    override fun close() = Unit
}

/** Wi-Fi through Windows' own service. The network is removed again afterwards. */
class WindowsWifi : PrivateWifi {
    private val api by lazy { try { Native.load("wlanapi", Wlan::class.java) } catch (e: UnsatisfiedLinkError) { throw NotPossible("This Windows has no Wi-Fi support.", e) } }
    private var handle: Pointer? = null
    private lateinit var id: Memory
    private var joined = false
    private var wasConnected = false
    private var before: String? = null

    private fun state(): Int? {
        val r = PointerByReference()
        if (api.WlanEnumInterfaces(handle!!, null, r) != 0) return null
        val l = r.value
        return try { if (l.getInt(0) == 0) null else l.getInt(8 + 528) } finally { api.WlanFreeMemory(l) }
    }

    override fun check() {
        val h = PointerByReference()
        if (api.WlanOpenHandle(2, null, IntByReference(), h) != 0) throw NotPossible("The Windows Wi-Fi service is not running.")
        handle = h.value
        val r = PointerByReference()
        if (api.WlanEnumInterfaces(h.value, null, r) != 0 || r.value.getInt(0) == 0) throw NotPossible("This computer has no Wi-Fi adapter.")
        id = Memory(16).apply { write(0, r.value.getByteArray(8, 16), 0, 16) }
        api.WlanFreeMemory(r.value)
        // Left over if an earlier run was cut short.
        api.WlanDeleteProfile(h.value, id, WString(PROFILE), null)
    }

    private fun current(): String? {
        val r = PointerByReference()
        // Newer versions of Windows only tell this to programs that may know the location.
        if (api.WlanQueryInterface(handle!!, id, 7, null, IntByReference(), r, null) != 0) return null
        return try { r.value.getWideString(8).ifEmpty { null } } finally { api.WlanFreeMemory(r.value) }
    }

    private fun until(seconds: Int, good: (Int?) -> Boolean): Boolean {
        val end = System.nanoTime() + seconds * 1_000_000_000L
        while (System.nanoTime() < end) { if (good(state())) return true; Thread.sleep(200) }
        return false
    }

    private fun connect(profile: String): Int {
        val name = Memory((profile.length + 1) * 2L).apply { setWideString(0, profile) }
        return api.WlanConnect(handle!!, id, zeros(40).apply { setPointer(8, name); setInt(32, 1) }, null).also { name.size() }
    }

    override fun join(name: String, password: String) {
        wasConnected = state() == CONNECTED
        before = current()
        if (wasConnected && before == null) println("  (Windows does not say which network you were on, so it may not return by itself.)")
        val xml = """<?xml version="1.0"?><WLANProfile xmlns="http://www.microsoft.com/networking/WLAN/profile/v1"><name>$PROFILE</name><SSIDConfig><SSID><name>$name</name></SSID><nonBroadcast>true</nonBroadcast></SSIDConfig><connectionType>ESS</connectionType><connectionMode>manual</connectionMode><MSM><security><authEncryption><authentication>WPA2PSK</authentication><encryption>AES</encryption><useOneX>false</useOneX></authEncryption><sharedKey><keyType>passPhrase</keyType><protected>false</protected><keyMaterial>$password</keyMaterial></sharedKey></security></MSM></WLANProfile>"""
        val e = api.WlanSetProfile(handle!!, id, 2, WString(xml), null, true, null, IntByReference())
        if (e != 0) throw IOException("Windows did not accept the network ($e).")
        joined = true
        if (wasConnected) { api.WlanDisconnect(handle!!, id, null); until(10) { it == DISCONNECTED } }
        var last = 0
        repeat(3) {
            last = connect(PROFILE)
            if (last == 0 && until(30) { it == CONNECTED }) return
            Thread.sleep(1500)
        }
        throw IOException(if (last != 0) "Windows did not connect ($last)." else "Windows could not join the phone's network.")
    }

    override fun leave() {
        if (!joined) return
        joined = false
        api.WlanDeleteProfile(handle!!, id, WString(PROFILE), null)
        if (!wasConnected) { api.WlanDisconnect(handle!!, id, null); return }
        until(5) { it != CONNECTED }
        before?.let(::connect)
        if (!until(30) { it == CONNECTED }) throw IOException("The earlier network did not come back by itself.")
    }

    override fun close() { runCatching { leave() }; handle?.let { api.WlanCloseHandle(it, null) }; handle = null }

    private companion object { const val PROFILE = "FolderWorX link"; const val CONNECTED = 1; const val DISCONNECTED = 4 }
}
