package org.folderworx.desktop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TerminalTest {
    @org.junit.Before fun onlyOnLinux() = org.junit.Assume.assumeFalse(org.folderworx.vfs.Location.isWindows)
    @get:Rule val tmp = TemporaryFolder()

    @Test fun eachIsToldInItsOwnWay() {
        val p = "/home/me/a b; rm \$x"
        assertEquals(listOf("terminator", "--working-directory=$p"), XdgApps.inFolder(listOf("terminator"), p))
        assertEquals(listOf("/usr/bin/konsole", "--workdir", p), XdgApps.inFolder(listOf("/usr/bin/konsole"), p))
        assertEquals(listOf("ptyxis", "--new-window", "--working-directory=$p"), XdgApps.inFolder(listOf("ptyxis", "--new-window"), p))
        assertEquals(listOf("wezterm", "start", "--cwd", p), XdgApps.inFolder(listOf("wezterm", "start", "--cwd", "."), p))
        assertEquals(listOf("xterm"), XdgApps.inFolder(listOf("xterm", "%U"), p))
    }

    /** With a pretend ssh that runs what it is given the way a server would. */
    @Test fun sshGoesToTheFolder() {
        val s = org.folderworx.net.Server("1", "sftp", "", "-oProxyCommand=touch x", 2222, user = "me")
        val dir = tmp.newFolder("it's \"a\" \$(touch y) folder")
        val bin = tmp.newFolder("bin")
        File(bin, "ssh").apply { writeText("#!/bin/sh\nprintf '%s\\n' \"\$@\" > args\nfor a; do :; done\nSHELL=/bin/pwd; export SHELL\nexec sh -c \"\${a% -l}\" > out\n"); setExecutable(true) }
        val script = tmp.newFile("s.sh").apply { writeText(XdgApps.ssh(s, dir.path)) }
        ProcessBuilder("sh", script.path).directory(tmp.root).apply { environment().let { it["PATH"] = "${bin.path}:${it["PATH"]}" } }.start().waitFor()
        assertEquals(dir.path, File(tmp.root, "out").readText().trim())
        assertEquals(listOf("-t", "-p", "2222", "-l", "me", "--", "-oProxyCommand=touch x"), File(tmp.root, "args").readLines().take(7))
        assertFalse(File(tmp.root, "y").exists() || File(tmp.root, "x").exists())
        assertFalse("it is gone", script.exists())
        assertFalse("cd" in XdgApps.ssh(s, null))
        val command = listOf("sh", "/it's a \$file")
        // In one piece, it has to come apart the same way.
        val whole = XdgApps.running(listOf("tilix"), command)
        assertEquals("-e", whole[1])
        val parts = ProcessBuilder("sh", "-c", "for a in ${whole[2]}; do printf '%s\\0' \"\$a\"; done").start().inputStream.readBytes().decodeToString().split('\u0000').dropLast(1)
        assertEquals(command, parts)
        assertEquals(listOf("terminator", "-x") + command, XdgApps.running(listOf("terminator"), command))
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
