package org.folderworx

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.folderworx.link.Identity
import org.folderworx.link.Lan
import org.folderworx.link.LanDevice
import org.folderworx.link.LinkHome
import org.folderworx.link.Links
import org.folderworx.link.NotConfirmed
import org.folderworx.link.NotExpected
import org.folderworx.link.PeerFileSystem
import org.folderworx.link.PrivateWifi
import org.folderworx.link.Radio
import org.folderworx.link.RadioDoor
import org.folderworx.link.SharedVolume
import org.folderworx.link.Speed
import org.folderworx.vfs.AccessException
import org.folderworx.vfs.LocalFileSystem
import org.folderworx.vfs.Location
import org.folderworx.vfs.listAll
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** Whole devices that have no Bluetooth and meet on the same network. */
class LanLinkTest {
    @get:Rule val tmp = TemporaryFolder()

    private class Air {
        val there = LinkedHashMap<String, LanDevice>()
        val eyes = ArrayList<(List<LanDevice>) -> Unit>()
        @Synchronized fun tell() = eyes.toList().forEach { it(there.values.toList()) }
        fun lan() = object : Lan {
            override fun announce(name: String, port: Int, mark: String): Closeable { synchronized(this@Air) { there[mark] = LanDevice(name, "127.0.0.1", port, mark) }; tell(); return Closeable { synchronized(this@Air) { there.remove(mark) }; tell() } }
            override fun look(now: (List<LanDevice>) -> Unit): Closeable { synchronized(this@Air) { eyes += now }; now(synchronized(this@Air) { there.values.toList() }); return Closeable { synchronized(this@Air) { eyes -= now } } }
        }
    }

    private object NoRadio : Radio {
        override val exists = false; override val isOn = false; override val isAllowed = false; override val name: String? = null
        override fun nameOf(address: String): String? = null
        override fun listen(): RadioDoor = throw IOException()
        override fun connect(address: String): Socket = throw IOException()
    }
    private object NoWifi : PrivateWifi {
        override val isAllowed = false; override val isUp = false
        override fun open(): PrivateWifi.Group? = null
        override fun join(name: String, password: String) = false
        override fun leave() {}
    }

    private val all = ArrayList<Links>()
    private inner class Device(val air: Air, name: String, volumes: List<SharedVolume>, allowed: (String) -> Boolean = { true }) {
        val me: Identity = Pair2.newIdentity()
        val links = Links(tmp.newFile().apply { delete() }, CoroutineScope(Dispatchers.Default), LocalFileSystem(), { volumes }, NoRadio, NoWifi, object : LinkHome {
            override val name = name; override val system = "Test"
            override fun identity() = me
            override fun stayOn(on: Boolean) {}
            override fun stayAwake() {}
        }, air.lan(), allowed).also { all += it }
        val files = PeerFileSystem(links::find)
        fun sees(name: String) = wait("$name to appear") { links.nearby.value.find { it.name == name } }
    }

    private fun <T : Any> wait(what: String, get: () -> T?): T {
        val end = System.nanoTime() + 10_000_000_000
        while (System.nanoTime() < end) { get()?.let { return it }; Thread.sleep(10) }
        error("Waited for $what")
    }

    @After fun end() = all.forEach { it.expecting = false; it.stopAll() }

    private fun pair(a: Device, b: Device, one: Boolean = true, two: Boolean = true): Result<Unit> {
        a.links.expecting = true; b.links.expecting = true
        val d = a.sees(b.links.myName)
        val done = CompletableFuture.supplyAsync { runCatching { a.links.connect(d); Unit } }
        val p = wait("the question") { a.links.question.value }; val q = wait("the other question") { b.links.question.value }
        assertEquals(p.code, q.code)
        p.answer.complete(one); q.answer.complete(two)
        return done.get(10, TimeUnit.SECONDS).also { a.links.expecting = false; b.links.expecting = false }
    }

    @Test fun meetingAndComingBack() {
        val root = tmp.newFolder("b"); File(root, "hello.txt").writeText("hi")
        val air = Air()
        val a = Device(air, "PC", emptyList()); val b = Device(air, "Phone", listOf(SharedVolume("Storage", root.path)))
        pair(a, b).getOrThrow()
        fun text() = a.files.input(Links.at(b.me.id, "/Storage/hello.txt")).use { it.readBytes().decodeToString() }
        assertEquals("hi", text())
        assertEquals(Speed.WIFI, a.links.up.value[b.me.id])
        // Gone, and nobody lets it in any more.
        a.links.disconnect(b.me.id)
        wait("the end") { Unit.takeIf { a.links.up.value.isEmpty() && b.links.up.value.isEmpty() } }
        assertTrue(runCatching { text() }.exceptionOrNull() is IOException)
        // With sharing on, it comes back without a question.
        b.links.setSharing(true)
        wait("the announcement") { air.there.values.firstOrNull() }
        assertEquals("hi", text())
        assertNull(a.links.question.value); assertNull(b.links.question.value)
        // Forgotten means forgotten.
        b.links.forget(a.me.id)
        wait("the end") { Unit.takeIf { a.links.up.value.isEmpty() } }
        assertTrue(runCatching { text() }.exceptionOrNull() is NotExpected)
    }

