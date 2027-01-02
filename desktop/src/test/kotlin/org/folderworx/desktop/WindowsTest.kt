package org.folderworx.desktop

import org.folderworx.net.Vault
import org.folderworx.ops.Control
import org.folderworx.ops.Transfer
import org.folderworx.vfs.AccessException
import org.folderworx.vfs.Location
import org.folderworx.vfs.Vfs
import org.folderworx.vfs.file
import org.folderworx.vfs.listAll
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files

/** Only on Windows, with the real system. */
class WindowsTest {
    @get:Rule val tmp = TemporaryFolder()
    private val fs by lazy { WindowsFileSystem() }
    private val vfs by lazy { Vfs().register(Location.LOCAL, fs) }
    private val root by lazy { Location.local(tmp.root.path) }
    private val control = object : Control {}
    private fun run(vararg c: String) = ProcessBuilder(*c).directory(tmp.root).redirectErrorStream(true).start().let { p -> p.inputStream.readBytes().decodeToString().also { p.waitFor() } }

    @Before fun here() = assumeTrue(Location.isWindows)

    @Test fun drives() {
        val top = fs.listAll(Location.local("/"))
        assertTrue("$top", top.any { it.location.path == "/C:" && it.isDir && !it.isHidden })
        val c = fs.listAll(Location.local("C:\\"))
        assertTrue(c.any { it.name.equals("Windows", true) })
        assertTrue("hidden", c.filter { it.name.startsWith("\$Recycle") }.all { it.isHidden })
        val v = WindowsVolumes()
        val l = v.list()
        assertEquals("Home", l[0].name)
        assertTrue("${l.map { it.name }}", l.any { it.name.endsWith("(C:)") && it.total > 0 && it.free > 0 })
        assertEquals("Home", v.volumeOf(v.internal.child("x"))!!.name)
        assertEquals("/C:/Windows", v.real(Location.local("c:\\wINDOWS")).path)
        assertTrue(Pc.here.own.isNotEmpty())
    }

    @Test fun files() {
        val dir = root.child("Grüße ☃ 100%")
        fs.mkdir(dir)
        val f = dir.child("a.txt")
        fs.output(f).use { it.write("hello".toByteArray()) }
        assertEquals(5, fs.stat(f)!!.size)
        fs.rename(f, dir.child("A.txt"))
        assertEquals(listOf("A.txt"), fs.listAll(dir).map { it.name })
        // Marked against changes, as files from a CD are.
        dir.child("A.txt").file.setReadOnly()
        fs.delete(dir.child("A.txt"), false)
        assertNull(fs.stat(dir.child("A.txt")))
        for (n in listOf("a:b", "con", "x.", "a\\..\\b")) {
            assertNull(n, fs.stat(Location(Location.LOCAL, "", dir.path + "/" + n)))
            try { fs.output(Location(Location.LOCAL, "", dir.path + "/" + n)).close(); fail(n) } catch (e: IOException) { assertTrue(e.message, "possible name" in e.message!!) }
        }
        assertEquals(emptyList<String>(), fs.listAll(dir).map { it.name })
        // Longer than the 260 characters that used to be the limit.
        var deep = dir
        repeat(8) { deep = deep.child("a long name for a folder, number $it, so that it all adds up"); fs.mkdir(deep) }
        fs.output(deep.child("end.txt")).use { it.write(1) }
        fs.rename(deep.child("end.txt"), deep.child("done.txt"))
        assertEquals(1, fs.stat(deep.child("done.txt"))!!.size)
        Transfer(vfs, control).copy(listOf(dir), root.child("to").also(fs::mkdir)).let { assertEquals("${it.failures.map { f -> f.reason }}", 0, it.failures.size) }
        Transfer(vfs, control).delete(listOf(dir)).let { assertEquals(0, it.failures.size) }
    }

    @Test fun openElsewhere() {
        val f = root.child("busy.txt")
        f.file.writeText("x")
        // As most Windows programs hold their files.
        val p = ProcessBuilder("powershell", "-NoProfile", "-Command", "\$f=[IO.File]::Open('${f.file.path}','Open','ReadWrite','None'); 'open'; [Console]::In.ReadLine(); \$f.Close()").start()
        try {
            assertEquals("open", p.inputStream.bufferedReader().readLine())
            try { fs.rename(f, root.child("other.txt")); fail() } catch (e: IOException) { assertTrue(e.message, "open in a program" in e.message!!) }
            assertNotNull(fs.stat(f))
        } finally { p.outputStream.use { it.write("\n".toByteArray()) }; p.waitFor() }
        fs.rename(f, root.child("other.txt"))
    }

    /** Deleting a folder must never delete what a junction in it leads to. */
    @Test fun junctions() {
        val precious = root.child("precious").also(fs::mkdir)
        precious.child("keep.txt").file.writeText("x")
        val dir = root.child("dir").also(fs::mkdir)
        run("cmd", "/c", "mklink", "/J", dir.child("link").file.path, precious.file.path)
        val e = fs.stat(dir.child("link"))!!
        assertTrue(e.isDir && e.isLink)
        assertEquals(listOf("keep.txt"), fs.listAll(e.location).map { it.name })
        assertEquals(0, Transfer(vfs, control).delete(listOf(dir)).failures.size)
        assertTrue(precious.child("keep.txt").file.exists())
        // Documents has hidden ones that nobody may enter.
        Pc.here.own.find { it.name == "Documents" }?.let { d -> assertTrue(fs.listAll(d).none { it.name == "My Music" }) }
    }

