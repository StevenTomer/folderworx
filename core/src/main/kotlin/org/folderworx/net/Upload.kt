package org.folderworx.net

import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okio.BufferedSink
import okio.Pipe
import okio.buffer
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

internal val BINARY = "application/octet-stream".toMediaType()

/** Sends on what is written to the other end of [pipe]. */
internal class PipedBody(private val size: Long, private val type: MediaType, val pipe: Pipe) : RequestBody() {
    @Volatile var started = false
    override fun contentType(): MediaType = type
    override fun contentLength() = size
    // With an unknown login the server is asked before anything is sent, so a refusal costs nothing.
    override fun isOneShot() = true
    override fun writeTo(sink: BufferedSink) { started = true; sink.writeAll(pipe.source) }
}

/** What is written here goes out in the request that [send] makes, on a thread of its own. Closing waits for the answer. */
internal fun upload(name: String, size: Long, type: MediaType = BINARY, send: (PipedBody) -> Unit): OutputStream {
    val pipe = Pipe(1L shl 20)
    val done = CompletableFuture<Unit>()
    Thread({
        try {
            send(PipedBody(size, type, pipe))
            done.complete(Unit)
        } catch (e: Throwable) {
            done.completeExceptionally(e as? IOException ?: IOException("“$name” could not be sent.", e))
        } finally {
            // Wakes up whoever is still writing.
            pipe.cancel()
        }
    }, "upload").apply { isDaemon = true }.start()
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
            if (sent != size) { pipe.cancel(); runCatching { finish() }; throw IOException("“$name” changed while it was being copied.") }
            try { sink.close() } catch (_: IOException) { /* finish() knows why */ }
            finish()
        }
    }
}
