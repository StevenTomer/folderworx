package org.folderworx

import org.folderworx.net.Address
import org.folderworx.net.DavFileSystem
import org.folderworx.net.FtpFileSystem
import org.folderworx.net.Secrets
import org.folderworx.net.Server
import org.folderworx.net.ServerDirectory
import org.folderworx.ops.Control
import org.folderworx.ops.Transfer
import org.folderworx.vfs.EditedCopy
import org.folderworx.vfs.Location
import org.folderworx.vfs.NotSaved
import org.folderworx.vfs.Vfs
import org.folderworx.vfs.listAll
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

class WebTest {
    private val temp = { File.createTempFile("fwx", null) }

    @Test fun pastedAddresses() {
        fun a(host: String, port: Int?, path: String, scheme: String?, encrypted: Boolean?) = Address(host, port, path, scheme, encrypted)
        assertEquals(a("cloud.example.com", null, "/remote.php/dav/files/me and you", Location.DAV, true), Address.parse(" https://cloud.example.com/remote.php/dav/files/me%20and%20you/ "))
        assertEquals(a("10.0.0.2", 5005, "/a+b", Location.DAV, false), Address.parse("http://10.0.0.2:5005/a+b?x=1"))
        assertEquals(a("10.0.0.2", 2121, "", Location.FTP, null), Address.parse("ftp://10.0.0.2:2121"))
        assertEquals(a("nas", null, "/media/x%20y", null, null), Address.parse("\\\\nas\\media\\x%20y"))
        assertEquals(a("fe80::1", 22, "", Location.SFTP, null), Address.parse("sftp://[fe80::1]:22/"))
        assertEquals(a("fe80::1", null, "", null, null), Address.parse("fe80::1"))
        assertEquals(Address("example.com", null, "", null, null, "me"), Address.parse("me@example.com"))
        assertEquals(Address("example.com", 2222, "/x@y", Location.SFTP, null, "me"), Address.parse("sftp://me:pw@example.com:2222/x@y"))
    }

