package org.folderworx.link

import java.io.Closeable
import java.net.Socket

/** Somebody who knocked, or answered, over Bluetooth. */
class RadioConnection(val socket: Socket, val address: String)

interface RadioDoor : Closeable { fun accept(): RadioConnection }

/** This device's Bluetooth. */
interface Radio {
    val exists: Boolean
    val isOn: Boolean
    /** Whether the person lets FolderWorX use it. */
    val isAllowed: Boolean
    val name: String?
    fun nameOf(address: String): String?
    /** Not the system's own pairing: the keys are checked by FolderWorX, with one question instead of two. */
    fun listen(): RadioDoor
    fun connect(address: String): Socket
}

/** A private Wi-Fi network between two devices, without a router. */
interface PrivateWifi {
    class Group(val name: String, val password: String, val address: String)

    val isAllowed: Boolean
    val isUp: Boolean
    /** Asked before the first step. On a PC, joining can mean leaving the network that it is on. */
    fun mayStart(device: String): Boolean = true
    /** Phones can. A PC only joins. */
    val canOpen: Boolean get() = true
    /** Null if this device can't open one. The other side is asked then. */
    fun open(): Group?
    fun join(name: String, password: String): Boolean
    fun leave()
}

/** What else the connections need from the system they run on. */
interface LinkHome {
    /** What other devices see. */
    val name: String
    /** "Android", for messages. */
    val system: String
    /** The key is made on first use and stays on this device. */
    fun identity(): Identity
    /** Whether to keep running in the background for other devices. */
    fun stayOn(on: Boolean)
    /** Whether another device is connected right now. */
    fun connected(on: Boolean) {}
    /** For the next minute. */
    fun stayAwake()
}
