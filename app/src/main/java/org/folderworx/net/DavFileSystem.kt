package org.folderworx.net

import okhttp3.Call
import okhttp3.Challenge
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import okio.Pipe
import okio.buffer
import org.folderworx.vfs.AccessException
import org.folderworx.vfs.EditedCopy
import org.folderworx.vfs.Entry
import org.folderworx.vfs.ExistsException
import org.folderworx.vfs.FileHandle
import org.folderworx.vfs.FileSystem
import org.folderworx.vfs.Location
import org.folderworx.vfs.NotFoundException
import org.folderworx.vfs.StreamHandle
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.ext.DefaultHandler2
import java.io.File
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import javax.xml.parsers.SAXParserFactory

/** WebDAV: Nextcloud, ownCloud, network drives and ordinary web servers. */
class DavFileSystem(private val servers: ServerDirectory, private val temp: () -> File) : FileSystem {
    private class Client(val server: Server, val http: OkHttpClient, val certificates: Certificates, val login: Login?) {
        /** Everything that may still be sending. Finished ones drop out by themselves. */
        val calls: MutableSet<Call> = Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))
    }

    private val base by lazy {
        OkHttpClient.Builder().connectTimeout(Duration.ofSeconds(10)).readTimeout(Duration.ofSeconds(60)).writeTimeout(Duration.ofSeconds(60))
            // A password must not follow wherever a server points.
            .followRedirects(false).followSslRedirects(false).build()
    }
    private val clients = ConcurrentHashMap<String, Client>()
    private val space = ConcurrentHashMap<String, Pair<Long, Long?>>()

    fun forget(id: String) {
        space.remove(id)
        val c = clients.remove(id) ?: return
        synchronized(c.calls) { c.calls.toList() }.forEach { it.cancel() }
        c.http.connectionPool.evictAll()
    }

    private fun client(id: String): Client {
        val server = servers.find(id) ?: throw ServerGone()
        clients[id]?.let { if (it.server == server) return it }
        val secrets = if (server.isGuest) null else servers.secrets(server) ?: throw PasswordNeeded(server, false)
        val certificates = Certificates(server)
        val login = secrets?.let { Login(server.user, it.password, server.encrypted) }
        val http = base.newBuilder().dispatcher(okhttp3.Dispatcher()).connectionPool(okhttp3.ConnectionPool(4, 30, TimeUnit.SECONDS))
            .apply { if (login != null) addInterceptor(login) }
            .sslSocketFactory(certificates.context().socketFactory, certificates).hostnameVerifier(certificates).build()
        return Client(server, http, certificates, login).also { clients[id] = it }
    }

    private fun url(server: Server, path: String, folder: Boolean): HttpUrl = try {
        HttpUrl.Builder().scheme(if (server.encrypted) "https" else "http").host(server.host).port(server.port).apply {
            path.split('/').filter { it.isNotEmpty() }.forEach { addPathSegment(it) }
            // Servers tell folders by the slash at the end, and some point elsewhere without it.
            if (folder && path != "/") addPathSegment("")
        }.build()
    } catch (e: IllegalArgumentException) {
        throw IOException("“${server.host}” is not a valid address.", e)
    }

    /** Sends one request. The answer is whatever the server says, except for what is the same for all requests. */
    private fun send(l: Location, folder: Boolean, build: Request.Builder.(Client) -> Unit): Response {
        val c = client(l.authority)
        val r = try {
            c.http.newCall(Request.Builder().url(url(c.server, l.path, folder)).header("User-Agent", "FolderWorX").apply { build(c) }.build()).also { c.calls += it }.execute()
        } catch (e: IOException) {
            throw c.certificates.question.takeIf { e is javax.net.ssl.SSLException } ?: failure(c.server, e)
        }
        if (r.code == 401) {
            r.close()
            clients.remove(l.authority, c)
            throw PasswordNeeded(c.server, true)
        }
        if (r.code in listOf(301, 302, 303, 307, 308)) {
            val to = r.header("Location")?.let { r.request.url.resolve(it) }
            r.close()
            if (to != null && !folder && to.host == r.request.url.host && to.port == r.request.url.port && to.encodedPath == r.request.url.encodedPath + "/") return send(l, true, build)
            if (to != null && to.isHttps && !c.server.encrypted) throw IOException("${c.server.name} only works with encryption. Edit the server, switch encryption on, and check the port.")
            throw IOException("${c.server.name} does not have WebDAV at this address${to?.let { ". It points to ${it.scheme}://${it.host}${it.encodedPath}" }.orEmpty()}.")
        }
        return r
    }

    private fun failure(server: Server, e: IOException): IOException = when (e) {
        is ConnectionQuestion -> e
        is javax.net.ssl.SSLException -> IOException("An encrypted connection to ${server.name} could not be made. ${e.message.orEmpty()}".trim(), e)
        is java.net.UnknownHostException, is java.net.ConnectException, is java.net.SocketTimeoutException, is java.net.NoRouteToHostException -> unreachable(server, e)
        else -> IOException("The connection to ${server.name} was lost.", e)
    }

    private fun problem(l: Location, code: Int): IOException = when (code) {
        403 -> AccessException("The server does not allow this for “${l.name.ifEmpty { "/" }}”.")
        404, 410 -> NotFoundException(l)
        413 -> IOException("“${l.name}” is too big for this server.")
        423 -> IOException("“${l.name}” is locked by somebody else at the moment.")
        507 -> IOException("The server is full.")
        405, 501 -> IOException("The server can’t do this with “${l.name.ifEmpty { "/" }}”. Check that its address leads to a WebDAV folder.")
        else -> IOException("The server could not do this with “${l.name.ifEmpty { "/" }}” (error $code).")
    }

    /** One thing the server knows about, by its path there. */
    internal class Found(val path: String, val isDir: Boolean, val size: Long, val modified: Long, val free: Long?)

    private fun ask(l: Location, depth: Int, folder: Boolean, props: String = "<resourcetype/><getcontentlength/><getlastmodified/>", each: (Found) -> Unit) {
        send(l, folder) {
            header("Depth", "$depth")
            method("PROPFIND", """<?xml version="1.0" encoding="utf-8"?><propfind xmlns="DAV:"><prop>$props</prop></propfind>""".toRequestBody(XML))
        }.use { r ->
            if (r.code != 207) throw if (r.isSuccessful) problem(l, 405) else problem(l, r.code)
            try {
                parse(r.body.byteStream(), each)
            } catch (e: SAXException) {
                throw IOException("The server’s answer could not be understood.", e)
            }
        }
    }

    /** The folder to start in: people know the name of their server, but rarely the path WebDAV has on it. */
    fun home(id: String): Location {
        val server = servers.find(id) ?: throw ServerGone()
        val user = server.user.trim()
        val places = listOfNotNull("/", if (user.isNotEmpty() && Location.isSafeName(user)) "/remote.php/dav/files/$user" else null, "/remote.php/webdav", "/nextcloud/remote.php/webdav", "/owncloud/remote.php/webdav", "/webdav", "/dav")
        var last: IOException? = null
        for (p in places) try {
            var ok = false
            ask(server.at(p), 0, true) { if (it.isDir) ok = true }
            if (ok) return server.at(p)
        } catch (e: ConnectionQuestion) {
            throw e
        } catch (e: IOException) {
            // No sense in trying the other places if nobody is there.
            if (e.cause != null) throw e
            last = last ?: e
        }
        throw IOException("No WebDAV folder was found on ${server.name}. Edit the server and enter the full address, as the server’s settings or help show it.", last)
    }

    override fun list(dir: Location, onBatch: (List<Entry>) -> Unit) {
        val batch = ArrayList<Entry>()
        var self: Found? = null
        var first: Found? = null
        ask(dir, 1, true) { f ->
            if (first == null) first = f
            if (f.path == dir.path) { self = f; return@ask }
            val name = f.path.substringAfterLast('/')
            if (!Location.isSafeName(name)) return@ask
            batch += entry(dir.child(name), f)
            if (batch.size >= 500) { onBatch(batch.toList()); batch.clear() }
        }
        val own = self ?: first
        if (own != null && own.path == dir.path && !own.isDir) throw IOException("“${dir.name}” is not a folder.")
        onBatch(batch)
    }

    private fun entry(l: Location, f: Found) = Entry(l, f.isDir, if (f.isDir) 0 else f.size, f.modified)

    override fun stat(location: Location): Entry? = try {
        var found: Entry? = null
        ask(location, 0, location.isRoot) { if (found == null) found = entry(location, it) }
        found
    } catch (_: NotFoundException) {
        null
    }

    private fun reading(l: Location, from: Long): InputStream {
        val r = send(l, false) {
            // Compressed on the way, the size would no longer be the file's.
            header("Accept-Encoding", "identity")
            if (from > 0) header("Range", "bytes=$from-")
        }
        if (!r.isSuccessful) { r.close(); throw problem(l, r.code) }
        val s = r.body.byteStream()
        // Some servers send everything no matter what was asked for.
        if (from > 0 && r.code != 206) try {
            val b = ByteArray(64 * 1024)
            var left = from
            while (left > 0) { val n = s.read(b, 0, minOf(left, b.size.toLong()).toInt()); if (n < 0) break; left -= n }
        } catch (e: IOException) {
            r.close()
            throw e
        }
        return object : FilterInputStream(s) {
            override fun read(b: ByteArray, off: Int, len: Int) = try { super.read(b, off, len) } catch (e: IOException) { throw IOException("The connection to the server was lost.", e) }
            override fun close() = r.close()
        }
    }

    override fun input(location: Location): InputStream = reading(location, 0)

    /** For when the size isn't known: collected here first, as many servers want to hear it at the start. */
    override fun output(location: Location): OutputStream {
        val f = temp()
        return object : FilterOutputStream(f.outputStream().buffered()) {
            private var closed = false
            override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
            override fun close() {
                if (closed) return
                closed = true
                try { out.close(); put(location, f) } finally { f.delete() }
            }
        }
    }

    private fun put(l: Location, f: File) {
        renew(l)
        send(l, false) { put(f.asRequestBody(BINARY)) }.use { if (!it.isSuccessful) throw problem(l, it.code) }
    }

    /** What is sent only once can't be repeated if the server finds the login outdated, so that is settled first. */
    private fun renew(l: Location) { if (client(l.authority).login?.isOneTime == true) runCatching { stat(l.parent!!) } }

    private class Stream(private val size: Long, val pipe: Pipe) : RequestBody() {
        @Volatile var started = false
        override fun contentType(): MediaType = BINARY
        override fun contentLength() = size
        // With an unknown login the server is asked before anything is sent, so a refusal costs nothing.
        override fun isOneShot() = true
        override fun writeTo(sink: BufferedSink) { started = true; sink.writeAll(pipe.source) }
    }

    override fun output(location: Location, size: Long): OutputStream {
        if (size < 0) return output(location)
        renew(location)
        val pipe = Pipe(1L shl 20)
        val done = CompletableFuture<Unit>()
        Thread({
            try {
                send(location, false) {
                    if (it.login?.isKnown == false) header("Expect", "100-continue")
                    put(Stream(size, pipe))
                }.use { if (!it.isSuccessful) throw problem(location, it.code) }
                done.complete(Unit)
            } catch (e: Throwable) {
                done.completeExceptionally(e as? IOException ?: IOException("“${location.name}” could not be sent.", e))
            } finally {
                // Wakes up whoever is still writing.
                pipe.cancel()
            }
        }, "dav put").apply { isDaemon = true }.start()
        fun finish() {
            try { done.get(5, TimeUnit.MINUTES) } catch (e: ExecutionException) { throw e.cause!! } catch (e: java.util.concurrent.TimeoutException) { throw IOException("The server did not answer.", e) }
        }
        val sink = pipe.sink.buffer()
        return object : OutputStream() {
            private var closed = false
            private var sent = 0L
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
            override fun write(b: ByteArray, off: Int, len: Int) {
                try { sink.write(b, off, len); sink.emitCompleteSegments(); sent += len } catch (e: IOException) {
                    closed = true
                    // The reason is on the other side.
                    finish()
                    throw e
                }
            }
            override fun close() {
                if (closed) return
                closed = true
                // Fewer bytes than promised: break it off, so that the server doesn't keep half a file.
                if (sent != size) { pipe.cancel(); runCatching { finish() }; throw IOException("“${location.name}” changed while it was being copied.") }
                try { sink.close() } catch (_: IOException) { /* finish() knows why */ }
                finish()
            }
        }
    }

    override fun open(location: Location, write: Boolean): FileHandle {
        val e = stat(location) ?: throw NotFoundException(location)
        if (e.isDir) throw IOException("“${location.name}” is a folder.")
        if (!write && e.size >= 0) return StreamHandle(e.size) { reading(location, it) }
        // Sent under its own name: servers like Nextcloud then keep the old version and who it is shared with.
        return EditedCopy(e.size, temp(), { f -> input(location).use { i -> f.outputStream().use { i.copyTo(it) } } }) { f -> put(location, f) }
    }

    override fun mkdir(location: Location) = send(location, true) { method("MKCOL", null) }.use {
        if (it.code == 405) throw ExistsException(location)
        if (it.code == 409) throw NotFoundException(location.parent!!)
        if (!it.isSuccessful) throw problem(location, it.code)
    }

    private fun shift(verb: String, from: Location, to: Location): Int {
        val isDir = (stat(from) ?: throw NotFoundException(from)).isDir
        return send(from, isDir) { c ->
            header("Destination", url(c.server, to.path, isDir).toString())
            header("Overwrite", "F")
            method(verb, null)
        }.use { if (it.code == 207) 500 else it.code }
    }

    override fun rename(from: Location, to: Location) {
        if (from.authority != to.authority) throw IOException("These are on different servers.")
        when (val code = shift("MOVE", from, to)) {
            in 200..299 -> Unit
            412 -> throw ExistsException(to)
            409 -> throw NotFoundException(to.parent!!)
            else -> throw problem(from, code)
        }
    }

    override fun copyWithin(from: Location, to: Location) = shift("COPY", from, to) in 200..299

    override fun delete(location: Location, isDir: Boolean) {
        // The server would delete a full folder without a word.
        if (isDir) ask(location, 1, true) { if (it.path != location.path) throw IOException("The folder “${location.name}” is not empty.") }
        send(location, isDir) { delete() }.use { if (!it.isSuccessful || it.code == 207) throw problem(location, if (it.code == 207) 500 else it.code) }
    }

    /** Nextcloud and ownCloud can do this; elsewhere the date of a file is when it arrived. */
    override fun setModified(location: Location, time: Long) {
        if (!keepsTimes(location)) return
        val body = """<?xml version="1.0" encoding="utf-8"?><propertyupdate xmlns="DAV:"><set><prop><lastmodified>${time / 1000}</lastmodified></prop></set></propertyupdate>"""
        send(location, false) { method("PROPPATCH", body.toRequestBody(XML)) }.close()
    }

    override fun keepsTimes(location: Location) = "/remote.php/" in location.path + "/"

    override fun freeSpace(location: Location): Long? {
        // Asked for every file of a copy, but it takes a trip to the server.
        space[location.authority]?.let { (at, free) -> if (System.nanoTime() - at < TimeUnit.SECONDS.toNanos(15)) return free }
        var free: Long? = null
        try { ask(location, 0, true, "<quota-available-bytes/>") { free = free ?: it.free } } catch (e: ConnectionQuestion) { throw e } catch (_: IOException) { }
        // Negative numbers mean "no limit" or "no idea".
        return free?.takeIf { it >= 0 }.also { space[location.authority] = System.nanoTime() to it }
    }

    /**
     * Answers the server's demand for a login. The password itself is only sent if the server knows no
     * better way, and without encryption only once it has asked.
     */
    private class Login(private val user: String, private val password: String, encrypted: Boolean) : Interceptor {
        @Volatile private var challenge: Challenge? = null
        @Volatile private var basic = encrypted
        private var count = 0
        val isOneTime get() = challenge != null
        val isKnown get() = basic || challenge != null

        override fun intercept(chain: Interceptor.Chain): Response {
            val r = chain.proceed(signed(chain.request()))
            if (r.code != 401) return r
            val offers = r.challenges()
            val digest = offers.filter { it.scheme.equals("Digest", true) && hash(it) != null }.maxByOrNull { if (hash(it) == "SHA-256") 1 else 0 }
            val before = challenge
            when {
                digest != null -> {
                    // The same question again means that the answer was wrong, unless it had only expired.
                    if (before != null && !digest.authParams["stale"].equals("true", true) && r.request.header(HEADER)?.startsWith("Digest") == true) return r
                    synchronized(this) { challenge = digest; count = 0 }
                }
                offers.any { it.scheme.equals("Basic", true) } && r.request.header(HEADER) == null -> basic = true
                else -> return r
            }
            val body = chain.request().body
            if (body is Stream && body.started) return r
            r.close()
            return chain.proceed(signed(chain.request()))
        }

        private fun signed(r: Request): Request {
            val c = challenge
            val value = if (c != null) answer(c, r) else if (basic) Credentials.basic(user, password, Charsets.UTF_8) else return r
            return r.newBuilder().header(HEADER, value).build()
        }

        private fun hash(c: Challenge): String? = when (c.authParams["algorithm"]?.uppercase()) { null, "MD5" -> "MD5"; "SHA-256" -> "SHA-256"; else -> null }

        private fun answer(c: Challenge, r: Request): String {
            val how = hash(c)!!
            fun h(s: String) = MessageDigest.getInstance(how).digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
            val p = c.authParams
            val realm = p["realm"].orEmpty()
            val nonce = p["nonce"].orEmpty()
            val uri = r.url.encodedPath
            val one = h("$user:$realm:$password")
            val two = h("${r.method}:$uri")
            val qop = p["qop"]?.split(',')?.any { it.trim().equals("auth", true) } == true
            val nc = "%08x".format(synchronized(this) { ++count })
            val own = ByteArray(8).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
            fun q(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
            return buildString {
                append("Digest username=${q(user)}, realm=${q(realm)}, nonce=${q(nonce)}, uri=${q(uri)}, algorithm=${how}")
                if (qop) append(", qop=auth, nc=$nc, cnonce=${q(own)}, response=${q(h("$one:$nonce:$nc:$own:auth:$two"))}")
                else append(", response=${q(h("$one:$nonce:$two"))}")
                p["opaque"]?.let { append(", opaque=${q(it)}") }
            }
        }

        private companion object { const val HEADER = "Authorization" }
    }

    internal companion object {
        private val XML = "application/xml; charset=utf-8".toMediaType()
        private val BINARY = "application/octet-stream".toMediaType()

        /** Reads a "multistatus" answer as it arrives, since a big folder's is long. */
        fun parse(s: InputStream, each: (Found) -> Unit) {
            val handler = object : DefaultHandler2() {
                private val text = StringBuilder()
                private var href = ""
                private var ok = true
                private var isDir = false
                private var size: Long? = null
                private var modified: Long? = null
                private var free: Long? = null
                // What is in one "propstat" counts only if its status, which comes last, is good.
                private var d = false; private var z: Long? = null; private var m: Long? = null; private var f: Long? = null

                override fun startElement(uri: String, name: String, q: String, a: Attributes) {
                    text.clear()
                    if (uri != "DAV:") return
                    when (name) {
                        "response" -> { href = ""; isDir = false; size = null; modified = null; free = null }
                        "propstat" -> { ok = true; d = false; z = null; m = null; f = null }
                        "collection" -> d = true
                    }
                }

                override fun characters(c: CharArray, at: Int, n: Int) { text.appendRange(c, at, at + n) }

                override fun endElement(uri: String, name: String, q: String) {
                    if (uri != "DAV:") return
                    val t = text.toString().trim()
                    when (name) {
                        "href" -> if (href.isEmpty()) href = t
                        "getcontentlength" -> z = t.toLongOrNull()
                        "getlastmodified" -> m = runCatching { ZonedDateTime.parse(t, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }.getOrNull()
                        "quota-available-bytes" -> f = t.toLongOrNull()
                        "status" -> ok = t.split(' ').getOrNull(1)?.startsWith("2") ?: true
                        "propstat" -> if (ok) { isDir = isDir || d; size = size ?: z; modified = modified ?: m; free = free ?: f }
                        "response" -> if (href.isNotEmpty()) each(Found(path(href), isDir, size ?: -1, modified ?: 0, free))
                    }
                }

                // Nothing here needs a document type, and they can be used to do harm.
                override fun startDTD(name: String?, publicId: String?, systemId: String?) = throw SAXException("Unexpected document type")
                override fun resolveEntity(publicId: String?, systemId: String?) = InputSource(java.io.StringReader(""))
                override fun resolveEntity(name: String?, publicId: String?, base: String?, systemId: String?) = InputSource(java.io.StringReader(""))
            }
            val reader = SAXParserFactory.newInstance().apply { isNamespaceAware = true }.newSAXParser().xmlReader
            reader.contentHandler = handler
            reader.errorHandler = handler
            reader.entityResolver = handler
            runCatching { reader.setProperty("http://xml.org/sax/properties/lexical-handler", handler) }
            reader.parse(InputSource(s))
        }

        /** Servers answer with a whole address or only its path, with special characters as %20 and the like. */
        private fun path(href: String): String {
            val raw = if ("://" in href) "/" + href.substringAfter("://").substringAfter('/', "") else href
            return "/" + raw.split('/').filter { it.isNotEmpty() }.joinToString("/") { p -> Address.unescape(p).let { if ('/' in it) p else it } }
        }
    }
}
