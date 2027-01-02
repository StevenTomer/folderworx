package org.folderworx.desktop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TerminalTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun eachIsToldInItsOwnWay() {
        val p = "/home/me/a b; rm \$x"
        assertEquals(listOf("terminator", "--working-directory=$p"), XdgApps.inFolder(listOf("terminator"), p))
        assertEquals(listOf("/usr/bin/konsole", "--workdir", p), XdgApps.inFolder(listOf("/usr/bin/konsole"), p))
        assertEquals(listOf("ptyxis", "--new-window", "--working-directory=$p"), XdgApps.inFolder(listOf("ptyxis", "--new-window"), p))
        assertEquals(listOf("wezterm", "start", "--cwd", p), XdgApps.inFolder(listOf("wezterm", "start", "--cwd", "."), p))
        assertEquals(listOf("xterm"), XdgApps.inFolder(listOf("xterm", "%U"), p))
    }

    @Test fun recognized() {
        fun app(more: String) = DesktopApp.read("x", tmp.newFile().apply { writeText("[Desktop Entry]\nType=Application\nName=X\nExec=x\n$more\n") })!!
        assertTrue(app("Categories=GNOME;TerminalEmulator;System;").isTerminal)
        assertFalse(app("Categories=System;").isTerminal)
        assertFalse(app("Terminal=true").isTerminal)
    }

    @Test fun startsInTheFolder() {
        val dir = tmp.newFolder("with a space")
        val out = File(tmp.root, "out")
        assertTrue(XdgApps.run(XdgApps.inFolder(listOf("sh", "-c", "pwd > '$out.part'; mv '$out.part' '$out'"), dir.path), dir))
        val end = System.nanoTime() + 5_000_000_000
        while (!out.exists() && System.nanoTime() < end) Thread.sleep(10)
        assertEquals(dir.path, out.readText().trim())
    }

    @Test fun nothingOfOurOwnLeaksOut() {
        val env = hashMapOf("_JPACKAGE_LAUNCHER" to "1", "LD_LIBRARY_PATH" to "/opt/folderworx/lib/app:/mine", "HOME" to "/h")
        XdgApps.clean(env, "/opt/folderworx/lib/runtime")
        assertEquals(mapOf("LD_LIBRARY_PATH" to "/mine", "HOME" to "/h"), env)
        env["LD_LIBRARY_PATH"] = "/opt/folderworx/lib/app"
        XdgApps.clean(env, "/opt/folderworx/lib/runtime")
        assertEquals(mapOf("HOME" to "/h"), env)
    }
}
