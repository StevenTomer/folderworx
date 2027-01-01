package org.folderworx

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.folderworx.link.AndroidLan
import org.folderworx.link.LanDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Android's own mDNS: what is announced is found again, with everything it says. */
@RunWith(AndroidJUnit4::class)
class AndroidLanTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Before fun allow() {
        if (Build.VERSION.SDK_INT >= 37) InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(context.packageName, android.Manifest.permission.ACCESS_LOCAL_NETWORK)
    }

    @Volatile private var seen = emptyList<LanDevice>()

    private fun wait(what: String, done: () -> Boolean) {
        val end = System.nanoTime() + 15_000_000_000
        while (!done()) { if (System.nanoTime() > end) error("Waited for $what"); Thread.sleep(50) }
    }

    @Test fun announcedIsFound() {
        val lan = AndroidLan(context)
        assertTrue(lan.isAllowed)
        val one = "0123456789abcdef0123456789abcdef"; val two = "fedcba9876543210fedcba9876543210"
        fun get(mark: String) = seen.find { it.mark == mark }
        val a = lan.announce("Zoë’s tablet", 41001, one)
        val b = lan.announce("Second", 41002, two)
        try {
            lan.look { seen = it }.use {
                wait("both") { get(one) != null && get(two) != null }
                assertEquals("Zoë’s tablet", get(one)!!.name); assertEquals(41001, get(one)!!.port)
                assertEquals(41002, get(two)!!.port)
                assertTrue(get(one)!!.host, Regex("""\d+\.\d+\.\d+\.\d+""").matches(get(one)!!.host))
                b.close()
                wait("the second to go") { get(two) == null }
                assertTrue(get(one) != null)
            }
            // Looking again finds it again.
            seen = emptyList()
            lan.look { seen = it }.use { wait("it again") { get(one) != null } }
        } finally { a.close(); b.close() }
    }
}