    @Test fun aDeadAnnouncementIsSteppedOver() {
        val air = Air(); val a = Device(air, "A", emptyList()); val b = Device(air, "B", emptyList())
        pair(a, b).getOrThrow()
        a.links.disconnect(b.me.id)
        // B ended suddenly and came back: its old announcement is still around, and comes first.
        val closed = java.net.ServerSocket(0).use { it.localPort }
        val old = org.folderworx.link.Mark.of(b.me.id)
        synchronized(air) { val now = LinkedHashMap(air.there); air.there.clear(); air.there[old] = LanDevice("B", "127.0.0.1", closed, old); air.there.putAll(now) }
        b.links.setSharing(true)
        assertTrue(a.links.find(b.me.id).isUp)
    }

    @Test fun aBrokenCopyLeavesNothingBehind() {
        val root = tmp.newFolder("b"); val air = Air()
        val a = Device(air, "PC", emptyList()); val b = Device(air, "Phone", listOf(SharedVolume("Storage", root.path)))
        pair(a, b).getOrThrow()
        val part = org.folderworx.ops.Transfer.partName("film.mp4")
        for (name in listOf(part, "notes.txt")) a.files.output(Links.at(b.me.id, "/Storage/$name")).apply { write(ByteArray(3_000_000)); flush() }
        assertEquals(setOf(part, "notes.txt"), root.list()!!.toSet())
        a.links.disconnect(b.me.id)
        // Only what is known to be half a copy goes.
        wait("the half copy to go") { Unit.takeIf { root.list()!!.toList() == listOf("notes.txt") } }
    }

    @Test fun bothHaveToConfirm() {
        for ((one, two) in listOf(false to true, true to false)) {
            val air = Air()
            val a = Device(air, "A", emptyList()); val b = Device(air, "B", emptyList())
            assertTrue(pair(a, b, one, two).exceptionOrNull() is NotConfirmed)
            assertTrue(a.links.known.value.isEmpty() && b.links.known.value.isEmpty() && a.links.up.value.isEmpty())
        }
    }

    @Test fun strangersGetNothing() {
        val air = Air()
        val a = Device(air, "Stranger", emptyList()); val b = Device(air, "Phone", listOf(SharedVolume("Storage", tmp.root.path)))
        b.links.setSharing(true); a.links.expecting = true
        // Sharing is for confirmed devices. Nobody is even asked.
        assertTrue(runCatching { a.links.connect(a.sees("Phone")) }.exceptionOrNull() is NotExpected)
        assertNull(b.links.question.value)
        assertTrue(b.links.up.value.isEmpty())
    }

    @Test fun announcementsOnlyMeanSomethingToFriends() {
        val air = Air()
        val a = Device(air, "A", emptyList()); val b = Device(air, "B", emptyList()); val c = Device(air, "C", emptyList())
        pair(a, b).getOrThrow()
        fun mark() = air.there.values.first { it.name == "B" }.mark
        b.links.setSharing(true); a.links.expecting = true; c.links.expecting = true
        val first = a.sees("B")
        assertEquals(b.me.id, a.links.knownAs(first)?.id)
        assertNull(c.links.knownAs(first))
        assertFalse(b.me.id.take(8) in first.mark)
        val old = mark()
        b.links.setSharing(false); b.links.disconnect(a.me.id)
        wait("silence") { Unit.takeIf { air.there.values.none { it.name == "B" } } }
        b.links.setSharing(true); wait("the announcement") { air.there.values.find { it.name == "B" } }
        assertNotEquals(old, mark())
    }

    @Test fun theWholeDiskButNotEverything() {
        val air = Air(); val dir = tmp.newFolder("x"); File(dir, "f").writeText("1"); val secret = tmp.newFolder("no"); File(secret, "s").writeText("2")
        java.nio.file.Files.createSymbolicLink(File(dir, "way").toPath(), secret.toPath())
        val a = Device(air, "Phone", emptyList()); val b = Device(air, "PC", listOf(SharedVolume("Whole disk", if (Location.isWindows) "/C:" else "/"))) { !it.startsWith(secret.canonicalPath, Location.isWindows) }
        pair(a, b).getOrThrow()
        fun at(f: File) = Links.at(b.me.id, "/Whole disk" + Location.local(f.path).path.removePrefix("/C:"))
        assertTrue(a.files.listAll(Links.at(b.me.id, "/Whole disk")).any { it.name == if (Location.isWindows) "Windows" else "usr" })
        assertEquals("1", a.files.input(at(File(dir, "f"))).use { it.readBytes() }.decodeToString())
        for (f in listOf(File(secret, "s"), File(dir, "way/s"))) assertTrue(runCatching { a.files.input(at(f)).use { it.readBytes() } }.exceptionOrNull() is AccessException)
        assertTrue(runCatching { a.files.delete(Links.at(b.me.id, "/Whole disk"), true) }.exceptionOrNull() is AccessException)
    }
}
