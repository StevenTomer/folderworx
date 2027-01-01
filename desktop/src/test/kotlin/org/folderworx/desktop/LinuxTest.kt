package org.folderworx.desktop

import org.folderworx.search.Filter
import org.folderworx.search.NameQuery
import org.folderworx.vfs.FileKind
import org.folderworx.vfs.LocalFileSystem
import org.folderworx.vfs.Location
import org.folderworx.vfs.Vfs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.folderworx.ui.Clipboard
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class LinuxTest {
    @get:Rule val tmp = TemporaryFolder()
    private val fs = LocalFileSystem()
    private fun here(f: File) = Location.local(f.path)

    private val table = """
        /dev/sda2 / ext4 rw,relatime 0 0
        proc /proc proc rw 0 0
        /dev/sda3 /home btrfs rw 0 0
        /dev/sdb1 /run/media/me/My\040Stick vfat rw 0 0
        //nas/x /mnt/nas cifs rw 0 0
        /dev/loop3 /snap/core/1 squashfs ro 0 0
        /dev/sda1 /boot/efi vfat rw 0 0
        /dev/sdc1 /data ext4 rw 0 0
        gvfsd-fuse /run/user/1000/gvfs fuse.gvfsd-fuse rw 0 0
    """.trimIndent()

    @Test fun showsTheDisksThatMatter() {
        val v = LinuxVolumes("/home/me") { Mount.all(table) }
        assertEquals(listOf("Home", "Whole disk", "data", "nas", "My Stick"), v.list().map { it.name })
        assertEquals(listOf("My Stick"), v.list().filter { it.removable }.map { it.name })
        assertEquals("Home", v.volumeOf(Location.local("/home/me/a/b"))?.name)
        assertEquals("Whole disk", v.volumeOf(Location.local("/home/you"))?.name)
        assertEquals("nas", v.volumeOf(Location.local("/mnt/nas/x"))?.name)
        assertFalse("/" in v.roots())
        assertEquals("/home/me/x", v.real(Location.local("/~/x")).path)
    }

    @Test fun trashFollowsTheDesktopsRules() {
        val home = File(tmp.root, "share/Trash")
        val t = XdgTrash(fs, home, { listOf(Mount("/dev/x", "/", "ext4", true)) }, 1000)
        val f = File(tmp.newFolder("docs"), "a b+ü%.txt").apply { writeText("one") }
        assertTrue(t.covers(here(f)))
        val put = t.put(here(f))
        assertFalse(f.exists())
        val note = File(home, "info/a b+ü%.txt.trashinfo").readLines()
        assertEquals("[Trash Info]", note[0])
        assertEquals("Path=" + tmp.root.path + "/docs/a%20b%2B%C3%BC%25.txt", note[1])
        assertTrue(Regex("DeletionDate=\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\d").matches(note[2]))
        assertEquals("one", File(home, "files/a b+ü%.txt").readText())
        // A second one with the same name gets another.
        f.writeText("two"); t.put(here(f))
        assertEquals(2, t.list().size)
        assertTrue(t.list().all { it.original == here(f) })
        f.writeText("three")
        val back = t.restore(put)
        assertEquals("one", File(back.path).readText())
        assertEquals("three", f.readText())
        assertEquals(1, t.list().size)
        assertFalse("nothing in the trash goes to the trash", t.covers(t.list()[0].entry.location))
    }

    @Test fun otherDisksHaveTheirOwnTrash() {
        val disk = tmp.newFolder("disk")
        val t = XdgTrash(fs, File(tmp.root, "share/Trash"), { listOf(Mount("/dev/x", "/", "ext4", true), Mount("/dev/y", disk.path, "ext4", true)) }, 1000)
        val f = File(disk, "sub").apply { mkdir() }.let { File(it, "x.txt") }.apply { writeText("x") }
        t.put(here(f))
        assertTrue(File(disk, ".Trash-1000/info/x.txt.trashinfo").readText().contains("\nPath=sub/x.txt\n"))
        assertEquals(here(f), t.list().single().original)
        val ro = XdgTrash(fs, File(tmp.root, "share/Trash"), { listOf(Mount("/dev/x", "/", "ext4", true), Mount("/dev/y", disk.path, "ext4", false)) }, 1000)
        assertFalse(ro.covers(here(File(disk, "sub"))))
        assertFalse("not the disk itself", t.covers(here(disk)))
    }

    /** gio, where it is installed, has to agree with us. */
    @Test fun gioUnderstandsOurTrash() {
        org.junit.Assume.assumeTrue(DesktopApp.find("gio") != null && Mount.of(tmp.root.canonicalPath)?.path == Mount.of(Folders.home)?.path)
        val share = tmp.newFolder("xdg")
        val f = tmp.newFile("für gio.txt")
        XdgTrash(fs, File(share, "Trash")).put(here(f))
        val p = ProcessBuilder("gio", "list", "-a", "trash::orig-path", "trash:///").apply { environment()["XDG_DATA_HOME"] = share.path }.start()
        val out = p.inputStream.readBytes().decodeToString()
        org.junit.Assume.assumeTrue("no trash service here", p.waitFor() == 0 && out.isNotBlank())
        assertTrue(out, out.contains(f.path))
    }

    @Test fun commandLinesOfPrograms() {
        assertEquals(listOf("sh", "-c", "echo \"a b\" \$HOME", "x y"), DesktopApp.words("""sh -c "echo \"a b\" \${'$'}HOME" x\ y"""))
        fun app(exec: String) = File(tmp.root, "a.desktop").apply { writeText("[Desktop Entry]\nType=Application\nName=A\nIcon=pic\nExec=$exec\nMimeType=text/plain;image/*;\n[Desktop Action x]\nExec=other\n") }.let { DesktopApp.read("a.desktop", it)!! }
        assertEquals(listOf("ed", "--new", "/a b"), app("ed --new %F").command("/a b"))
        assertEquals(listOf("ed", "file:///a%20b"), app("ed %U").command("/a b"))
        assertEquals(listOf("ed", "--icon", "pic", "A", "--file=/a", "100%"), app("ed %i %c --file=%f 100%%").command("/a"))
        assertEquals("a dollar sign stays one", listOf("ed", "--file=/\$1 x"), app("ed --file=%f").command("/\$1 x"))
        assertEquals(listOf("ed", "/a"), app("ed").command("/a"))
        assertEquals(setOf("text/plain", "image/*"), app("ed").types)
    }

    @Test fun indexFindsAndRemembers() {
        val root = tmp.newFolder("home")
        File(root, "Documents/Taxes").mkdirs(); File(root, ".cache").mkdirs(); File(root, "code/node_modules/x").mkdirs()
        File(root, "Documents/Taxes/lease ä.pdf").writeText("x"); File(root, ".cache/lease.txt").writeText("x"); File(root, "code/node_modules/x/lease.js").writeText("x"); File(root, "code/lease.kt").writeText("x")
        val vfs = Vfs().register(Location.LOCAL, fs)
        fun make() = HomeIndex(vfs, File(tmp.root, "names"), { listOf(root.path) }, { listOf(root.path + "/Documents") })
        val i = make().apply { refresh() }
        fun find(i: HomeIndex, q: String, f: Filter = Filter()) = i.search(NameQuery(q), f, false, 100).map { it.location.path.removePrefix(root.path) }.sorted()
        assertEquals(listOf("/Documents/Taxes/lease ä.pdf", "/code/lease.kt"), find(i, "lease"))
        assertEquals(listOf("/Documents/Taxes/lease ä.pdf"), find(make().apply { load() }, "lease", Filter(FileKind.DOCUMENT)).filter { "pdf" in it })
        assertEquals(listOf("/Documents/Taxes"), find(i, "taxes", Filter(FileKind.FOLDER)))
        assertEquals(listOf("lease ä.pdf"), i.recent(10).map { it.name })
        File(root, "code/lease.kt").delete()
        assertEquals("what is gone is not shown", listOf("/Documents/Taxes/lease ä.pdf"), find(i, "lease"))
    }

    @Test fun watchingTellsOnce() {
        val d = tmp.newFolder("w")
        val a = CountDownLatch(1); var b = 0
        val stopA = Watch.start(d.path) { a.countDown() }
        val stopB = Watch.start(d.path) { b++ }
        stopB()
        File(d, "x").writeText("x")
        assertTrue(a.await(5, TimeUnit.SECONDS))
        assertEquals(0, b)
        stopA()
        Watch.start("/does/not/exist") {}()
    }

    @Test fun vaultKeepsSecrets() {
        val k = File(tmp.root, "v/key")
        val sealed = FileVault(k).seal("geheim".toByteArray(), "a".toByteArray())
        assertEquals("geheim", FileVault(k).open(sealed, "a".toByteArray()).decodeToString())
        assertTrue(runCatching { FileVault(k).open(sealed, "b".toByteArray()) }.isFailure)
        assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(java.nio.file.Files.getPosixFilePermissions(k.toPath())))
    }

    @Test fun filesFromOtherPrograms() {
        val f = File("/tmp/a b.txt")
        val own = FilesTransfer.of(Clipboard(listOf(Location.local(f.path)), true), null)
        assertEquals(own.original, FilesTransfer.read(own))
        // As another program sees it.
        val c = FilesTransfer.read(object : Transferable by own {})!!
        assertEquals(listOf(Location.local(f.path)), c.items)
        assertTrue(c.cut)
        assertNull(FilesTransfer.read(java.awt.datatransfer.StringSelection("hello")))
    }

    @Test fun serverFilesAreOnlyFetchedWhenWanted() {
        val far = listOf(Location(Location.SFTP, "s", "/x/a b.txt"))
        var asked = 0
        val own = FilesTransfer.of(Clipboard(far, true)) { asked++; assertEquals(far, it); CompletableFuture.completedFuture(listOf(File("/tmp/a b.txt"))) }
        // Within the app it stays what it is.
        assertEquals(Clipboard(far, true), FilesTransfer.read(own))
        assertEquals("sftp://s/x/a b.txt", own.getTransferData(DataFlavor.stringFlavor))
        assertEquals(0, asked)
        val c = FilesTransfer.read(object : Transferable by own {})!!
        assertEquals(Clipboard(listOf(Location.local("/tmp/a b.txt")), false), c)
        assertEquals(1, asked)
    }

    @Test fun copiesKeepProgramsAndLinks() {
        val mounted = ArrayList(listOf(Mount("/dev/x", "/", "ext4", true)))
        val linux = LinuxFileSystem { mounted }
        val vfs = Vfs().register(Location.LOCAL, linux)
        val a = tmp.newFolder("a"); val b = tmp.newFolder("b")
        fun mode(f: File) = java.nio.file.attribute.PosixFilePermissions.toString(java.nio.file.Files.getPosixFilePermissions(f.toPath()))
        val dir = File(a, "prog").apply { mkdir() }
        File(dir, "run.sh").apply { writeText("#!/bin/sh"); setExecutable(true) }
        File(dir, "secret").apply { writeText("s"); java.nio.file.Files.setPosixFilePermissions(toPath(), java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")) }
        File(dir, "real").mkdir(); File(dir, "real/x").writeText("x")
        java.nio.file.Files.createSymbolicLink(File(dir, "link").toPath(), File("real").toPath())
        java.nio.file.Files.createSymbolicLink(File(dir, "broken").toPath(), File("nowhere").toPath())
        fun copy(move: Boolean) = org.folderworx.ops.Transfer(vfs, object : org.folderworx.ops.Control {}).let { t -> if (move) t.move(listOf(here(dir)), here(b)) else t.copy(listOf(here(dir)), here(b)) }
        assertEquals(emptyList<Any>(), copy(false).failures)
        val c = File(b, "prog")
        assertTrue(File(c, "run.sh").canExecute())
        assertEquals("rw-------", mode(File(c, "secret")))
        assertEquals("real", java.nio.file.Files.readSymbolicLink(File(c, "link").toPath()).toString())
        assertEquals("nowhere", java.nio.file.Files.readSymbolicLink(File(c, "broken").toPath()).toString())
        assertEquals("x", File(c, "link/x").readText())
        assertTrue(File(dir, "real/x").exists())
        // Looking through everything stays on this disk.
        mounted += Mount("/dev/y", File(c, "real").path, "ext4", true)
        fun names(stay: Boolean) = buildList { LinuxFileSystem { mounted }.let { f -> Vfs().register(Location.LOCAL, f).walk(here(c), stay) { add(it.name); true } } }
        assertTrue("x" in names(false)); assertFalse("x" in names(true))
    }

    @Test fun pipesDontBlock() {
        val pipe = File(tmp.root, "pipe")
        org.junit.Assume.assumeTrue(ProcessBuilder("mkfifo", pipe.path).start().waitFor() == 0)
        val e = runCatching { LinuxFileSystem().input(here(pipe)).read() }.exceptionOrNull()
        assertTrue("$e", e is java.io.IOException && "ordinary" in e.message!!)
    }
}
