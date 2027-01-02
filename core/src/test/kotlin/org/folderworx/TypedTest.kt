package org.folderworx

import org.folderworx.net.Server
import org.folderworx.net.Typed
import org.folderworx.vfs.Location
import org.junit.Assert.assertEquals
import org.junit.Test

class TypedTest {
    private val nas = Server("id-1", "sftp", "NAS", "nas.lan", user = "me")
    private val odd = Server("id-2", "sftp", "", "nas.lan", 2222, user = "me")
    private val share = Server("id-3", "smb", "", "192.0.2.1")
    private val cloud = Server("id-4", "dav", "", "cloud.example.com", 443, user = "me@example.com")
    private val plain = Server("id-5", "ftp", "", "ftp.example.com", encrypted = false)
    private val six = Server("id-6", "sftp", "", "fe80::1", user = "me")
    private val drive = Server("id-7", "gdrive", "", "www.googleapis.com", 443, user = "me@example.com")
    private val all = listOf(odd, nas, share, cloud, plain, six, drive)
    private val home = Location.local("/home/me")
    private fun parse(s: String, here: Location? = home) = Typed.parse(s, here, home, all)
    private fun at(s: Server, path: String) = Typed.Folder(s.at(path))
    private fun local(path: String) = Typed.Folder(Location.local(path))

    @Test fun paths() {
        assertEquals(local("/etc"), parse(" /etc/ "))
        assertEquals(local("/home/me"), parse("~", null))
        assertEquals(local("/home/me/a b"), parse("~/a b"))
        assertEquals(local("/a b/100%"), parse("file:///a%20b/100%25"))
        assertEquals(local("/a%20b"), parse("/a%20b"))
        assertEquals(local("/home/me/Music"), parse("Music"))
        assertEquals(local("/home/me/Music"), parse("Music", null))
        assertEquals(local("/home"), parse(".."))
        assertEquals(at(nas, "/srv/x"), parse("x", nas.at("/srv")))
        assertEquals(null, parse("  "))
        assertEquals(null, parse("gopher://x/y"))
    }

    @Test fun savedServers() {
        assertEquals(Typed.Start(nas), parse("sftp://nas.lan"))
        assertEquals(at(nas, "/"), parse("sftp://nas.lan/"))
        assertEquals(at(nas, "/srv/a%20b"), parse("SFTP://me:pw@NAS.lan/srv/a%20b/"))
        assertEquals(at(odd, "/srv"), parse("sftp://nas.lan:2222/srv"))
        // The one that is open comes first.
        assertEquals(at(odd, "/srv"), parse("sftp://nas.lan/srv", odd.at("/")))
        assertEquals(at(share, "/Media/Films"), parse("\\\\192.0.2.1\\Media\\Films"))
        assertEquals(at(share, "/Media"), parse("smb://192.0.2.1/Media"))
        assertEquals(at(cloud, "/dav/a b"), parse("https://cloud.example.com/dav/a%20b"))
        assertEquals(at(drive, "/My Drive"), parse("gdrive://me@example.com/My Drive"))
    }

    @Test fun otherServers() {
        assertEquals(Typed.Unknown("sftp://other@nas.lan/x"), parse("sftp://other:secret@nas.lan/x"))
        assertEquals(Typed.Unknown("smb://new/share"), parse("smb://new/share"))
        // Not silently without encryption.
        assertEquals(Typed.Unknown("ftps://ftp.example.com/x"), parse("ftps://ftp.example.com/x"))
        assertEquals(Typed.Unknown("http://cloud.example.com/dav"), parse("http://cloud.example.com/dav"))
    }

    @Test fun whatIsShownLeadsThereAgain() {
        assertEquals("sftp://me@nas.lan:2222/srv/a b", Typed.show(odd.at("/srv/a b"), all))
        assertEquals("https://me@example.com@cloud.example.com/dav/a%20b%2Bc", Typed.show(cloud.at("/dav/a b+c"), all))
        for (s in all) for (p in listOf("/x", "/a b+c/100%/ü?#", "/back\\slash")) {
            val l = s.at(p)
            if (s.scheme == Location.SMB && '\\' in p) continue // Can't be in a name there.
            assertEquals(Typed.Folder(l), parse(Typed.show(l, all)))
        }
        assertEquals(local("/a b"), parse(Typed.show(Location.local("/a b"), all)))
    }
}
