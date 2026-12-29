package org.folderworx.net

import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.folderworx.vfs.AccessException
import org.folderworx.vfs.EditedCopy
import org.folderworx.vfs.Entry
import org.folderworx.vfs.FileHandle
import org.folderworx.vfs.FileSystem
import org.folderworx.vfs.Location
import org.folderworx.vfs.NotFoundException
import org.folderworx.vfs.StreamHandle
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.time.Duration
import java.time.Instant
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

/**
 * Google Drive. It knows files by number and not by path: several in one folder can have the same name,
 * and names can contain a slash. So the paths used here are made up from what the folders list.
 */
class DriveFileSystem(private val servers: ServerDirectory, private val temp: () -> File, private val at: GoogleAddresses = GoogleAddresses()) : FileSystem {
    override val writable get() = false

    /** What a path stands for. For a shortcut, [id] and [mime] are those of what it leads to. */
    private class Node(val id: String, val mime: String, val size: Long, val modified: Long, val isLink: Boolean) {
        val isDir get() = mime == FOLDER
    }

    private class Account(val server: Server, val key: GoogleKey, val refresh: String) {
        val nodes = ConcurrentHashMap<String, Node>()
        val calls: MutableSet<Call> = Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))
        @Volatile var access: String? = null
        @Volatile var until = 0L
    }

    val http: OkHttpClient by lazy {
        OkHttpClient.Builder().connectTimeout(Duration.ofSeconds(10)).readTimeout(Duration.ofSeconds(60)).writeTimeout(Duration.ofSeconds(60))
            .followRedirects(false).followSslRedirects(false).build()
    }
    private val accounts = ConcurrentHashMap<String, Account>()

    fun forget(id: String) {
        val a = accounts.remove(id) ?: return
        synchronized(a.calls) { a.calls.toList() }.forEach { it.cancel() }
    }

    fun home(id: String) = Location(Location.GDRIVE, id, MINE)

    private fun account(id: String): Account {
        val server = servers.find(id) ?: throw ServerGone()
        accounts[id]?.let { if (it.server == server) return it }
        val s = servers.secrets(server)?.takeIf { it.password.isNotEmpty() && it.privateKey.isNotEmpty() } ?: throw SignInNeeded(server, "${server.name} needs you to sign in.")
        return Account(server, GoogleKey.parse(s.privateKey), s.password).also { accounts[id] = it }
    }

    private fun access(a: Account): String = synchronized(a) {
        a.access?.takeIf { System.nanoTime() < a.until } ?: try {
            val t = GoogleSignIn.refresh(http, at, a.key, a.refresh)
            a.until = System.nanoTime() + (t.seconds - 60).coerceAtLeast(30) * 1_000_000_000
            t.access.also { a.access = it }
        } catch (e: GoogleRefused) {
            throw if (e.reason in listOf("invalid_grant", "invalid_client", "unauthorized_client", "deleted_client", "scope")) SignInNeeded(a.server, e.message!!) else e
        } catch (e: IOException) {
            throw failure(e)
        }
    }

    private fun failure(e: IOException) = when (e) {
        is java.net.UnknownHostException, is java.net.ConnectException, is java.net.NoRouteToHostException -> IOException("Google can’t be reached. Is this device online?", e)
        is java.net.SocketTimeoutException -> IOException("Google did not answer.", e)
        else -> IOException("The connection to Google was lost.", e)
    }

    /** Asks for something and returns the answer if it is a good one. The caller closes it. */
    private fun send(l: Location, url: HttpUrl, build: Request.Builder.() -> Unit = {}): Response {
        val a = account(l.authority)
        var wait = 500L
        repeat(5) { turn ->
            val r = try {
                http.newCall(Request.Builder().url(url).header("Authorization", "Bearer ${access(a)}").apply(build).build()).also { a.calls += it }.execute()
            } catch (e: IOException) {
                throw if (e is ConnectionQuestion || e is GoogleRefused || e.cause is IOException) e else failure(e)
            }
            if (r.isSuccessful) return r
            val (reason, text) = r.use { why(it) }
            when {
                r.code == 401 && turn == 0 -> a.access = null
                r.code == 401 -> throw SignInNeeded(a.server, "Google no longer accepts the sign-in.")
                turn < 4 && (r.code == 429 || r.code >= 500 || reason == "rateLimitExceeded" || reason == "userRateLimitExceeded") -> { Thread.sleep(wait); wait *= 2 }
                else -> throw problem(l, r.code, reason, text)
            }
        }
        throw IOException("Google is too busy at the moment. Try again later.")
    }

    private fun why(r: Response): Pair<String, String> = try {
        val e = JSONObject(r.body.string()).getJSONObject("error")
        e.optJSONArray("errors")?.optJSONObject(0)?.optString("reason").orEmpty() to e.optString("message")
    } catch (_: JSONException) { "" to "" } catch (_: IOException) { "" to "" }

    private fun problem(l: Location, code: Int, reason: String, text: String): IOException = when {
        reason == "accessNotConfigured" -> IOException("Google Drive is not turned on for your key yet. Open Google’s page “Google Drive API”, choose your project and tap “Enable”. It can take a few minutes to work.")
        reason == "exportSizeLimitExceeded" -> IOException("“${l.name}” is too big for Google to convert. Open it in Google’s own app.")
        reason == "cannotDownloadAbusiveFile" -> AccessException("Google considers “${l.name}” harmful and does not hand it out.")
        reason == "dailyLimitExceeded" || reason == "downloadQuotaExceeded" -> IOException("Google’s limit for today has been reached.")
        code == 404 -> NotFoundException(l)
        code == 403 -> AccessException("Google does not allow this for “${l.name}”. $text".trim())
        else -> IOException("Google could not do this with “${l.name}” (error $code). $text".trim())
    }

    private fun ask(l: Location, url: HttpUrl): JSONObject = send(l, url).use {
        try { JSONObject(it.body.string()) } catch (e: JSONException) { throw IOException("Google’s answer could not be understood.", e) } catch (e: IOException) { throw failure(e) }
    }

    private fun url(path: String, vararg query: Pair<String, String>) = "${at.drive}/$path".toHttpUrl().newBuilder().apply { query.forEach { (k, v) -> addQueryParameter(k, v) } }.build()

    /** The e-mail address of whoever just signed in. */
    fun owner(access: String): String {
        val r = try { http.newCall(Request.Builder().url(url("about", "fields" to "user(emailAddress)")).header("Authorization", "Bearer $access").build()).execute() } catch (e: IOException) { throw failure(e) }
        return r.use {
            if (!it.isSuccessful) { val (reason, text) = why(it); throw problem(Location(Location.GDRIVE, "", "/Google Drive"), it.code, reason, text) }
            JSONObject(it.body.string()).getJSONObject("user").getString("emailAddress")
        }
    }

    private fun node(l: Location): Node = when (l.path) {
        "/", SHARED -> Node("", FOLDER, 0, 0, false)
        MINE -> Node("root", FOLDER, 0, 0, false)
        else -> account(l.authority).nodes.let { nodes ->
            nodes[l.path] ?: run { read(l.parent!!); nodes[l.path] } ?: throw NotFoundException(l)
        }
    }

    private fun entry(l: Location, n: Node) = Entry(l, n.isDir, if (n.isDir) 0 else n.size, n.modified, n.isLink)

    private fun node(o: JSONObject): Node {
        val to = o.optJSONObject("shortcutDetails")
        val time = runCatching { Instant.parse(o.getString("modifiedTime")).toEpochMilli() }.getOrDefault(0)
        return Node(to?.optString("targetId") ?: o.getString("id"), to?.optString("targetMimeType") ?: o.getString("mimeType"), if (to != null) -1 else o.optString("size").toLongOrNull() ?: -1, time, to != null)
    }

    /** Reads a whole folder, and remembers which file is behind each name. */
    private fun read(dir: Location): List<Entry> {
        if (dir.isRoot) return listOf(MINE, SHARED).map { Entry(dir.copy(path = it), true) }
        val d = node(dir)
        if (!d.isDir) throw IOException("“${dir.name}” is not a folder.")
        val found = ArrayList<JSONObject>()
        var next: String? = null
        do {
            val query = if (dir.path == SHARED) "sharedWithMe = true and trashed = false" else "'${d.id}' in parents and trashed = false"
            val more = next?.let { arrayOf("pageToken" to it) }.orEmpty()
            val o = ask(dir, url("files", "q" to query, "pageSize" to "1000", "fields" to "nextPageToken,files($FIELDS)", "supportsAllDrives" to "true", "includeItemsFromAllDrives" to "true", *more))
            val files = o.optJSONArray("files")
            for (i in 0 until (files?.length() ?: 0)) found += files!!.getJSONObject(i)
            next = o.optString("nextPageToken").ifEmpty { null }
        } while (next != null)
        val nodes = account(dir.authority).nodes
        // What is gone, or has another name now, must not be found under the old one.
        nodes.keys.removeAll { it.substringBeforeLast('/') == dir.path }
        // The oldest keeps the plain name, so that names stay the same when others come and go.
        val taken = HashSet<String>()
        return found.sortedWith(compareBy({ it.optString("createdTime") }, { it.getString("id") })).map { o ->
            val n = node(o)
            val plain = fileName(o.getString("name"), n.mime)
            val name = if (taken.add(plain)) plain else generateSequence(2) { it + 1 }.map { numbered(plain, it, n.isDir) }.first { taken.add(it) }
            val l = dir.child(name)
            nodes[l.path] = n
            entry(l, n)
        }
    }

    override fun list(dir: Location, onBatch: (List<Entry>) -> Unit) = onBatch(read(dir))

    override fun stat(location: Location): Entry? = try {
        val n = node(location)
        // A name that is remembered may stand for something that is gone by now.
        if (n.id.isEmpty() || n.id == "root") entry(location, n) else {
            val o = ask(location, url("files/${n.id}", "fields" to "$FIELDS,trashed", "supportsAllDrives" to "true"))
            if (o.optBoolean("trashed")) { account(location.authority).nodes.remove(location.path); null } else node(o).let { entry(location, Node(it.id, it.mime, it.size, it.modified, n.isLink)) }
        }
    } catch (_: NotFoundException) {
        servers.find(location.authority)?.let { accounts[location.authority]?.nodes?.remove(location.path) }
        null
    }

    private fun reading(l: Location, from: Long): InputStream {
        val n = node(l)
        if (n.isDir) throw IOException("“${l.name}” is a folder.")
        val r = if (n.mime.startsWith(GOOGLE)) {
            val to = EXPORTS[n.mime] ?: throw IOException("“${l.name}” can only be opened in Google’s own app.")
            send(l, url("files/${n.id}/export", "mimeType" to to.mime))
        } else send(l, url("files/${n.id}", "alt" to "media", "supportsAllDrives" to "true")) {
            header("Accept-Encoding", "identity")
            if (from > 0) header("Range", "bytes=$from-")
        }
        if (from > 0 && r.code != 206) { r.close(); throw IOException("Google can’t send only a part of “${l.name}”.") }
        return object : FilterInputStream(r.body.byteStream()) {
            override fun read(b: ByteArray, off: Int, len: Int) = try { super.read(b, off, len) } catch (e: IOException) { throw failure(e) }
            override fun close() = r.close()
        }
    }

    override fun input(location: Location): InputStream = reading(location, 0)

    override fun open(location: Location, write: Boolean): FileHandle {
        if (write) readOnly()
        val e = stat(location) ?: throw NotFoundException(location)
        if (e.isDir) throw IOException("“${location.name}” is a folder.")
        if (e.size >= 0) return StreamHandle(e.size) { reading(location, it) }
        // Google converts its own documents on the way, so their size is only known afterwards.
        val f = temp()
        try { input(location).use { i -> f.outputStream().use { i.copyTo(it) } } } catch (x: Exception) { f.delete(); throw x }
        return EditedCopy(f.length(), f, {}) {}
    }

    private fun readOnly(): Nothing = throw AccessException("This test version can only read from Google Drive.")
    override fun output(location: Location): OutputStream = readOnly()
    override fun mkdir(location: Location) = readOnly()
    override fun rename(from: Location, to: Location) = readOnly()
    override fun delete(location: Location, isDir: Boolean) = readOnly()
    override fun setModified(location: Location, time: Long) = readOnly()

    private class Export(val mime: String, val extension: String)

    internal companion object {
        const val MINE = "/My Drive"
        const val SHARED = "/Shared with me"
        private const val GOOGLE = "application/vnd.google-apps."
        private const val FOLDER = GOOGLE + "folder"
        private const val FIELDS = "id,name,mimeType,size,modifiedTime,createdTime,shortcutDetails(targetId,targetMimeType)"
        private const val OFFICE = "application/vnd.openxmlformats-officedocument."
        private val EXPORTS = mapOf(
            GOOGLE + "document" to Export(OFFICE + "wordprocessingml.document", "docx"),
            GOOGLE + "spreadsheet" to Export(OFFICE + "spreadsheetml.sheet", "xlsx"),
            GOOGLE + "presentation" to Export(OFFICE + "presentationml.presentation", "pptx"),
            GOOGLE + "drawing" to Export("application/pdf", "pdf"),
        )

        /** A name that works in a path, with the ending of what Google turns its own documents into. */
        fun fileName(name: String, mime: String): String {
            val safe = name.replace('/', '∕').replace("\u0000", "").ifEmpty { "Untitled" }.let { if (it == "." || it == "..") "_$it" else it }
            val e = EXPORTS[mime]?.extension ?: return safe
            return if (safe.endsWith(".$e", ignoreCase = true)) safe else "$safe.$e"
        }

        private fun numbered(name: String, n: Int, isDir: Boolean): String {
            val dot = if (isDir) -1 else name.lastIndexOf('.')
            return if (dot > 0) "${name.substring(0, dot)} ($n)${name.substring(dot)}" else "$name ($n)"
        }
    }
}
