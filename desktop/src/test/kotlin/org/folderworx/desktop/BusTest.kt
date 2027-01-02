package org.folderworx.desktop

import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** On a message bus of its own, away from the one of whoever runs this. */
class BusTest {
    @org.junit.Before fun onlyOnLinux() = org.junit.Assume.assumeFalse(org.folderworx.vfs.Location.isWindows)
    @Test fun otherProgramsAreSeen() {
        assumeTrue(File("/usr/bin/dbus-daemon").exists())
        val bus = ProcessBuilder("/usr/bin/dbus-daemon", "--session", "--nofork", "--print-address").start()
        try {
            val address = bus.inputStream.bufferedReader().readLine()
            fun join() = DBusConnectionBuilder.forAddress(address).withShared(false).build()
            join().use { us ->
                assertFalse(LinuxRadio.hasAgent(us))
                assertFalse(Keyring(::join).exists)
                join().use { other ->
                    other.requestBusName("org.blueman.Applet")
                    other.requestBusName("org.freedesktop.secrets")
                    assertTrue("the desktop's own Bluetooth helper", LinuxRadio.hasAgent(us))
                    assertTrue("a password store that is running", Keyring(::join).exists)
                }
                assertFalse(LinuxRadio.hasAgent(us))
            }
        } finally {
            bus.destroy()
        }
    }
}