    @Test fun recycleBin() {
        val t = WindowsTrash(fs)
        val name = "folderworx test ${System.nanoTime()}.txt"
        val f = root.child(name)
        f.file.writeText("bring me back")
        assertTrue(t.covers(f))
        val x = t.put(f)
        assertFalse(f.file.exists())
        // Windows itself lists it, under its name and with its folder.
        val seen = run("powershell", "-NoProfile", "-Command", "\$b=(New-Object -ComObject Shell.Application).NameSpace(10); \$b.Items() | % { \$b.GetDetailsOf(\$_,1) + '\\' + \$_.Name }")
        assertTrue(seen, name.removeSuffix(".txt") in seen)
        val mine = t.list().single { it.original.name == name }
        assertEquals(f.path, mine.original.path)
        assertEquals(x.holder, mine.holder)
        assertTrue(Math.abs(mine.deletedAt - System.currentTimeMillis()) < 60_000)
        f.file.writeText("another")
        assertEquals(name.replace(".txt", " (2).txt"), t.restore(mine).name)
        assertFalse(mine.holder.exists())
        assertFalse(t.covers(Location.local("C:\\")))
    }

    @Test fun foreignNames() {
        val a = org.folderworx.archive.ArchiveFileSystem(vfs, File(tmp.root, "c"), NativeArchives).also { vfs.register(Location.ARCHIVE, it) }
        val zip = root.child("z.zip")
        java.util.zip.ZipOutputStream(zip.file.outputStream()).use { z -> for (n in listOf("12:30.txt", "con", "ä/ß?.txt", "ok.txt")) { z.putNextEntry(java.util.zip.ZipEntry(n)); z.write(n.toByteArray()); z.closeEntry() } }
        val out = root.child("out").also(fs::mkdir)
        val o = org.folderworx.archive.Packing(vfs, a).extractAll(zip, out, control)
        assertEquals("${o.failures.map { it.reason }}", 0, o.failures.size)
        assertEquals(setOf("12：30.txt", "con_", "ä", "ok.txt"), fs.listAll(out.child("z")).map { it.name }.toSet())
        assertEquals("ä/ß?.txt", out.child("z").child("ä").child("ß？.txt").file.readText())
    }

    @Test fun passwords() {
        val v: Vault = WindowsVault
        val s = v.seal("secret".toByteArray(), "a".toByteArray())
        assertArrayEquals("secret".toByteArray(), v.open(s, "a".toByteArray()))
        try { v.open(s, "b".toByteArray()); fail() } catch (_: java.security.GeneralSecurityException) {}
        assertFalse("secret" in String(s, Charsets.ISO_8859_1))
    }

    @Test fun programsAndPictures() {
        val apps = WindowsApps()
        val f = root.child("a.txt").also { it.file.writeText("x") }
        val l = apps.choices(fs.stat(f)!!)
        assertTrue("${l.map { it.label }}", l.any { it.label.contains("Notepad", true) })
        assertEquals(WindowsApps.DEFAULT, apps.systemDefault(fs.stat(f)!!))
        val odd = root.child("a.nobodyknows").also { it.file.writeText("x") }
        assertNull(apps.systemDefault(fs.stat(odd)!!))
        assertTrue(apps.choices(fs.stat(odd)!!, true).isNotEmpty())
        val t = apps.terminals()
        assertTrue("${t.map { it.label }}", t.size >= 2)
        assertTrue("icons: ${t.map { it.icon != null }}", t.any { it.icon != null })
        assertNotNull(WindowsShell.picture("C:\\Windows\\System32\\notepad.exe", 96, false))
        assertEquals("text/plain", Pc.here.typeOf("txt"))
        Pc.here.isDark()
    }

    @Test fun watching() {
        val n = java.util.concurrent.CountDownLatch(1)
        val end = Watch.start(root.path) { n.countDown() }
        Thread.sleep(300)
        root.child("new.txt").file.writeText("x")
        assertTrue(n.await(5, java.util.concurrent.TimeUnit.SECONDS))
        end()
    }

    @Test fun radioAndWifiAnswer() {
        val r = WindowsRadio()
        r.refresh()
        val w = WindowsWifi { _, _ -> false }
        println("Bluetooth: ${r.exists}, Wi-Fi: ${w.isAllowed}")
        w.cleanUp()
    }

    @Test fun nobodyElseGetsOut() {
        val shared = root.child("shared").also(fs::mkdir)
        root.child("secret.txt").file.writeText("x")
        val h = org.folderworx.link.Host(fs) { listOf(org.folderworx.link.SharedVolume("Home", shared.path)) }
        fun ask(path: String) = h.Session().answer(3, java.io.DataInputStream(java.io.ByteArrayOutputStream().also { b -> java.io.DataOutputStream(b).let { o -> val t = path.toByteArray(); o.writeInt(t.size); o.write(t) } }.toByteArray().inputStream())) {}
        run("cmd", "/c", "mklink", "/J", shared.child("way out").file.path, root.file.path)
        shared.child("in.txt").file.writeText("x")
        assertEquals(1, ask("/Home/in.txt")[0].toInt())
        for (p in listOf("/Home/way out/secret.txt", "/Home/way out", "/Home/WAY OUT/secret.txt", "/Home/..\\secret.txt", "/Home/../secret.txt", "/Home/x\\..\\..\\secret.txt", "/Home/C:/Windows", "/Home/secret.txt::\$DATA")) {
            val found = try { ask(p)[0].toInt() == 1 } catch (_: IOException) { false }
            assertFalse(p, found)
        }
    }
}
