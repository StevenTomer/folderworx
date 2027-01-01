package org.folderworx

import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okio.Buffer
import org.folderworx.net.GoogleAddresses
import org.folderworx.net.GoogleSignIn
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Behaves like Google Drive as far as the app is concerned, including what is odd about it. */
class FakeDrive {
    class Item(val id: String, var name: String, var mime: String, var parent: String, var data: ByteArray? = null, var modified: Instant = Instant.now(), val created: Instant = Instant.now(), var trashed: Boolean = false)

    val items = ConcurrentHashMap<String, Item>()
    val calls = AtomicInteger()
    private val next = AtomicInteger(100)
    private val sessions = ConcurrentHashMap<String, Pair<Item, Boolean>>()
    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = try { answer(request) } catch (e: Exception) { e.printStackTrace(); error(500, "crash") }
        }
        start()
    }
    val addresses = server.url("/").toString().let { GoogleAddresses("${it}login", "${it}token", "${it}drive", "${it}upload") }

    fun add(name: String, mime: String, parent: String = "root", data: ByteArray? = null) = Item("i${next.incrementAndGet()}", name, mime, parent, data).also { items[it.id] = it }

    private fun json(o: JSONObject) = MockResponse.Builder().addHeader("Content-Type", "application/json").body(o.toString()).build()
    private fun error(code: Int, reason: String) = MockResponse.Builder().code(code).body(JSONObject().put("error", JSONObject().put("message", reason).put("errors", JSONArray().put(JSONObject().put("reason", reason)))).toString()).build()
    private fun gone(i: Item): Boolean = i.trashed || items[i.parent]?.let(::gone) == true
    private fun Item.json() = JSONObject().put("id", id).put("name", name).put("mimeType", mime).put("modifiedTime", modified.toString()).put("createdTime", created.toString()).put("trashed", gone(this)).put("parents", JSONArray().put(parent)).apply { data?.let { put("size", "${it.size}") } }

    private fun answer(r: RecordedRequest): MockResponse {
        calls.incrementAndGet()
        val path = r.url.encodedPath
        if (path == "/token") return json(JSONObject().put("access_token", "good").put("expires_in", 3600).put("scope", GoogleSignIn.SCOPE))
        if (r.headers["Authorization"] != "Bearer good") return error(401, "authError")
        val body = r.body
        if (path.startsWith("/session/")) {
            val (item, isNew) = sessions.remove(path.removePrefix("/session/")) ?: return error(404, "notFound")
            if (body == null || r.headers["Content-Length"]?.toInt() != body.size) return error(400, "incomplete")
            item.data = body.toByteArray(); item.modified = Instant.now()
            if (isNew) items[item.id] = item
            return json(item.json())
        }
        val about = if (body != null && body.size > 0) JSONObject(body.utf8()) else JSONObject()
        val id = Regex("/(?:drive|upload)/files/([^/]+).*").matchEntire(path)?.groupValues?.get(1)
        if (id == "root") return json(JSONObject().put("id", "root"))
        val item = id?.let { items[it] ?: return error(404, "notFound") }
        fun parentOf() = about.optJSONArray("parents")?.getString(0) ?: "root"
        if (path.startsWith("/upload/")) {
            val s = "${next.incrementAndGet()}"
            sessions[s] = (item ?: Item("i$s", about.getString("name"), about.getString("mimeType"), parentOf())) to (item == null)
            return MockResponse.Builder().addHeader("Location", server.url("/session/$s").toString()).build()
        }
        return when {
            path == "/drive/about" -> json(JSONObject().put("user", JSONObject().put("emailAddress", "a@b.c")).put("storageQuota", JSONObject().put("limit", "100000000000").put("usage", "5")))
            path == "/drive/files" && r.method == "GET" -> {
                val q = r.url.queryParameter("q")!!
                val word = Regex("name contains '([^']*)'").find(q)?.groupValues?.get(1)
                val parent = Regex("'([^']*)' in parents").find(q)?.groupValues?.get(1)
                val l = items.values.filter { !gone(it) && if (word != null) it.name.split(' ').any { w -> w.startsWith(word, true) } else it.parent == parent }
                json(JSONObject().put("files", JSONArray(l.map { it.json() })))
            }
            path == "/drive/files" -> json(add(about.getString("name"), about.getString("mimeType"), parentOf()).json())
            path.endsWith("/copy") -> json(add(about.getString("name"), item!!.mime, parentOf(), item.data).json())
            r.method == "PATCH" -> {
                if (about.has("name")) item!!.name = about.getString("name")
                if (about.has("trashed")) item!!.trashed = about.getBoolean("trashed")
                if (about.has("modifiedTime")) item!!.modified = Instant.parse(about.getString("modifiedTime"))
                r.url.queryParameter("addParents")?.let { item!!.parent = it }
                json(item!!.json())
            }
            r.url.queryParameter("alt") == "media" -> {
                val from = r.headers["Range"]?.removePrefix("bytes=")?.removeSuffix("-")?.toInt() ?: 0
                val d = item!!.data!!
                MockResponse.Builder().code(if (from > 0) 206 else 200).body(Buffer().write(d, from, d.size - from)).build()
            }
            else -> json(item!!.json())
        }
    }
}
