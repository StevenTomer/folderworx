package org.folderworx

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.folderworx.net.ServerGone
import org.folderworx.ops.Borrowed
import org.folderworx.ops.Clash
import org.folderworx.ops.Jobs
import org.folderworx.ops.JobsHome
import org.folderworx.ops.Settle
import org.folderworx.ops.Trash
import org.folderworx.vfs.Entry
import org.folderworx.vfs.FileSystem
import org.folderworx.vfs.LocalFileSystem
import org.folderworx.vfs.Location
import org.folderworx.vfs.Vfs
import org.folderworx.vfs.moveOver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.lang.reflect.Proxy
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class BorrowedTest {
    @get:Rule val tmp = TemporaryFolder()
    private val disk = LocalFileSystem()

    /** A "server" that is a folder here, and can be out of reach. */
    private inner class Far : FileSystem by disk {
        @Volatile var broken: IOException? = null
        @Volatile var fixed = false
        private fun here(l: Location) = Location.local(l.path)
        override fun stat(location: Location): Entry? { broken?.let { throw it }; return disk.stat(here(location))?.copy(location = location) }
        override fun input(location: Location) = disk.input(here(location))
        override fun output(location: Location, size: Long) = disk.output(here(location))
        override fun canChange(location: Location) = !fixed
    }

    private val far = Far()
    private val vfs = Vfs().register(Location.SFTP, far)
    private val noTrash = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Trash::class.java)) { _, _, _ -> null } as Trash
    private val jobs = Jobs(object : JobsHome { override fun stayOn() {}; override fun changed(paths: List<String>) {} }, CoroutineScope(Dispatchers.Default), vfs, noTrash)
    private val asked = ArrayList<Clash>()
    private var answer = Settle.REPLACE
    private val server by lazy { tmp.newFolder("server") }
    private val kept by lazy { tmp.newFolder("open") }
    private val rescue by lazy { tmp.newFolder("Downloads") }
    private fun borrowed() = Borrowed(kept, vfs, jobs, { rescue }) { asked += it; answer }

    private fun idle() { val end = System.nanoTime() + 10_000_000_000; while (jobs.jobs.value.any { it.active }) { check(System.nanoTime() < end) { "still busy" }; Thread.sleep(5) } }
    private fun on(name: String, text: String) = File(server, name).apply { writeText(text); setLastModified(1_700_000_000_000) }
    private fun Borrowed.get(name: String): File {
        val f = CompletableFuture<File>()
        open(Entry(Location(Location.SFTP, "s", Location.local(File(server, name).path).path), false)) { f.complete(it) }
        return f.get(5, TimeUnit.SECONDS).also { idle() }
    }
    private fun Borrowed.settle(rounds: Int = 2) { repeat(rounds) { look() }; idle() }

    @Test fun whatIsSavedGoesBack() {
        val far = on("a b.txt", "one")
        val b = borrowed()
        val f = b.get("a b.txt")
        assertEquals("a b.txt" to "one", f.name to f.readText())
        b.settle(5)
        assertEquals(1_700_000_000_000, far.lastModified())
        f.writeText("one and two")
        // Not while it may still be being written.
        b.look(); idle()
        assertEquals("one", far.readText())
        b.settle()
        assertEquals("one and two", far.readText())
        // Again, now the way most editors do it: a new file takes the place of the old one.
        File(f.parentFile, "x.tmp").apply { writeText("three") }.moveOver(f)
        b.settle(3)
        assertEquals("three", far.readText())
        assertTrue(asked.isEmpty())
        assertEquals(f, b.get("a b.txt"))
    }

    @Test fun othersChangesAreNotOverwrittenUnasked() {
        val far = on("a.txt", "one")
        val b = borrowed()
        val f = b.get("a.txt")
        f.writeText("mine")
        far.writeText("theirs!")
        answer = Settle.LATER
        b.settle(5)
        assertEquals("theirs!", far.readText())
        assertEquals(listOf(false), asked.map { it.gone })
        // Saved once more, so asked once more.
        f.writeText("mine 2")
        answer = Settle.KEEP_BOTH
        b.settle(3)
        assertEquals("theirs!" to "mine 2", far.readText() to File(server, "a (2).txt").readText())
        // From now on it is about the new one.
        f.writeText("mine 3")
        b.settle(3)
        assertEquals("theirs!" to "mine 3", far.readText() to File(server, "a (2).txt").readText())
        assertEquals(2, asked.size)
        // Opened again, it is the other one.
        assertNotEquals(f, b.get("a.txt"))
    }

    @Test fun whatIsGoneCanBePutBack() {
        val far = on("a.txt", "one")
        val b = borrowed()
        val f = b.get("a.txt")
        far.delete()
        f.writeText("mine")
        b.settle(3)
        assertEquals(listOf(true), asked.map { it.gone })
        assertEquals("mine", far.readText())
    }

    @Test fun whatCouldNotBeSentIsSentLater() {
        val there = on("a.txt", "one")
        val b = borrowed()
        val f = b.get("a.txt")
        f.writeText("mine")
        far.broken = IOException("No way.")
        b.settle(5)
        assertEquals("one", there.readText())
        assertEquals(1, jobs.jobs.value.size)
        assertTrue(jobs.jobs.value[0].failures[0].reason.startsWith("“a.txt” could not be saved on the server: No way."))
        // Saving once more, still without luck, does not pile up messages.
        f.writeText("mine 2")
        b.settle(3)
        assertEquals(1, jobs.jobs.value.size)
        f.writeText("mine")
        // The app was ended and started again, days later.
        far.broken = null
        val again = borrowed()
        again.load(System.currentTimeMillis() + 10 * 86_400_000L)
        again.settle(3)
        assertEquals("mine", there.readText())
        assertTrue(asked.isEmpty())
        // Nothing left to send: gone after two days.
        borrowed().load(System.currentTimeMillis() + 86_400_000)
        assertTrue(f.exists())
        borrowed().load(System.currentTimeMillis() + 10 * 86_400_000L)
        assertFalse(f.exists())
    }

    @Test fun anEmptiedFileIsNotSentAtOnce() {
        val there = on("a.txt", "one")
        val b = borrowed()
        val f = b.get("a.txt")
        f.writeText("")
        b.settle(4)
        assertEquals("one", there.readText())
        b.settle(4)
        assertEquals("", there.readText())
    }

    @Test fun someCanOnlyBeRead() {
        val there = on("a.docx", "one")
        far.fixed = true
        val b = borrowed()
        val f = b.get("a.docx")
        assertFalse(if (Location.isWindows) f.canWrite() else java.nio.file.Files.getPosixFilePermissions(f.toPath()).contains(java.nio.file.attribute.PosixFilePermission.OWNER_WRITE))
        f.setWritable(true)
        f.writeText("x")
        b.settle(3)
        assertEquals("one", there.readText())
    }

    @Test fun changesOutliveTheServer() {
        on("a.txt", "one")
        val b = borrowed()
        val f = b.get("a.txt")
        f.writeText("mine")
        File(rescue, "a.txt").writeText("something else")
        far.broken = ServerGone()
        b.settle(3)
        assertEquals("mine", File(rescue, "a (2).txt").readText())
        assertTrue(b.isEmpty)
        assertEquals("something else", File(rescue, "a.txt").readText())
    }

    @Test fun veryLongNames() {
        val name = "ü".repeat(120) + ".txt"
        val there = on(name, "one")
        val b = borrowed()
        val f = b.get(name)
        f.writeText("mine")
        b.settle(3)
        assertEquals("mine", there.readText())
    }
}
