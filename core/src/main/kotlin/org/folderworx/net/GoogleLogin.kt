package org.folderworx.net

import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONException
import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import kotlin.concurrent.thread

/** Where Google is. Tests put something else here. */
class GoogleAddresses(
    val login: String = "https://accounts.google.com/o/oauth2/v2/auth",
    val token: String = "https://oauth2.googleapis.com/token",
    val drive: String = "https://www.googleapis.com/drive/v3",
    val upload: String = "https://www.googleapis.com/upload/drive/v3",
)

/** The access key somebody made for themselves on Google's pages. */
data class GoogleKey(val id: String, val secret: String) {
    fun save(): String = JSONObject().put("installed", JSONObject().put("client_id", id).put("client_secret", secret)).toString()

    companion object {
        /** Reads the file that Google offers for download. */
        fun parse(text: String): GoogleKey {
            val o = try { JSONObject(text) } catch (e: JSONException) { throw IOException("That is not the key file from Google. Its name starts with “client_secret” and ends in “.json”.", e) }
            if (o.has("web")) throw IOException("This key is of the type “Web application”. Make another one of the type “Desktop app”.")
            val i = o.optJSONObject("installed") ?: throw IOException("That is not the key file from Google. Its name starts with “client_secret” and ends in “.json”.")
            val id = i.optString("client_id")
            val secret = i.optString("client_secret")
            if (id.isEmpty()) throw IOException("There is no key in this file.")
            if (secret.isEmpty()) throw IOException("This key is not of the type “Desktop app”. Make another one of that type.")
            return GoogleKey(id, secret)
        }
    }
}

class GoogleTokens(val access: String, val refresh: String?, val seconds: Long)

/** Google no longer accepts the saved sign-in, for example because it was withdrawn. */
class SignInNeeded(server: Server, message: String) : ConnectionQuestion(server, message)

class GoogleRefused(val reason: String, message: String) : IOException(message)

/**
 * One sign-in, which happens in the browser. Google then sends the browser to an address on this device,
 * where this waits for it. Another app could knock there too, so only an answer to our own question counts.
 */
class GoogleSignIn(private val key: GoogleKey, private val http: OkHttpClient, private val at: GoogleAddresses = GoogleAddresses()) : Closeable {
    private val socket = ServerSocket(0, 8, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
    private val back = "http://127.0.0.1:${socket.localPort}"
    private val state = random()
    private val verifier = random()
    private val code = CompletableFuture<String>()

    val url: String = at.login.toHttpUrl().newBuilder()
        .addQueryParameter("client_id", key.id).addQueryParameter("redirect_uri", back).addQueryParameter("response_type", "code")
        .addQueryParameter("scope", SCOPE).addQueryParameter("state", state)
        .addQueryParameter("code_challenge", encode(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))).addQueryParameter("code_challenge_method", "S256")
        // Without these Google only gives out a lasting sign-in the first time.
        .addQueryParameter("access_type", "offline").addQueryParameter("prompt", "consent").build().toString()

    init {
        thread(name = "google sign-in", isDaemon = true) {
            while (!code.isDone) {
                val s = try { socket.accept() } catch (_: IOException) { break }
                // Browsers also open connections they never use; one of those must not hold up the others.
                thread(name = "google answer", isDaemon = true) { runCatching { s.use(::answer) } }
            }
        }
    }

    private fun answer(s: Socket) {
        s.soTimeout = 10_000
        val r = s.getInputStream().bufferedReader()
        val line = StringBuilder()
        while (line.length < 8192) { val c = r.read(); if (c < 0 || c == '\n'.code) break; line.append(c.toChar()) }
        val target = line.split(' ').getOrNull(1).orEmpty()
        val mine = target.startsWith("/?") && offer("$back$target")
        val text = if (mine) "Go back to FolderWorX to finish." else "Nothing here."
        val page = "<!DOCTYPE html><html><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width\"><title>FolderWorX</title></head><body style=\"font:20px sans-serif;margin:3em 1.5em\">$text</body></html>".toByteArray()
        s.getOutputStream().run {
            write("HTTP/1.1 ${if (mine) "200 OK" else "404 Not Found"}\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${page.size}\r\nCache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nConnection: close\r\n\r\n".toByteArray())
            write(page)
            flush()
        }
    }

    /** Takes the address the browser was sent to, which can also be pasted. False if it has nothing to do with this sign-in. */
    fun offer(address: String): Boolean {
        val u = address.trim().toHttpUrlOrNull() ?: return false
        if (u.queryParameter("state") != state) return false
        val c = u.queryParameter("code")
        val e = u.queryParameter("error")
        when {
            c != null -> code.complete(c)
            e == "access_denied" -> code.completeExceptionally(IOException("The access was not allowed on Google’s page."))
            else -> code.completeExceptionally(IOException("Google refused the sign-in: ${e ?: "no reason given"}"))
        }
        return true
    }

    /** Blocks until the browser is back, or [close] is called. */
    fun await(): String = try { code.get() } catch (e: ExecutionException) { throw e.cause!! }

    fun exchange(code: String): GoogleTokens {
        val t = token(http, at, mapOf("grant_type" to "authorization_code", "code" to code, "code_verifier" to verifier, "redirect_uri" to back, "client_id" to key.id, "client_secret" to key.secret))
        if (t.refresh == null) throw IOException("Google did not give a lasting sign-in. Please try again.")
        return t
    }

    override fun close() {
        runCatching { socket.close() }
        code.completeExceptionally(IOException("The sign-in was cancelled."))
    }

    companion object {
        const val SCOPE = "https://www.googleapis.com/auth/drive"

        private fun encode(b: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(b)
        private fun random() = encode(ByteArray(32).also(SecureRandom()::nextBytes))

        fun refresh(http: OkHttpClient, at: GoogleAddresses, key: GoogleKey, refresh: String) =
            token(http, at, mapOf("grant_type" to "refresh_token", "refresh_token" to refresh, "client_id" to key.id, "client_secret" to key.secret))

        private fun token(http: OkHttpClient, at: GoogleAddresses, form: Map<String, String>): GoogleTokens {
            val body = FormBody.Builder().apply { form.forEach { (k, v) -> add(k, v) } }.build()
            val (ok, o) = try {
                http.newCall(Request.Builder().url(at.token).post(body).build()).execute().use { it.isSuccessful to JSONObject(it.body.string()) }
            } catch (e: JSONException) {
                throw IOException("Google’s answer could not be understood.", e)
            }
            if (!ok) {
                val reason = o.optString("error")
                throw GoogleRefused(reason, when (reason) {
                    "invalid_grant" -> "The sign-in to Google has expired or was withdrawn."
                    "invalid_client", "unauthorized_client", "deleted_client" -> "Google does not know this key any more, or does not accept it."
                    else -> "Google refused the sign-in: ${o.optString("error_description").ifEmpty { reason }}"
                })
            }
            // People can untick this on Google's page.
            if (o.has("scope") && SCOPE !in o.getString("scope").split(' ')) throw GoogleRefused("scope", "Google was not told to let FolderWorX see your Drive. Sign in again and tick the box for Google Drive.")
            return GoogleTokens(o.getString("access_token"), o.optString("refresh_token").ifEmpty { null }, o.optLong("expires_in", 3000))
        }
    }
}
