package org.folderworx.desktop

import org.folderworx.net.Server
import org.folderworx.net.Typed
import org.folderworx.vfs.Location
import org.folderworx.vfs.shownPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What is different on Windows but can be checked anywhere. */
class WindowsNamesTest {
    @Test fun names() {
        for (good in listOf("a.txt", ".hidden", "console", "com10", "Grüße ☃", "a b")) { assertTrue(good, WindowsNames.isPossible(good)); assertEquals(good, WindowsNames.fitting(good)) }
        for (bad in listOf("a:b.txt", "what?", "a\\..\\b", "con", "NUL.txt", "com1", "lpt¹.log", "end.", "end ", "a\u0001", "nul .x", "a|b<c>\"*")) {
            assertFalse(bad, WindowsNames.isPossible(bad))
            assertTrue(bad, WindowsNames.isPossible(WindowsNames.fitting(bad)))
        }
        assertEquals("12：30.jpg", WindowsNames.fitting("12:30.jpg"))
        assertEquals("con_.txt", WindowsNames.fitting("con.txt"))
    }

    @Test fun notes() {
        val n = WindowsTrash.Note("C:\\Users\\me\\Grüße.txt", 1_767_225_600_000, 42)
        val b = n.bytes()
        val r = WindowsTrash.Note.read(b)!!
        assertEquals(listOf(n.path, n.at, n.size), listOf(r.path, r.at, r.size))
        assertEquals(2, b[0].toInt())
        assertNull(WindowsTrash.Note.read(ByteArray(40)))
    }

    @Test fun commandLines() {
        assertEquals("\"a b\"", WindowsApps.quote("a b"))
        assertEquals("\"C:\\\\\"", WindowsApps.quote("C:\\"))
        assertEquals("\"a\\\\\\\"b\"", WindowsApps.quote("a\\\"b"))
        val s = Server("1", "sftp", "", "nas", 2222, user = "me")
        assertEquals("\"ssh\" \"-t\" \"-p\" \"2222\" \"-l\" \"me\" \"--\" \"nas\" \"cd '/srv/it'\\''s & b'; exec \$SHELL -l\"", WindowsApps.command("ssh", s, "/srv/it's & b"))
        // Nothing that could end the quotes gets through.
        assertFalse("calc" in WindowsApps.command("ssh", s, "/a\" & calc & \"")!!)
        assertNull(WindowsApps.command("ssh", s.copy(host = "x\" & calc"), null))
        assertNull(WindowsApps.command("ssh", s.copy(user = "%PATH%"), null))
    }

    @Test fun typedPaths() {
        val home = Location.local("/C:/Users/me")
        fun at(s: String, here: Location? = home) = (Typed.parse(s, here, home, emptyList(), windows = true) as Typed.Folder).location.path
        assertEquals("/D:", at("D:"))
        assertEquals("/D:", at("D:\\"))
        assertEquals("/C:/Windows/Temp", at("C:\\Windows\\Temp\\"))
        assertEquals("/C:/Windows", at("c:/Windows").replaceFirst("c", "C"))
        assertEquals("/C:/Users/me/a/b", at("a\\b"))
        assertEquals("/C:/Users/me/Music", at("~\\Music"))
        assertEquals("C:\\Users\\me", shownPath("/C:/Users/me", true))
        assertEquals("C:\\", shownPath("/C:", true))
        assertEquals("/home/me", shownPath("/home/me", false))
    }
}