    /** A server whose firewall lets in no data connections, or only those agreed on with PASV. */
    private fun behindFirewall(pasvWorks: Boolean): Result<List<String>> = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1")).use { main ->
        val data = ServerSocket(0, 5, main.inetAddress)
        val dead = ServerSocket(0, 5, main.inetAddress).use { it.localPort }
        thread(isDaemon = true) {
            runCatching {
                main.accept().use { s ->
                    val r = s.getInputStream().bufferedReader()
                    fun say(t: String) = s.getOutputStream().run { write("$t\r\n".toByteArray()); flush() }
                    say("220 hello")
                    while (true) {
                        val port = if (pasvWorks) data.localPort else dead
                        when ((r.readLine() ?: break).substringBefore(' ').uppercase()) {
                            "USER" -> say("331 password")
                            "PASS" -> say("230 in")
                            "PWD" -> say("257 \"/\"")
                            "TYPE", "CWD", "OPTS" -> say("250 ok")
                            "FEAT" -> say("211-Features:\r\n EPSV\r\n211 End")
                            "EPSV" -> say("229 Entering Extended Passive Mode (|||$dead|)")
                            "PASV" -> say("227 Entering Passive Mode (127,0,0,1,${port / 256},${port % 256})")
                            "LIST" -> { say("150 here"); data.accept().use { it.getOutputStream().write("-rw-r--r-- 1 a a 5 Jan 01 2020 found.txt\r\n".toByteArray()) }; say("226 done") }
                            else -> say("502 no")
                        }
                    }
                }
            }
        }
        val server = Server("s", Location.FTP, "", "127.0.0.1", main.localPort, "me", encrypted = false)
        val fs = FtpFileSystem(object : ServerDirectory {
            override fun find(id: String) = server
            override fun secrets(server: Server) = Secrets("x")
        }, temp)
        runCatching { fs.listAll(Location(Location.FTP, "s", "/")).map { it.name } }.also { fs.forget("s"); data.close() }
    }

    @Test fun ftpFallsBackToTheOlderWay() = assertEquals(listOf("found.txt"), behindFirewall(true).getOrThrow())

    @Test fun ftpBehindAFirewallSaysSo() {
        val m = behindFirewall(false).exceptionOrNull()?.message.orEmpty()
        assertTrue(m, "firewall" in m)
    }

    private fun parse(s: String) = ArrayList<DavFileSystem.Found>().also { l -> DavFileSystem.parse(s.byteInputStream()) { l += it } }

    @Test fun answersOfOtherServers() {
        // Another prefix, a whole address, and a property the server does not know.
        val l = parse("""<?xml version="1.0"?><x:multistatus xmlns:x="DAV:"><x:response><x:href>https://h/d/%C3%9C%20%26%201+1.txt</x:href>
            <x:propstat><x:status>HTTP/1.1 404 Not Found</x:status><x:prop><x:getcontentlength>99</x:getcontentlength><x:resourcetype><x:collection/></x:resourcetype></x:prop></x:propstat>
            <x:propstat><x:prop><x:getcontentlength>7</x:getcontentlength><x:getlastmodified>Sun, 13 Sep 2020 12:26:40 GMT</x:getlastmodified></x:prop><x:status>HTTP/1.1 200 OK</x:status></x:propstat></x:response>
            <x:response><x:href>/d/sub/</x:href><x:propstat><x:prop><x:resourcetype><x:collection/></x:resourcetype></x:prop><x:status>HTTP/2 200</x:status></x:propstat></x:response>
            <x:response><x:href>/d/a%2Fb</x:href></x:response></x:multistatus>""")
        // The first propstat came with its status up front, which is allowed nowhere but seen in the wild.
        assertEquals("/d/Ü & 1+1.txt", l[0].path)
        assertEquals(1_600_000_000_000, l[0].modified)
        assertEquals("/d/sub", l[1].path); assertTrue(l[1].isDir)
        // A slash inside a name must not turn it into another file's path.
        assertEquals("a%2Fb", l[2].path.substringAfterLast('/'))
    }

    @Test fun documentTypesAreRefused() {
        val bomb = """<?xml version="1.0"?><!DOCTYPE m [<!ENTITY a "x"><!ENTITY f SYSTEM "file:///etc/hostname">]><multistatus xmlns="DAV:"><response><href>&f;</href></response></multistatus>"""
        assertTrue(runCatching { parse(bomb) }.isFailure)
    }

    @Test fun whatCouldNotBeSentIsKept() {
        val f = temp()
        val h = EditedCopy(3, f, { it.writeText("old") }) { throw IOException("gone") }
        h.write(0, "new".toByteArray(), 0, 3)
        val e = runCatching { h.close() }.exceptionOrNull()
        assertTrue(e is NotSaved)
        assertEquals("new", (e as NotSaved).copy.readText())
    }

    @Test fun ftpCommandsCanNotBeSmuggledIn() {
        assumeTrue(TestServers.available)
        val fs = FtpFileSystem(TestServers, temp)
        val home = fs.home("ftp").child("files")
        assertTrue(runCatching { fs.mkdir(home.child("a\r\nMKD b")) }.isFailure)
        assertTrue(fs.listAll(home).none { it.name == "b" })
        fs.forget("ftp")
    }

    /** Deleting a folder with a link in it must leave alone what the link points to. */
    @Test fun ftpLinksAreNotFollowed() {
        assumeTrue(TestServers.available)
        val fs = FtpFileSystem(TestServers, temp)
        TestServers.trust("ftps", fs::home)
        val docker = { c: String -> assertEquals(0, ProcessBuilder("docker", "exec", "-u", "tester", "fwx-test", "sh", "-c", c).redirectErrorStream(true).start().waitFor()) }
        for (id in listOf("ftp", "ftps")) {
            docker("cd ~/files; mkdir -p keep-$id del-$id; echo x > keep-$id/x; ln -sfn ../keep-$id del-$id/link; ln -sfn keep-$id top-$id")
            val files = fs.home(id).child("files")
            val link = fs.listAll(files.child("del-$id")).single()
            assertTrue("$id: $link", link.isLink && link.isDir)
            assertTrue(id, fs.stat(files.child("top-$id"))!!.isLink)
            assertTrue(id, !fs.stat(files.child("keep-$id"))!!.isLink)
            val o = Transfer(Vfs().register(Location.FTP, fs), object : Control {}).delete(listOf(files.child("del-$id"), files.child("top-$id")))
            assertEquals(emptyList<Any>(), o.failures)
            assertEquals(listOf("x"), fs.listAll(files.child("keep-$id")).map { it.name })
            docker("rm ~/files/keep-$id/x; rmdir ~/files/keep-$id")
            fs.forget(id)
        }
    }
}
