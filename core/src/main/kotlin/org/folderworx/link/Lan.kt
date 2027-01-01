package org.folderworx.link

import java.io.Closeable
import java.security.MessageDigest
import java.security.SecureRandom

/** A device that says it is there, on the same network. */
data class LanDevice(val name: String, val host: String, val port: Int, val mark: String)

/** Finds other devices on the same network (by mDNS, as `_folderworx._tcp`), and lets them find this one. */
interface Lan {
    val isAllowed: Boolean get() = true
    /** Whether listening all the time costs nothing worth mentioning. */
    val staysAwake: Boolean get() = false
    fun announce(name: String, port: Int, mark: String): Closeable
    /** [now] gets everything that is there, whenever that changes. */
    fun look(now: (List<LanDevice>) -> Unit): Closeable

    companion object { const val TYPE = "_folderworx._tcp" }
}

/**
 * What an announcement says about who it is from. Devices that know [id] recognize it. To all others
 * it is a random number, a new one each time.
 */
internal object Mark {
    private fun half(random: String, id: String) = MessageDigest.getInstance("SHA-256").digest("$random $id".toByteArray()).hex(8)
    private fun ByteArray.hex(n: Int) = take(n).joinToString("") { "%02x".format(it) }
    fun of(id: String): String = ByteArray(8).also(SecureRandom()::nextBytes).hex(8).let { it + half(it, id) }
    fun fits(mark: String, id: String) = mark.length == 32 && half(mark.take(16), id) == mark.drop(16)
}
