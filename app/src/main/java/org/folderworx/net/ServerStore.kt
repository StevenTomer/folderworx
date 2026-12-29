package org.folderworx.net

import android.content.Context
import android.provider.DocumentsContract
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.folderworx.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The saved servers. Passwords and keys are encrypted with a key that lives in Android's
 * Keystore and can't leave the device. The app takes no part in backups.
 */
class ServerStore(private val context: Context) : ServerDirectory {
    private val listFile = File(context.filesDir, "servers.json")
    private val secretFile = File(context.filesDir, "secrets.json")
    private val _servers = MutableStateFlow(load())
    val servers: StateFlow<List<Server>> = _servers

    /** Passwords typed for this session only. */
    private val session = ConcurrentHashMap<String, Secrets>()

    override fun find(id: String) = _servers.value.find { it.id == id }

    override fun secrets(server: Server): Secrets? = session[server.id] ?: if (server.askPassword) null else stored(server.id)

    @Synchronized
    fun save(server: Server, secrets: Secrets?) {
        _servers.value = if (find(server.id) == null) _servers.value + server else _servers.value.map { if (it.id == server.id) server else it }
        write()
        if (secrets != null) {
            if (server.askPassword) {
                session[server.id] = secrets
                // A key still has to be kept; only its passphrase is asked for.
                store(server.id, if (server.useKey) Secrets(privateKey = secrets.privateKey) else null)
            } else {
                session.remove(server.id)
                store(server.id, secrets)
            }
        }
    }

    fun forThisSession(server: Server, password: String) { session[server.id] = Secrets(password, stored(server.id)?.privateKey.orEmpty()) }

    @Synchronized
    fun remove(id: String) {
        _servers.value = _servers.value.filter { it.id != id }
        session.remove(id)
        write()
        store(id, null)
    }

    fun trust(server: Server, fingerprint: String) = find(server.id)?.let { save(it.copy(hostKey = fingerprint), null) }

    private fun load(): List<Server> = runCatching {
        val a = JSONArray(listFile.readText())
        List(a.length()) { i ->
            a.getJSONObject(i).run {
                Server(
                    getString("id"), getString("scheme"), getString("label"), getString("host"), getInt("port"), getString("user"),
                    getString("domain"), getString("start"), getBoolean("useKey"), getBoolean("askPassword"), optString("hostKey").ifEmpty { null }, optBoolean("encrypted", true),
                )
            }
        }
    }.getOrDefault(emptyList())

    private fun write() {
        val a = JSONArray(_servers.value.map { s ->
            JSONObject().put("id", s.id).put("scheme", s.scheme).put("label", s.label).put("host", s.host).put("port", s.port)
                .put("user", s.user).put("domain", s.domain).put("start", s.start).put("useKey", s.useKey)
                .put("askPassword", s.askPassword).put("hostKey", s.hostKey.orEmpty()).put("encrypted", s.encrypted)
        })
        replace(listFile, a.toString())
        context.contentResolver.notifyChange(DocumentsContract.buildRootsUri("${BuildConfig.APPLICATION_ID}.documents"), null)
    }

    private fun replace(file: File, text: String) {
        val fresh = File(file.path + ".new")
        fresh.writeText(text)
        fresh.renameTo(file)
    }

    private fun box() = runCatching { JSONObject(secretFile.readText()) }.getOrDefault(JSONObject())

    fun stored(id: String): Secrets? {
        val sealed = box().optString(id).ifEmpty { return null }
        return runCatching {
            val raw = Base64.decode(sealed, Base64.NO_WRAP)
            val c = Cipher.getInstance(AES)
            c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, raw, 0, IV))
            c.updateAAD(id.toByteArray())
            JSONObject(String(c.doFinal(raw, IV, raw.size - IV))).run { Secrets(getString("password"), getString("key")) }
        }.getOrNull()
    }

    private fun store(id: String, s: Secrets?) {
        val box = box()
        if (s == null) box.remove(id) else {
            val c = Cipher.getInstance(AES)
            c.init(Cipher.ENCRYPT_MODE, key())
            // Tied to its server, so sealed secrets can't be swapped around.
            c.updateAAD(id.toByteArray())
            val sealed = c.iv + c.doFinal(JSONObject().put("password", s.password).put("key", s.privateKey).toString().toByteArray())
            box.put(id, Base64.encodeToString(sealed, Base64.NO_WRAP))
        }
        replace(secretFile, box.toString())
    }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build(),
            )
        }.generateKey()
    }

    private companion object {
        const val AES = "AES/GCM/NoPadding"
        const val ALIAS = "server-secrets"
        const val IV = 12
    }
}
