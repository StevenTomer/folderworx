package org.folderworx

import org.folderworx.search.Filter
import org.folderworx.search.NameQuery
import org.folderworx.search.SizeRange
import org.folderworx.vfs.Entry
import org.folderworx.vfs.FileKind
import org.folderworx.vfs.LocalFileSystem
import org.folderworx.vfs.Location
import org.folderworx.vfs.Sort
import org.folderworx.vfs.SortBy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreTest {
    private val base = Location.local("/a/b")

    @Test fun locationRoundTrips() {
        for (l in listOf(base, Location.local("/"), Location("smb", "id 1/é", "/share/x y#?%20.txt"),
            Location("archive", "file:///a/b c.zip", "/in side/ü"))) assertEquals(l, Location.parse(l.toString()))
        assertNull(Location.parse("nonsense"))
    }

    @Test fun pathsCannotClimbOut() {
        assertEquals("/b", Location.normalize("/../a/../../b/./"))
        assertEquals("/", Location.normalize("//"))
        assertTrue(runCatching { base.child("..") }.isFailure)
        assertTrue(runCatching { base.child("x/y") }.isFailure)
    }

    @Test fun containment() {
        assertTrue(base.contains(Location.local("/a/b/c")))
        assertTrue(base.contains(base))
        assertFalse(base.contains(Location.local("/a/bc")))
        assertEquals(listOf("/", "/a", "/a/b"), base.ancestry().map { it.path })
    }

    @Test fun naturalOrderWithFoldersFirst() {
        val e = listOf("img10.jpg", "IMG2.jpg", "a").map { Entry(base.child(it), false) } + Entry(base.child("zoo"), true)
        assertEquals(listOf("zoo", "a", "IMG2.jpg", "img10.jpg"), e.sortedWith(Sort().comparator()).map { it.name })
        assertEquals(listOf("zoo", "img10.jpg", "IMG2.jpg", "a"), e.sortedWith(Sort(SortBy.NAME, false).comparator()).map { it.name })
    }

    @Test fun queryMatching() {
        assertTrue(NameQuery("tax 2025").matches("2025 Tax return.pdf"))
        assertFalse(NameQuery("tax 2024").matches("2025 Tax return.pdf"))
        assertTrue(NameQuery("*.pdf").matches("X.PDF"))
        assertFalse(NameQuery("*.pdf").matches("x.pdf.txt"))
        assertEquals(listOf(0, 1, 2, 3), listOf("tax.pdf", "taxes", "my tax", "syntax").map { NameQuery("tax").rank(it) })
    }

    @Test fun filters() {
        val txt = Entry(base.child("n.txt"), false, 10)
        assertTrue(Filter(FileKind.DOCUMENT).accepts(txt))
        assertFalse(Filter(FileKind.IMAGE).accepts(txt))
        assertFalse(Filter(size = SizeRange.SMALL).accepts(Entry(base, true)))
    }

    @Test fun blockedFolders() {
        assertTrue(LocalFileSystem.isBlocked("/storage/emulated/0/Android/data"))
        assertTrue(LocalFileSystem.isBlocked("/storage/1234-ABCD/Android/obb/x"))
        assertFalse(LocalFileSystem.isBlocked("/storage/emulated/0/Android/media"))
    }

    @Test fun netbiosNameSkipsGroups() {
        fun name(n: String, kind: Int, flags: Int) = n.padEnd(15).toByteArray() + byteArrayOf(kind.toByte(), flags.toByte(), 0)
        val head = ByteArray(56)
        val answer = head + byteArrayOf(3) + name("WORKGROUP", 0, 0x84) + name("NAS", 0x20, 4) + name("NAS", 0, 4)
        org.junit.Assert.assertEquals("NAS", org.folderworx.net.netbiosName(answer))
        org.junit.Assert.assertNull(org.folderworx.net.netbiosName(answer.copyOf(80)))
        org.junit.Assert.assertNull(org.folderworx.net.netbiosName(head))
    }
}
