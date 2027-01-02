package org.folderworx.desktop

import org.folderworx.search.Filter
import org.folderworx.search.NameQuery
import org.folderworx.vfs.FileKind
import org.folderworx.vfs.Location
import org.folderworx.vfs.Vfs
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class IndexTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun indexFindsAndRemembers() {
        val root = tmp.newFolder("home")
        File(root, "Documents/Taxes").mkdirs(); File(root, ".cache").mkdirs(); File(root, "code/node_modules/x").mkdirs()
        File(root, "Documents/Taxes/lease ä.pdf").writeText("x"); File(root, ".cache/lease.txt").writeText("x"); File(root, "code/node_modules/x/lease.js").writeText("x"); File(root, "code/lease.kt").writeText("x")
        val here = Location.local(root.path).path
        val vfs = Vfs().register(Location.LOCAL, Pc.here.files())
        fun make() = HomeIndex(vfs, File(tmp.root, "names"), { listOf(here) }, { listOf(here + "/Documents") })
        val i = make().apply { refresh() }
        fun find(i: HomeIndex, q: String, f: Filter = Filter()) = i.search(NameQuery(q), f, false, 100).map { it.location.path.removePrefix(here) }.sorted()
        assertEquals(listOf("/Documents/Taxes/lease ä.pdf", "/code/lease.kt"), find(i, "lease"))
        assertEquals(listOf("/Documents/Taxes/lease ä.pdf"), find(make().apply { load() }, "lease", Filter(FileKind.DOCUMENT)).filter { "pdf" in it })
        assertEquals(listOf("/Documents/Taxes"), find(i, "taxes", Filter(FileKind.FOLDER)))
        assertEquals(listOf("lease ä.pdf"), i.recent(10).map { it.name })
        File(root, "code/lease.kt").delete()
        assertEquals("what is gone is not shown", listOf("/Documents/Taxes/lease ä.pdf"), find(i, "lease"))
    }
}
