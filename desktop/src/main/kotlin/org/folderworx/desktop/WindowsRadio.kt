package org.folderworx.desktop

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.WinNT.HANDLE
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import org.folderworx.link.Links
import org.folderworx.link.RadioConnection
import org.folderworx.link.RadioDoor
import org.folderworx.link.StreamSocket
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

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
    fun BluetoothGetDeviceInfo(radio: Pointer?, device: Pointer): Int
    fun BluetoothFindDeviceClose(find: Pointer): Boolean
    fun BluetoothIsDiscoverable(radio: Pointer?): Boolean
    fun BluetoothEnableDiscovery(radio: Pointer?, on: Boolean): Boolean
    fun BluetoothEnableIncomingConnections(radio: Pointer?, on: Boolean): Boolean
}

internal fun zeros(n: Long) = Memory(n).apply { clear() }

private const val FAILED = -1
private val NO_SOCKET: Long = Pointer.nativeValue(Pointer.createConstant(-1L))

/** Bluetooth through Windows' own sockets. */
class WindowsRadio : PcRadio {
    private val ws by lazy { Native.load("ws2_32", Winsock::class.java).also { it.WSAStartup(0x0202, zeros(512)) } }
    private val bt by lazy { try { Native.load("bluetoothapis", BluetoothApi::class.java) } catch (e: UnsatisfiedLinkError) { throw IOException("This computer has no Bluetooth.", e) } }

    /** What was true when last asked. The screen must not wait for the answer. */
    @Volatile private var there = false
    override val exists get() = there
    override val isOn get() = there
    override val isAllowed get() = true
    override val name: String? get() = System.getenv("COMPUTERNAME")

    override fun refresh() {
        there = runCatching {
            val radio = PointerByReference()
            bt.BluetoothFindFirstRadio(zeros(4).apply { setInt(0, 4) }, radio)?.let { f -> bt.BluetoothFindRadioClose(f); Kernel32.INSTANCE.CloseHandle(HANDLE(radio.value)) } != null
        }.getOrDefault(false)
    }

    private fun number(address: String) = address.replace(":", "").toLong(16)
    private fun text(a: Long) = (5 downTo 0).joinToString(":") { "%02X".format(a shr (8 * it) and 0xff) }

    override fun nameOf(address: String): String? = runCatching {
        val d = zeros(560).apply { setInt(0, 560); setLong(8, number(address)) }
        if (bt.BluetoothGetDeviceInfo(null, d) == 0) d.getWideString(64).ifBlank { null } else null
    }.getOrNull()

    /** Windows looks for a while and then tells all at once. In two parts, the first answers are there sooner. */
    override fun search(seconds: Int, found: (List<Near>) -> Unit) {
        refresh()
        if (!there) throw IOException("This computer has no Bluetooth, or it is switched off.")
        val all = LinkedHashMap<String, Near>()
        repeat(2) { look(seconds / 2).forEach { all[it.address] = it }; found(all.values.toList()); if (Thread.interrupted()) throw InterruptedException() }
    }

    private fun look(seconds: Int): List<Near> {
        val p = zeros(40).apply {
            setInt(0, 40)
            for (i in 4L..20L step 4) setInt(i, 1)
            setByte(24, (seconds / 1.28).toInt().coerceIn(1, 48).toByte())
        }
        val d = zeros(560).apply { setInt(0, 560) }
        val found = ArrayList<Near>()
        val f = bt.BluetoothFindFirstDevice(p, d) ?: return found
        do {
            // Phones, computers, and what doesn't say what it is.
            val kind = d.getInt(16) shr 8 and 0x1f
            val name = d.getWideString(64)
            if (kind in listOf(0, 1, 2, 31) && name.isNotBlank()) found += Near(name, text(d.getLong(8)))
        } while (bt.BluetoothFindNextDevice(f, d))
        bt.BluetoothFindDeviceClose(f)
        return found
    }

    @Volatile private var shownBefore = true
    override fun show(on: Boolean) {
        runCatching {
            if (on) { shownBefore = bt.BluetoothIsDiscoverable(null); if (!shownBefore) { bt.BluetoothEnableIncomingConnections(null, true); bt.BluetoothEnableDiscovery(null, true) } }
            else if (!shownBefore) bt.BluetoothEnableDiscovery(null, false)
        }
    }

    private fun uuid(at: Memory, from: Long) {
        at.setInt(from, (Links.SERVICE.mostSignificantBits ushr 32).toInt())
        at.setShort(from + 4, (Links.SERVICE.mostSignificantBits ushr 16).toShort())
        at.setShort(from + 6, Links.SERVICE.mostSignificantBits.toShort())
        for (i in 0..7) at.setByte(from + 8 + i, (Links.SERVICE.leastSignificantBits ushr (56 - 8 * i)).toByte())
    }

    private fun open(): Pointer = ws.socket(32, 1, 3).also { if (Pointer.nativeValue(it) == NO_SOCKET) throw IOException("Windows did not open a Bluetooth socket (${Native.getLastError()}).") }

    override fun connect(address: String): Socket {
        val s = open()
        val a = zeros(30)
        a.setShort(0, 32)
        a.setLong(2, number(address))
        uuid(a, 10)
        if (ws.connect(s, a, 30) == FAILED) { val e = Native.getLastError(); ws.closesocket(s); throw IOException("The device did not answer over Bluetooth ($e).") }
        return streams(s)
    }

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
        val closed = AtomicBoolean()
        // Only once, as the number may belong to another one by then.
        return StreamSocket(input, output) { if (closed.compareAndSet(false, true)) { ws.shutdown(s, 2); ws.closesocket(s) } }
    }

    override fun listen(): RadioDoor {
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
        // Otherwise only devices that this computer knows could come in.
        bt.BluetoothEnableIncomingConnections(null, true)
        return object : RadioDoor {
            private val closed = AtomicBoolean()
            override fun accept(): RadioConnection {
                val from = zeros(30)
                val n = ws.accept(s, from, IntByReference(30).pointer)
                if (Pointer.nativeValue(n) == NO_SOCKET) throw IOException("Not listening any more.")
                return RadioConnection(streams(n), text(from.getLong(2)))
            }
            override fun close() {
                if (!closed.compareAndSet(false, true)) return
                ws.WSASetServiceW(q, 2, 0)
                ws.closesocket(s)
                listOf(id, name, where, a).forEach { it.size() } // Windows reads these until now.
            }
        }
    }
}
