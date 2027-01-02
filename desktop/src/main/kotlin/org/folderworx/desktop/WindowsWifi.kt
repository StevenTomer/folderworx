package org.folderworx.desktop

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import org.folderworx.link.PrivateWifi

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
    fun WlanGetProfileList(h: Pointer, id: Pointer, reserved: Pointer?, list: PointerByReference): Int
    fun WlanFreeMemory(p: Pointer)
}

/**
 * Joins the private network that a phone opens, as any computer joins a Wi-Fi network, through Windows' own service.
 * The layouts are those of 64-bit Windows.
 */
class WindowsWifi(
    /** May it leave the network called this, for the device called that? */
    private val ask: (network: String, device: String) -> Boolean,
) : PcWifi {
    private val api by lazy { Native.load("wlanapi", Wlan::class.java) }
    private val handle: Pointer by lazy { PointerByReference().also { check(api.WlanOpenHandle(2, null, IntByReference(), it) == 0) }.value }
    private var before: String? = null
    private var left = false
    private var joined = false
    @Volatile override var isUp = false; private set

    /** The adapter and what it is doing. */
    private fun adapter(): Pair<Memory, Int>? {
        val r = PointerByReference()
        if (api.WlanEnumInterfaces(handle, null, r) != 0) return null
        val l = r.value
        return try { if (l.getInt(0) == 0) null else Memory(16).apply { write(0, l.getByteArray(8, 16), 0, 16) } to l.getInt(8 + 528) } finally { api.WlanFreeMemory(l) }
    }
    private fun state() = adapter()?.second

    private fun <T> query(id: Pointer, what: Int, read: (Pointer) -> T): T? {
        val r = PointerByReference()
        if (api.WlanQueryInterface(handle, id, what, null, IntByReference(), r, null) != 0) return null
        return try { read(r.value) } finally { api.WlanFreeMemory(r.value) }
    }
    private fun isOn(id: Pointer) = query(id, 4) { p -> (0 until p.getInt(0).coerceIn(0, 64)).any { p.getInt(4 + 12L * it + 4) == 1 && p.getInt(4 + 12L * it + 8) == 1 } } ?: true
    /** Newer versions of Windows only tell this to programs that may know the location. */
    private fun current(id: Pointer): String? = query(id, 7) { it.getWideString(8).ifEmpty { null } }

    override val isAllowed get() = runCatching { adapter()?.let { (id, state) -> state != NOT_READY && isOn(id) } ?: false }.getOrDefault(false)

    override fun mayStart(device: String): Boolean = runCatching {
        val (id, state) = adapter()!!
        if (state != CONNECTED) true else ask(current(id) ?: "its Wi-Fi network", device)
    }.getOrDefault(false)

    override val canOpen get() = false
    /** Phones can do that, and their network is the one that both use. */
    override fun open(): PrivateWifi.Group? = null

    private fun until(seconds: Int, good: (Int?) -> Boolean): Boolean {
        val end = System.nanoTime() + seconds * 1_000_000_000L
        while (System.nanoTime() < end) { if (good(state())) return true; Thread.sleep(200) }
        return false
    }

    private fun connect(id: Pointer, profile: String): Int {
        val name = Memory((profile.length + 1) * 2L).apply { setWideString(0, profile) }
        return api.WlanConnect(handle, id, zeros(40).apply { setPointer(8, name); setInt(32, 1) }, null).also { name.size() }
    }

    @Synchronized
    override fun join(name: String, password: String): Boolean = try {
        enter(name, password)
        isUp = true
        true
    } catch (_: Exception) {
        leave()
        false
    }

    private fun xml(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    private fun enter(name: String, password: String) {
        val (id, state) = adapter()!!
        if (!joined) { left = state == CONNECTED; before = if (left) current(id) else null }
        val profile = """<?xml version="1.0"?><WLANProfile xmlns="http://www.microsoft.com/networking/WLAN/profile/v1"><name>$PROFILE</name><SSIDConfig><SSID><name>${xml(name)}</name></SSID><nonBroadcast>true</nonBroadcast></SSIDConfig><connectionType>ESS</connectionType><connectionMode>manual</connectionMode><MSM><security><authEncryption><authentication>WPA2PSK</authentication><encryption>AES</encryption><useOneX>false</useOneX></authEncryption><sharedKey><keyType>passPhrase</keyType><protected>false</protected><keyMaterial>${xml(password)}</keyMaterial></sharedKey></security></MSM></WLANProfile>"""
        check(api.WlanSetProfile(handle, id, 2, WString(profile), null, true, null, IntByReference()) == 0)
        joined = true
        if (left) { api.WlanDisconnect(handle, id, null); until(10) { it == DISCONNECTED } }
        repeat(3) {
            if (connect(id, PROFILE) == 0 && until(30) { it == CONNECTED }) return
            Thread.sleep(1500)
        }
        error("Not joined")
    }

    @Synchronized
    override fun leave() {
        isUp = false
        if (!joined) return
        joined = false
        runCatching {
            val (id, _) = adapter() ?: return
            api.WlanDeleteProfile(handle, id, WString(PROFILE), null)
            until(5) { it != CONNECTED }
            // After a program has ended a connection, Windows does not make a new one by itself.
            if (left) back(id)
        }
    }

    private fun back(id: Pointer) {
        before?.let { if (connect(id, it) == 0 && until(15) { s -> s == CONNECTED }) return }
        // The name was not told. One of those that Windows would join by itself is the right one.
        for (p in saved(id).filter { it != before }.take(8)) if (connect(id, p) == 0 && until(6) { it == CONNECTED }) return
    }

    /** In the order in which Windows prefers them. */
    private fun saved(id: Pointer): List<String> {
        val r = PointerByReference()
        if (api.WlanGetProfileList(handle, id, null, r) != 0) return emptyList()
        return try { List(r.value.getInt(0).coerceIn(0, 200)) { r.value.getWideString(8 + 516L * it) }.filter { it != PROFILE } } finally { api.WlanFreeMemory(r.value) }
    }

    override fun cleanUp() {
        runCatching {
            val (id, _) = adapter() ?: return
            // If it was there, the app was ended while on such a network.
            if (api.WlanDeleteProfile(handle, id, WString(PROFILE), null) == 0 && run { Thread.sleep(1000); !until(3) { it == CONNECTED } }) back(id)
        }
    }

    private companion object { const val PROFILE = "FolderWorX link"; const val NOT_READY = 0; const val CONNECTED = 1; const val DISCONNECTED = 4 }
}
