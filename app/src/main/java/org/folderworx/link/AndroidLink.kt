package org.folderworx.link

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.IOException
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec

@SuppressLint("MissingPermission") // Links checks isAllowed first.
class AndroidRadio(private val context: Context) : Radio {
    private val adapter get() = context.getSystemService(BluetoothManager::class.java)?.adapter
    override val exists get() = adapter != null
    override val isOn get() = adapter?.isEnabled == true
    override val isAllowed get() = LinkPermissions.bluetooth(context)
    override val name: String? get() = runCatching { adapter?.name }.getOrNull()
    override fun nameOf(address: String): String? = runCatching { adapter?.getRemoteDevice(address)?.name }.getOrNull()

    private fun streams(s: android.bluetooth.BluetoothSocket): Socket = StreamSocket(s.inputStream, s.outputStream) { s.close() }

    override fun listen(): RadioDoor {
        val door = adapter?.takeIf { it.isEnabled }?.listenUsingInsecureRfcommWithServiceRecord("FolderWorX", Links.SERVICE) ?: throw IOException("Bluetooth is off")
        return object : RadioDoor {
            override fun accept() = door.accept().let { RadioConnection(streams(it), it.remoteDevice.address) }
            override fun close() = door.close()
        }
    }

    override fun connect(address: String): Socket {
        val a = adapter ?: throw IOException("Bluetooth is off")
        if (LinkPermissions.search(context)) runCatching { a.cancelDiscovery() }
        val s = a.getRemoteDevice(address).createInsecureRfcommSocketToServiceRecord(Links.SERVICE)
        try { s.connect() } catch (e: IOException) { runCatching { s.close() }; throw e }
        return streams(s)
    }
}

class AndroidLinkHome(private val context: Context) : LinkHome {
    override val system get() = "Android"
    override val name: String get() = Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)?.ifBlank { null } ?: Build.MODEL
    override fun identity() = identity("device-link")
    override fun stayOn(on: Boolean) = if (on) LinkService.start(context) else LinkService.stop(context)
    private val lock by lazy { context.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "folderworx:link").apply { setReferenceCounted(false) } }
    /** Otherwise Wi-Fi sleeps between two looks at the network, and the other device waits, or finds nobody. */
    @Suppress("DEPRECATION") // The newer kind only works while the screen is on.
    private val wifi by lazy { context.applicationContext.getSystemService(WifiManager::class.java)?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "folderworx:link")?.apply { setReferenceCounted(false) } }
    @Synchronized
    override fun connected(on: Boolean) { runCatching { wifi?.let { if (on && !it.isHeld) it.acquire() else if (!on && it.isHeld) it.release() } } }
    override fun stayAwake() { runCatching { lock.acquire(60_000) } }

    companion object {
        /** The key is made on first use and can't leave the device. */
        fun identity(alias: String): Identity {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (!ks.containsAlias(alias)) KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").run {
                initialize(
                    KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN).setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                        .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256).setCertificateSubject(javax.security.auth.x500.X500Principal("CN=FolderWorX")).build(),
                )
                generateKeyPair()
            }
            return Identity(ks.getKey(alias, null) as PrivateKey, ks.getCertificate(alias) as X509Certificate)
        }
    }
}
