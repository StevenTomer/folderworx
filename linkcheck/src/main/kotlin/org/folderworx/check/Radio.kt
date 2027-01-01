package org.folderworx.check

import java.io.Closeable
import java.net.Socket
import java.util.UUID

/** The same number the Android app listens under. */
val SERVICE: UUID = UUID.fromString("5b0f6c1e-3b7a-4a86-9a1c-f0d1de12f0c5")

class Found(val name: String, val address: String)

/** Something that can't work on this computer, in words for the person in front of it. */
class NotPossible(message: String, cause: Throwable? = null) : java.io.IOException(message, cause)

interface Radio : Closeable {
    fun check()
    fun find(seconds: Int): List<Found>
    /** The ways to connect, by name. Where there are several, each is worth trying. */
    val routes: Map<String, (String) -> Socket>
    /** Takes connections and makes this computer visible until closed. */
    fun listen(arrived: (Socket) -> Unit): Closeable
}

interface PrivateWifi : Closeable {
    fun check()
    /** Joins as any laptop joins a hotspot. */
    fun join(name: String, password: String)
    /** Goes back to the network that was in use before. */
    fun leave()
}
