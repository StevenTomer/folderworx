package org.folderworx.net

import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.folderworx.ops.Transfer
import org.folderworx.vfs.AccessException
import org.folderworx.vfs.EditedCopy
import org.folderworx.vfs.Entry
import org.folderworx.vfs.ExistsException
import org.folderworx.vfs.FileHandle
import org.folderworx.vfs.FileSystem
import org.folderworx.vfs.Location
import org.folderworx.vfs.NotFoundException
import org.folderworx.vfs.StreamHandle
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.FilterInputStream
import java.io.FilterOutputStream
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
    override val ownTrash get() = "Google Drive’s trash"

    /** What a path stands for. For a shortcut, [id] and [mime] are those of what it leads to, and [self] is its own. */
    private class Node(val id: String, val mime: String, val size: Long, val modified: Long, val self: String = id) {
        val isLink get() = self != id
        val isDir get() = mime == FOLDER
    }

    /** [node] is null when it was deleted. */
    private class Recent(val path: String, val node: Node?) {
        val at: Long = System.nanoTime()
        val isOld get() = System.nanoTime() - at > 60_000_000_000
    }

    private class Account(val server: Server, val key: GoogleKey, val refresh: String) {
        val nodes = ConcurrentHashMap<String, Node>()
        /** When each folder was last read, or made. */
        val known = ConcurrentHashMap<String, Long>()
        /** What was changed from here, by [Node.self]. Google's lists can take a moment to show it. */
        val recent = ConcurrentHashMap<String, Recent>()
        @Volatile var root: String? = null
        @Volatile var space: Pair<Long, Long?>? = null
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
    private fun send(l: Location, url: HttpUrl, once: Boolean = false, build: Request.Builder.() -> Unit = {}): Response {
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
                r.code == 401 && turn == 0 && !once -> a.access = null
                r.code == 401 -> throw SignInNeeded(a.server, "Google no longer accepts the sign-in.")
                turn < 4 && !once && (r.code == 429 || r.code >= 500 && r.request.method != "POST" || reason == "rateLimitExceeded" || reason == "userRateLimitExceeded") -> { Thread.sleep(wait); wait *= 2 }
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

    private fun ask(l: Location, url: HttpUrl, build: Request.Builder.() -> Unit = {}): JSONObject = send(l, url, build = build).use(::json)

    private fun json(r: Response): JSONObject = r.let {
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

    private fun find(l: Location): Node? = when (l.path) {
        "/", SHARED -> Node("", FOLDER, 0, 0)
        MINE -> Node("root", FOLDER, 0, 0)
        else -> {
            val a = account(l.authority)
            a.nodes[l.path] ?: run {
                val dir = l.parent!!
                // Copying many files asks about many names that aren't there yet.
                if (a.known[dir.path]?.let { System.nanoTime() - it < 30_000_000_000 } != true) read(dir)
                a.nodes[l.path]
            }
        }
    }

    private fun node(l: Location): Node = find(l) ?: throw NotFoundException(l)

    private fun entry(l: Location, n: Node) = Entry(l, n.isDir, if (n.isDir) 0 else n.size, n.modified, n.isLink)

    private fun node(o: JSONObject): Node {
        val to = o.optJSONObject("shortcutDetails")
        val time = runCatching { Instant.parse(o.getString("modifiedTime")).toEpochMilli() }.getOrDefault(0)
        val id = o.getString("id")
        return if (to != null) Node(to.optString("targetId"), to.optString("targetMimeType"), -1, time, id) else Node(id, o.getString("mimeType"), o.optString("size").toLongOrNull() ?: -1, time)
    }

    private fun below(path: String, dir: String) = path.startsWith("$dir/")

    /** Forgets a path and all below it. */
    private fun drop(a: Account, path: String) {
        a.nodes.keys.removeAll { it == path || below(it, path) }
        a.known.keys.removeAll { it == path || below(it, path) }
    }

    private fun remember(l: Location, n: Node) = account(l.authority).let { it.nodes[l.path] = n; it.recent[n.self] = Recent(l.path, n) }

    /** Reads a whole folder, and remembers which file is behind each name. */
    private fun read(dir: Location): List<Entry> {
        if (dir.isRoot) return listOf(MINE, SHARED).map { Entry(dir.copy(path = it), true) }
        val d = node(dir)
        if (!d.isDir) throw IOException("“${dir.name}” is not a folder.")
        val a = account(dir.authority)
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
        a.recent.values.removeAll { it.isOld }
        val fresh = LinkedHashMap<String, Node>()
        a.recent.values.forEach { r -> if (r.node != null && r.path.substringBeforeLast('/') == dir.path) fresh[r.path] = r.node }
        // The oldest keeps the plain name, so that names stay the same when others come and go.
        for (o in found.filter { !a.recent.containsKey(it.getString("id")) }.sortedWith(compareBy({ it.optString("createdTime") }, { it.getString("id") }))) {
            val n = node(o)
            val plain = fileName(o.getString("name"), n.mime)
            val path = (sequenceOf(plain) + generateSequence(2) { it + 1 }.map { Transfer.numbered(plain, it, n.isDir) }).map { dir.child(it).path }.first { it !in fresh }
            fresh[path] = n
        }
        // What is gone, or has another name now, must not be found under the old one.
        a.nodes.entries.filter { it.key.substringBeforeLast('/') == dir.path && fresh[it.key]?.id != it.value.id }.forEach { drop(a, it.key) }
        a.nodes.putAll(fresh)
        a.known[dir.path] = System.nanoTime()
        return fresh.map { (path, n) -> entry(dir.copy(path = path), n) }
    }

    override fun list(dir: Location, onBatch: (List<Entry>) -> Unit) = onBatch(read(dir))

    override fun stat(location: Location): Entry? = try {
        find(location)?.let { n ->
            val a = account(location.authority)
            if (n.id.isEmpty() || n.id == "root" || a.recent[n.self]?.isOld == false) return entry(location, n)
            // A name that is remembered may stand for something that is gone by now.
            val now = try { ask(location, url("files/${n.id}", "fields" to "$FIELDS,trashed", "supportsAllDrives" to "true")).takeIf { !it.optBoolean("trashed") } } catch (_: NotFoundException) { null }
            if (now != null) return node(now).let { entry(location, Node(it.id, it.mime, it.size, it.modified, n.self)) }
            // Perhaps another one has taken its place.
            drop(a, location.path)
            a.known.remove(location.parent!!.path)
            find(location)?.let { entry(location, it) }
        }
    } catch (_: NotFoundException) {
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
        val e = stat(location) ?: throw NotFoundException(location)
        if (e.isDir) throw IOException("“${location.name}” is a folder.")
        if (write) {
            changeable(location, node(location))
            return EditedCopy(e.size, temp(), { f -> input(location).use { i -> f.outputStream().use { i.copyTo(it) } } }) { f -> put(location, f) }
        }
        if (e.size >= 0) return StreamHandle(e.size) { reading(location, it) }
        // Google converts its own documents on the way, so their size is only known afterwards.
        val f = temp()
        try { input(location).use { i -> f.outputStream().use { i.copyTo(it) } } } catch (x: Exception) { f.delete(); throw x }
        return EditedCopy(f.length(), f, {}) {}
    }

    override fun canChange(location: Location) = find(location)?.let { !it.isDir && !it.mime.startsWith(GOOGLE) } != false

    private fun changeable(l: Location, n: Node) {
        if (n.isDir) throw IOException("“${l.name}” is a folder.")
        if (n.mime.startsWith(GOOGLE)) throw AccessException("“${l.name}” is one of Google’s own documents, which can only be changed in Google’s apps.")
    }

    /** The folder something is to be put into. */
    private fun into(l: Location): Node {
        val dir = l.parent
        if (dir == null || dir.isRoot || dir.path == SHARED) throw AccessException("Nothing can be stored here. Choose a folder in “My Drive”.")
        return node(dir).also { if (!it.isDir) throw IOException("“${dir.name}” is not a folder.") }
    }

    private fun own(l: Location): Node = if (l.isRoot || l.parent!!.isRoot) throw AccessException("“${l.name}” belongs to Google Drive itself and can’t be changed.") else node(l)

    private fun put(l: Location, f: File) = output(l, f.length()).use { o -> f.inputStream().use { it.copyTo(o) } }

    /** For when the size isn't known: collected here first. */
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

    /** An existing file gets new contents, and so stays shared and keeps its older versions. Google only takes over complete ones. */
    override fun output(location: Location, size: Long): OutputStream {
        if (size < 0) return output(location)
        val dir = if (location.parent?.path == SHARED && find(location) != null) null else into(location)
        val old = find(location)?.also { changeable(location, it) }
        val type = type(location.name)
        val about = if (old != null) JSONObject() else JSONObject().put("name", realName(location.name, "")).put("parents", JSONArray(listOf(dir!!.id))).put("mimeType", type)
        val start = "${at.upload}/files${if (old != null) "/${old.id}" else ""}".toHttpUrl().newBuilder()
            .addQueryParameter("uploadType", "resumable").addQueryParameter("supportsAllDrives", "true").addQueryParameter("fields", FIELDS).build()
        val session = send(location, start) {
            header("X-Upload-Content-Type", type).header("X-Upload-Content-Length", "$size")
            method(if (old != null) "PATCH" else "POST", about.body())
        }.use { it.header("Location")?.toHttpUrlOrNull() } ?: throw IOException("Google did not say where to send “${location.name}”.")
        return upload(location.name, size, type.toMediaType()) { body ->
            val n = send(location, session, once = true) { put(body) }.use { node(json(it)) }
            remember(location, Node(n.id, n.mime, n.size, n.modified, old?.self ?: n.id))
        }
    }

    private fun JSONObject.body() = toString().toRequestBody(JSON)

    private fun change(l: Location, id: String, what: JSONObject, vararg query: Pair<String, String>) =
        node(ask(l, url("files/$id", "fields" to FIELDS, "supportsAllDrives" to "true", *query)) { patch(what.body()) })

    override fun mkdir(location: Location) {
        val dir = into(location)
        if (find(location) != null) throw ExistsException(location)
        val about = JSONObject().put("name", realName(location.name, FOLDER)).put("mimeType", FOLDER).put("parents", JSONArray(listOf(dir.id)))
        remember(location, node(ask(location, url("files", "fields" to FIELDS, "supportsAllDrives" to "true")) { post(about.body()) }))
        account(location.authority).known[location.path] = System.nanoTime()
    }

    override fun rename(from: Location, to: Location) {
        if (from.authority != to.authority) throw IOException("These are on different accounts.")
        val n = own(from)
        val moves = from.parent != to.parent
        if (moves && from.parent!!.path == SHARED) throw AccessException("“${from.name}” belongs to somebody else and can’t be moved. Copy it instead.")
        // Google would not mind having two of the same name.
        if (find(to) != null) throw ExistsException(to)
        val parents = if (moves) arrayOf("addParents" to into(to).id, "removeParents" to node(from.parent!!).id) else emptyArray()
        val now = change(from, n.self, JSONObject().put("name", realName(to.name, n.mime)), *parents)
        val a = account(from.authority)
        fun moved(path: String) = to.path + path.removePrefix(from.path)
        val nodes = a.nodes.filterKeys { below(it, from.path) }
        val known = a.known.filterKeys { it == from.path || below(it, from.path) }
        val recent = a.recent.filterValues { below(it.path, from.path) }
        drop(a, from.path)
        nodes.forEach { (k, v) -> a.nodes[moved(k)] = v }
        known.forEach { (k, v) -> a.known[moved(k)] = v }
        recent.forEach { (k, v) -> a.recent[k] = Recent(moved(v.path), v.node) }
        remember(to, Node(n.id, n.mime, n.size, now.modified, n.self))
    }

    override fun copyWithin(from: Location, to: Location): Boolean {
        val n = own(from)
        if (n.isDir || n.isLink) return false
        val dir = into(to)
        if (find(to) != null) throw ExistsException(to)
        val about = JSONObject().put("name", realName(to.name, n.mime)).put("parents", JSONArray(listOf(dir.id)))
        val c = try { ask(from, url("files/${n.id}/copy", "fields" to FIELDS, "supportsAllDrives" to "true")) { post(about.body()) } } catch (_: AccessException) { return false }
        remember(to, node(c))
        return true
    }

    private fun trash(l: Location, n: Node) {
        change(l, n.self, JSONObject().put("trashed", true))
        val a = account(l.authority)
        drop(a, l.path)
        a.recent.values.removeAll { below(it.path, l.path) }
        a.recent[n.self] = Recent(l.path, null)
    }

    override fun delete(location: Location, isDir: Boolean) {
        val n = own(location)
        if (isDir && !n.isLink && read(location).isNotEmpty()) throw IOException("The folder “${location.name}” is not empty.")
        trash(location, n)
    }

    override fun discard(location: Location): Boolean { trash(location, own(location)); return true }

    override fun setModified(location: Location, time: Long) {
        val n = own(location)
        val now = change(location, n.id, JSONObject().put("modifiedTime", Instant.ofEpochMilli(time).toString()))
        remember(location, Node(n.id, n.mime, n.size, now.modified, n.self))
    }

    override fun freeSpace(location: Location): Long? {
        val a = account(location.authority)
        a.space?.let { (at, free) -> if (System.nanoTime() - at < 15_000_000_000) return free }
        val q = ask(location, url("about", "fields" to "storageQuota(limit,usage)")).optJSONObject("storageQuota")
        // Some accounts have no limit.
        val free = q?.optString("limit")?.toLongOrNull()?.let { maxOf(0, it - (q.optString("usage").toLongOrNull() ?: 0)) }
        a.space = System.nanoTime() to free
        return free
    }

    /** Google looks for words that start with what was typed, so it misses some; but it does so at once. */
    override fun search(dir: Location, words: List<String>, each: (Entry) -> Unit) {
        val a = account(dir.authority)
        val query = words.joinToString(" and ") { "name contains '${it.replace("\\", "\\\\").replace("'", "\\'")}'" } + " and trashed = false"
        val files = ask(dir, url("files", "q" to query, "pageSize" to "200", "fields" to "files($FIELDS,parents)", "supportsAllDrives" to "true", "includeItemsFromAllDrives" to "true")).optJSONArray("files") ?: return
        val root = a.root ?: ask(dir, url("files/root", "fields" to "id")).getString("id").also { a.root = it }
        val places = HashMap<String, String?>().apply { put(root, MINE) }
        val read = HashSet<String>()
        /** Under which name it is shown in [folder], which has to be read for that. */
        fun shown(id: String, folder: String): String? {
            fun look() = a.nodes.entries.firstOrNull { it.value.self == id && it.key.substringBeforeLast('/') == folder }?.key
            return look() ?: if (read.add(folder)) { read(dir.copy(path = folder)); look() } else null
        }
        fun place(id: String, depth: Int): String? = if (id in places) places[id] else {
            val up = if (depth > 50) null else try { ask(dir, url("files/$id", "fields" to "parents", "supportsAllDrives" to "true")).optJSONArray("parents")?.optString(0) } catch (_: NotFoundException) { null }
            up?.let { place(it, depth + 1) }?.let { shown(id, it) }.also { places[id] = it }
        }
        for (i in 0 until files.length()) {
            val o = files.getJSONObject(i)
            val folder = o.optJSONArray("parents")?.optString(0)?.let { place(it, 0) } ?: continue
            if (folder != dir.path && !dir.contains(dir.copy(path = folder))) continue
            val path = shown(o.getString("id"), folder) ?: continue
            each(entry(dir.copy(path = path), a.nodes[path] ?: continue))
        }
    }

    private class Export(val mime: String, val extension: String)

    internal companion object {
        const val MINE = "/My Drive"
        const val SHARED = "/Shared with me"
        private val JSON = "application/json; charset=utf-8".toMediaType()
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

        /** The other way round: what Google is to call it. */
        fun realName(name: String, mime: String): String {
            val e = EXPORTS[mime]?.extension
            return (if (e != null) name.removeSuffix(".$e") else name).replace('∕', '/')
        }

        /** Google wants to be told what is in a file. While it is on its way, its name has something added. */
        private fun type(name: String): String {
            val real = if (Transfer.isPart(name)) name.substring(1).removeSuffix(".fwxpart") else name
            return java.net.URLConnection.guessContentTypeFromName(real)?.takeIf { it.toMediaTypeOrNull() != null && !it.startsWith(GOOGLE) } ?: "application/octet-stream"
        }
    }
}
