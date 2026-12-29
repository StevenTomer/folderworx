package org.folderworx

import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.folderworx.net.DriveFileSystem
import org.folderworx.net.GoogleAddresses
import org.folderworx.net.GoogleKey
import org.folderworx.net.GoogleSignIn
import org.folderworx.net.Secrets
import org.folderworx.net.Server
import org.folderworx.net.ServerDirectory
import org.folderworx.net.SignInNeeded
import org.folderworx.vfs.Location
import org.folderworx.vfs.listAll
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.Collections

class DriveTest {
    private val asked = Collections.synchronizedList(ArrayList<RecordedRequest>())
    private var token: (Map<String, String>) -> MockResponse = { json("""{"access_token":"good","expires_in":3600,"scope":"${GoogleSignIn.SCOPE}"}""") }
    private var files: (RecordedRequest) -> MockResponse = { json("{}") }
    private val google = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                asked += request
                if (request.url.encodedPath != "/token") return if (request.headers["Authorization"] == "Bearer good") files(request) else json("{}", 401)
                val form = "http://x/?${request.body!!.utf8()}".toHttpUrl()
                return token(form.queryParameterNames.associateWith { form.queryParameter(it)!! })
            }
        }
        start()
    }
    private val at = google.url("/").toString().let { GoogleAddresses("${it}login", "${it}token", "${it}drive") }
    private val key = GoogleKey("me.apps", "hush")
    private val server = Server("g", Location.GDRIVE, "a@b.c", "www.googleapis.com", 443, "a@b.c")
    private val fs = DriveFileSystem(object : ServerDirectory {
        override fun find(id: String) = server
        override fun secrets(server: Server) = Secrets("again", key.save())
    }, { File.createTempFile("fwx", null) }, at)
    private val mine = fs.home("g")

    @After fun stop() = google.close()

    private fun json(s: String, code: Int = 200) = MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(s).build()
    private fun file(id: String, name: String, mime: String = "text/plain", more: String = "") = """{"id":"$id","name":"$name","mimeType":"$mime","createdTime":"2020-01-0$id","modifiedTime":"2020-09-13T12:26:40.000Z"$more}"""
    private fun <T> failure(block: () -> T) = runCatching(block).exceptionOrNull()

    @Test fun keyFiles() {
        assertEquals(key, GoogleKey.parse(key.save()))
        assertTrue("Desktop app" in failure { GoogleKey.parse("""{"web":{"client_id":"a","client_secret":"b"}}""") }!!.message!!)
        for (bad in listOf("", "hello", "[]", "{}", """{"installed":{"client_id":"a"}}""")) assertTrue(bad, failure { GoogleKey.parse(bad) } is IOException)
    }

    @Test fun signsInThroughTheBrowser() {
        val http = OkHttpClient()
        GoogleSignIn(key, http, at).use { s ->
            val q = s.url.toHttpUrl()
            val back = q.queryParameter("redirect_uri")!!
            fun visit(p: String) = http.newCall(Request.Builder().url(back + p).build()).execute().use { it.code }
            assertEquals(404, visit("/favicon.ico"))
            // Whoever does not know our question can't answer it.
            assertEquals(404, visit("/?code=evil&state=guess"))
            assertEquals(200, visit("/?state=${q.queryParameter("state")}&code=4%2Fabc&scope=x"))
            val code = s.await()
            assertEquals("4/abc", code)
            token = { f ->
                assertEquals("authorization_code", f["grant_type"]); assertEquals("4/abc", f["code"]); assertEquals(back, f["redirect_uri"]); assertEquals("hush", f["client_secret"])
                val sum = java.security.MessageDigest.getInstance("SHA-256").digest(f["code_verifier"]!!.toByteArray())
                assertEquals(q.queryParameter("code_challenge"), java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(sum))
                json("""{"access_token":"good","refresh_token":"keep","expires_in":3600,"scope":"${GoogleSignIn.SCOPE}"}""")
            }
            assertEquals("keep", s.exchange(code).refresh)
        }
    }

    @Test fun signInCanFailOrBePasted() {
        GoogleSignIn(key, OkHttpClient(), at).use { s ->
            val state = s.url.toHttpUrl().queryParameter("state")
            assertFalse(s.offer("nonsense")); assertFalse(s.offer("http://127.0.0.1:1/?code=x&state=y"))
            assertTrue(s.offer(" http://127.0.0.1:1/?error=access_denied&state=$state "))
            assertTrue("not allowed" in failure { s.await() }!!.message!!)
            // The box for Drive was left empty.
            token = { json("""{"access_token":"good","refresh_token":"keep","scope":"openid"}""") }
            assertTrue("tick the box" in failure { s.exchange("x") }!!.message!!)
        }
        val s = GoogleSignIn(key, OkHttpClient(), at)
        s.close()
        assertTrue(failure { s.await() } is IOException)
    }

    @Test fun listsFoldersWithNamesThatWorkAsPaths() {
        files = { r ->
            assertEquals("'root' in parents and trashed = false", r.url.queryParameter("q"))
            if (r.url.queryParameter("pageToken") == null) json("""{"nextPageToken":"2","files":[${file("3", "a.txt")},${file("2", "AC/DC", "application/vnd.google-apps.folder")}]}""")
            else json("""{"files":[${file("1", "a.txt", more = ""","size":"5"""")},${file("4", "Letter", "application/vnd.google-apps.document")},${file("5", "Way", "application/vnd.google-apps.shortcut", ""","shortcutDetails":{"targetId":"9","targetMimeType":"application/vnd.google-apps.folder"}""")}]}""")
        }
        val l = fs.listAll(mine)
        // The oldest of two with the same name keeps it.
        assertEquals(listOf("a.txt", "AC∕DC", "a (2).txt", "Letter.docx", "Way"), l.map { it.name })
        assertEquals(5L, l[0].size); assertEquals(1_600_000_000_000, l[0].modified)
        assertTrue(l[1].isDir); assertTrue(l[4].isDir && l[4].isLink)
        files = { r -> assertEquals("'9' in parents and trashed = false", r.url.queryParameter("q")); json("""{"files":[]}""") }
        assertTrue(fs.listAll(mine.child("Way")).isEmpty())
        assertEquals(listOf("My Drive", "Shared with me"), fs.listAll(mine.parent!!).map { it.name })
    }

    @Test fun readsFilesAndDocuments() {
        files = { r ->
            val p = r.url.encodedPath
            when {
                p.endsWith("/files") -> json("""{"files":[${file("1", "a.txt", more = ""","size":"5"""")},${file("2", "Letter", "application/vnd.google-apps.document")},${file("3", "Form", "application/vnd.google-apps.form")}]}""")
                p.endsWith("/2/export") -> { assertTrue("wordprocessingml" in r.url.queryParameter("mimeType")!!); json("converted") }
                r.url.queryParameter("alt") == "media" -> { val from = r.headers["Range"]?.removePrefix("bytes=")?.removeSuffix("-")?.toInt() ?: 0; json("hello".substring(from), if (from > 0) 206 else 200) }
                p.endsWith("/1") -> json(file("1", "a.txt", more = ""","size":"5""""))
                else -> json(file("2", "Letter", "application/vnd.google-apps.document"))
            }
        }
        assertEquals("hello", fs.input(mine.child("a.txt")).use { it.readBytes().decodeToString() })
        val b = ByteArray(9)
        fs.open(mine.child("a.txt")).use { assertEquals(5L, it.size()); assertEquals(2, it.read(3, b, 0, 9)); assertEquals("lo", b.decodeToString(0, 2)) }
        fs.open(mine.child("Letter.docx")).use { assertEquals(9L, it.size()); assertEquals(9, it.read(0, b, 0, 9)); assertEquals("converted", b.decodeToString()) }
        assertTrue("Google’s own app" in failure { fs.input(mine.child("Form")) }!!.message!!)
        assertNull(fs.stat(mine.child("nowhere")))
    }

    @Test fun troubleIsExplained() {
        files = { json("""{"error":{"code":403,"message":"x","errors":[{"reason":"accessNotConfigured"}]}}""", 403) }
        assertTrue("Enable" in failure { fs.listAll(mine) }!!.message!!)
        // Too many questions at once: asked again a little later.
        var n = 0
        files = { if (n++ == 0) json("""{"error":{"errors":[{"reason":"userRateLimitExceeded"}]}}""", 403) else json("""{"files":[]}""") }
        assertTrue(fs.listAll(mine).isEmpty())
        // An outdated pass is renewed once; a withdrawn sign-in has to be asked for.
        files = { json("{}", 401) }
        assertTrue(failure { fs.listAll(mine) } is SignInNeeded)
        fs.forget("g")
        token = { json("""{"error":"invalid_grant"}""", 400) }
        assertTrue(failure { fs.listAll(mine) } is SignInNeeded)
    }
}
