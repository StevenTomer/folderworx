package org.folderworx.net

import org.folderworx.vfs.moveOver
import java.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** Keeps secrets in a form that is of no use outside this device. */
interface Vault {
    /** [tie] has to be the same again for [open], so that sealed secrets can't be swapped around. */
    fun seal(secret: ByteArray, tie: ByteArray): ByteArray
    fun open(sealed: ByteArray, tie: ByteArray): ByteArray
    /** True if there is nothing better here than a file that only this person can read. May take a moment. */
    val isPlain: Boolean get() = false
}

/** The secrets are there, but can't be reached at the moment. */
class VaultLocked(message: String, cause: Throwable? = null) : java.io.IOException(message, cause)

/** The saved servers. Passwords and keys are only stored sealed. */
class ServerStore(folder: File, val vault: Vault, private val changed: () -> Unit = {}) : ServerDirectory {
    private val listFile = File(folder, "servers.json")
    private val secretFile = File(folder, "secrets.json")
    private val _servers = MutableStateFlow(load())
    val servers: StateFlow<List<Server>> = _servers

    /** Passwords typed for this session only. */
    private val session = ConcurrentHashMap<String, Secrets>()

    override fun find(id: String) = _servers.value.find { it.id == id }

    override fun secrets(server: Server): Secrets? = session[server.id] ?: if (server.askPassword) null else read(server.id)

    /** If the secrets can't be stored, they are still known until the app ends, and the reason is thrown. */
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
                try { store(server.id, secrets) } catch (e: java.io.IOException) { session[server.id] = secrets; throw e }
                session.remove(server.id)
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
        changed()
    }

    private fun replace(file: File, text: String) {
        val fresh = File(file.path + ".new")
        fresh.writeText(text)
        fresh.moveOver(file)
    }

    private fun box() = runCatching { JSONObject(secretFile.readText()) }.getOrDefault(JSONObject())

    fun stored(id: String): Secrets? = try { read(id) } catch (_: VaultLocked) { null }

    private fun read(id: String): Secrets? {
        val sealed = box().optString(id).ifEmpty { return null }
        return try {
            JSONObject(String(vault.open(Base64.getDecoder().decode(sealed), id.toByteArray()))).run { Secrets(getString("password"), getString("key")) }
        } catch (e: VaultLocked) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private fun store(id: String, s: Secrets?) {
        val box = box()
        if (s == null) box.remove(id) else {
            val sealed = vault.seal(JSONObject().put("password", s.password).put("key", s.privateKey).toString().toByteArray(), id.toByteArray())
            box.put(id, Base64.getEncoder().encodeToString(sealed))
        }
        replace(secretFile, box.toString())
    }
}
