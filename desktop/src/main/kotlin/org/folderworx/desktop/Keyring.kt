package org.folderworx.desktop

import org.folderworx.desktop.dbus.Secret
import org.folderworx.desktop.dbus.SecretCollection
import org.folderworx.desktop.dbus.SecretItem
import org.folderworx.desktop.dbus.SecretPrompt
import org.folderworx.desktop.dbus.SecretService
import org.folderworx.net.Vault
import org.folderworx.net.VaultLocked
import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.types.Variant
import java.io.File
import java.security.SecureRandom
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** One key in the desktop's password store (GNOME Keyring, KWallet, KeePassXC), which everything else is sealed with. */
class Keyring(private val connect: () -> DBusConnection = { sessionBus() }) {
    @Volatile private var key: ByteArray? = null
    private var refused = 0L

    /** The name it answers to, or null if there is none. It may only start when somebody asks for it. KDE's has a name of its own, unless it runs already. */
    private val name: String? by lazy {
        runCatching { connect().use { c ->
            val there = c.running() + c.startable()
            listOf("org.freedesktop.secrets", "org.kde.secretservicecompat").firstOrNull { it in there }
        } }.getOrNull()
    }
    private val service get() = name!!

    /** Whether there is one at all. */
    val exists get() = name != null

    /**
     * The key. Null if there is no password store, or, unless [make] is set, no key in it.
     * A locked one asks for its password, which can take a while, or never happen.
     */
    @Synchronized
    fun key(make: Boolean): ByteArray? {
        key?.let { return it }
        if (!exists) return null
        // Whoever has just said no is not asked again at once.
        if (refused != 0L && System.nanoTime() - refused < 15_000_000_000) throw VaultLocked(LOCKED)
        try {
            return connect().use { c -> find(c, make) }?.also { key = it }
        } catch (e: VaultLocked) {
            refused = System.nanoTime()
            throw e
        } catch (e: Exception) {
            throw VaultLocked("The password store of this computer does not answer.", e)
        }
    }

    private fun find(c: DBusConnection, make: Boolean): ByteArray? {
        val store = c.getRemoteObject(service, ROOT, SecretService::class.java)
        // Nothing is encrypted on the way, as on this computer only the same person could listen, who can also just ask.
        val session = store.OpenSession("plain", Variant("")).two
        val found = store.SearchItems(ABOUT)
        val item = found.one.firstOrNull() ?: found.two.firstOrNull()?.also { unlock(c, store, it) }
        if (item != null) return c.getRemoteObject(service, item.path, SecretItem::class.java).GetSecret(session).value.toByteArray().takeIf { it.size == 32 } ?: throw VaultLocked("The key of FolderWorX in the password store is damaged.")
        if (!make) return null
        var at = store.ReadAlias("default").path
        if (at == NOWHERE) {
            // Under these names, the desktop opens it by itself when somebody logs in.
            val made = store.CreateCollection(mapOf("org.freedesktop.Secret.Collection.Label" to Variant(if ("org.kde.secretservicecompat" in c.running()) "kdewallet" else "Login")), "default")
            at = if (made.one.path != NOWHERE) made.one.path else (prompt(c, made.two.path) as? DBusPath)?.path ?: throw VaultLocked("The password store was not set up.")
        }
        unlock(c, store, DBusPath(at))
        val fresh = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val made = c.getRemoteObject(service, at, SecretCollection::class.java).CreateItem(
            mapOf("org.freedesktop.Secret.Item.Label" to Variant("FolderWorX"), "org.freedesktop.Secret.Item.Attributes" to Variant(ABOUT, "a{ss}")),
            Secret(session, emptyList(), fresh.toList(), "application/octet-stream"), true,
        )
        if (made.two.path != NOWHERE) prompt(c, made.two.path)
        // Only what can be read back is good for sealing anything with.
        val there = store.SearchItems(ABOUT).one.firstOrNull() ?: throw VaultLocked("The password store did not take the key.")
        if (!c.getRemoteObject(service, there.path, SecretItem::class.java).GetSecret(session).value.toByteArray().contentEquals(fresh)) throw VaultLocked("The password store did not take the key.")
        return fresh
    }

    private fun unlock(c: DBusConnection, store: SecretService, what: DBusPath) {
        val p = store.Unlock(listOf(what)).two.path
        if (p != NOWHERE) prompt(c, p)
    }

    /** Lets the password store ask, and waits for the answer. */
    private fun prompt(c: DBusConnection, path: String): Any? {
        val done = CompletableFuture<Any?>()
        c.addSigHandler(SecretPrompt.Completed::class.java) { s ->
            if (s.path == path) if (s.dismissed) done.completeExceptionally(VaultLocked(LOCKED)) else done.complete(plain(s.result))
        }.use {
            val p = c.getRemoteObject(service, path, SecretPrompt::class.java)
            p.Prompt("")
            return try { done.get(3, TimeUnit.MINUTES) } catch (e: java.util.concurrent.ExecutionException) { throw e.cause!! } catch (_: java.util.concurrent.TimeoutException) {
                runCatching { p.Dismiss() }
                throw VaultLocked(LOCKED)
            }
        }
    }

    private companion object {
        const val ROOT = "/org/freedesktop/secrets"
        const val NOWHERE = "/"
        const val LOCKED = "The password store of this computer is locked."
        val ABOUT = mapOf("application" to "org.folderworx", "purpose" to "key")
    }
}

/**
 * Seals with the key in the password store, or, where there is none, with one in a private file.
 * The first byte says which, so that both can be opened after one has appeared or gone.
 */
class DesktopVault(private val keyring: Keyring, file: File) : Vault {
    private val plain = FileVault(file)
    override val isPlain get() = !keyring.exists

    override fun seal(secret: ByteArray, tie: ByteArray): ByteArray {
        val k = keyring.key(make = true)
        return if (k != null) byteArrayOf(KEYRING) + Sealing.seal(k, secret, tie) else byteArrayOf(FILE) + plain.seal(secret, tie)
    }

    override fun open(sealed: ByteArray, tie: ByteArray): ByteArray {
        val rest = sealed.copyOfRange(1, sealed.size)
        return when (sealed[0]) {
            KEYRING -> Sealing.open(keyring.key(make = false) ?: throw java.security.GeneralSecurityException("The key is gone."), rest, tie)
            FILE -> plain.open(rest, tie)
            else -> throw java.security.GeneralSecurityException("Sealed in an unknown way.")
        }
    }

    private companion object { const val FILE: Byte = 1; const val KEYRING: Byte = 2 }
}
