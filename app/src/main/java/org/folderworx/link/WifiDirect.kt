package org.folderworx.link

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Looper
import java.security.SecureRandom
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * A private Wi-Fi network between two devices, without a router. The name and password are made up
 * for each connection and travel over the encrypted Bluetooth link, so nobody has to type or confirm anything.
 */
@SuppressLint("MissingPermission") // Checked by the caller.
class WifiDirect(private val context: Context) : PrivateWifi {
    override val isAllowed get() = LinkPermissions.wifiDirect(context)

    private val manager by lazy { context.getSystemService(WifiP2pManager::class.java) }
    private var channel: WifiP2pManager.Channel? = null
    @Volatile override var isUp = false; private set

    private fun channel() = channel ?: manager?.initialize(context, Looper.getMainLooper()) { channel = null }?.also { channel = it }

    private fun act(what: (WifiP2pManager, WifiP2pManager.Channel, WifiP2pManager.ActionListener) -> Unit): Boolean {
        val done = CompletableFuture<Boolean>()
        val m = manager ?: return false
        val c = channel() ?: return false
        return runCatching {
            what(m, c, object : WifiP2pManager.ActionListener {
                override fun onSuccess() { done.complete(true) }
                override fun onFailure(reason: Int) { done.complete(false) }
            })
            done.get(15, TimeUnit.SECONDS)
        }.getOrDefault(false)
    }

    private fun info(): WifiP2pInfo? = runCatching {
        val f = CompletableFuture<WifiP2pInfo?>()
        manager!!.requestConnectionInfo(channel()!!) { f.complete(it) }
        f.get(3, TimeUnit.SECONDS)
    }.getOrNull()

    private fun formed(seconds: Int): String? {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds.toLong())
        while (System.nanoTime() < end) {
            info()?.let { if (it.groupFormed) it.groupOwnerAddress?.hostAddress?.let { a -> return a } }
            Thread.sleep(400)
        }
        return null
    }

    private fun random(n: Int): String { val r = SecureRandom(); return String(CharArray(n) { LETTERS[r.nextInt(LETTERS.length)] }) }

    @Synchronized
    override fun open(): PrivateWifi.Group? {
        val name = "DIRECT-${random(2)}-FolderWorX"
        val password = random(20)
        // 5 GHz is several times faster, but not every device or country has it.
        for (band in listOf(WifiP2pConfig.GROUP_OWNER_BAND_5GHZ, WifiP2pConfig.GROUP_OWNER_BAND_AUTO)) {
            val config = WifiP2pConfig.Builder().setNetworkName(name).setPassphrase(password).setGroupOperatingBand(band).enablePersistentMode(false).build()
            if (act { m, c, l -> m.createGroup(c, config, l) }) formed(8)?.let { isUp = true; return PrivateWifi.Group(name, password, it) }
            act { m, c, l -> m.removeGroup(c, l) }
        }
        return null
    }

    @Synchronized
    override fun join(name: String, password: String): Boolean {
        val config = runCatching { WifiP2pConfig.Builder().setNetworkName(name).setPassphrase(password).enablePersistentMode(false).build() }.getOrNull() ?: return false
        repeat(2) {
            if (act { m, c, l -> m.connect(c, config, l) } && formed(20) != null) { isUp = true; return true }
            act { m, c, l -> m.cancelConnect(c, l) }
        }
        return false
    }

    @Synchronized
    override fun leave() {
        if (!isUp) return
        isUp = false
        act { m, c, l -> m.removeGroup(c, l) }
    }

    private companion object { const val LETTERS = "abcdefghjkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789" }
}
