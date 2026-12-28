package org.folderworx.link

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/** The connection itself failed, rather than what was asked for. */
class ChannelLost(cause: Throwable? = null) : IOException("Lost the connection to the other device.", cause)

/**
 * One encrypted connection on which both sides ask and answer at the same time.
 * A frame is: length, kind, number of the question, what is asked, content.
 */
class Channel(private val socket: Socket, val fast: Boolean, private val answer: (op: Int, input: DataInputStream, part: (ByteArray) -> Unit) -> ByteArray, private val onClose: (Channel) -> Unit) : Closeable {
    private class Pending(val part: ((DataInputStream) -> Unit)?) { val done = CompletableFuture<ByteArray>() }

    private val out = DataOutputStream(socket.outputStream.buffered(64 * 1024))
    private val input = DataInputStream(socket.inputStream.buffered(64 * 1024))
    private val pending = ConcurrentHashMap<Int, Pending>()
    private val number = AtomicInteger()
    private val answering = AtomicInteger()
    private val workers = Executors.newFixedThreadPool(8) { Thread(it, "link answer").apply { isDaemon = true } }
    private val clock = Executors.newSingleThreadScheduledExecutor { Thread(it, "link clock").apply { isDaemon = true } }
    @Volatile private var heard = System.nanoTime()
    @Volatile var closed = false; private set
    private val patience = TimeUnit.SECONDS.toNanos(if (fast) 12 else 40)
    /** How much of a file goes into one question, and how many may be under way at once. */
    val chunk = if (fast) 256 * 1024 else 16 * 1024
    val window = if (fast) 8 else 6

    fun start() {
        Thread(::listen, "link listen").apply { isDaemon = true }.start()
        // Whoever is busy says so, which tells a slow answer from a dead connection.
        clock.scheduleWithFixedDelay({
            if (answering.get() > 0 || pending.isNotEmpty()) runCatching { send(TICK, 0, 0, EMPTY) }
            if (pending.isNotEmpty() && System.nanoTime() - heard > patience) close()
        }, 3, 3, TimeUnit.SECONDS)
    }

    private fun send(kind: Int, id: Int, op: Int, content: ByteArray) {
        if (closed) throw ChannelLost()
        try {
            synchronized(out) {
                out.writeInt(content.size); out.writeByte(kind); out.writeInt(id); out.writeByte(op)
                out.write(content); out.flush()
            }
        } catch (e: IOException) {
            close()
            throw ChannelLost(e)
        }
    }

    fun ask(op: Int, content: ByteArray, part: ((DataInputStream) -> Unit)? = null): CompletableFuture<ByteArray> {
        val id = number.incrementAndGet()
        val p = Pending(part)
        if (pending.isEmpty()) heard = System.nanoTime()
        pending[id] = p
        try { send(ASK, id, op, content) } catch (e: IOException) { pending.remove(id); throw e }
        if (closed) pending.remove(id)?.done?.completeExceptionally(ChannelLost())
        return p.done
    }

    private fun listen() {
        try {
            while (true) {
                val size = input.readInt()
                val kind = input.readUnsignedByte()
                val id = input.readInt()
                val op = input.readUnsignedByte()
                if (size !in 0..LIMIT) throw IOException("Bad frame")
                val content = ByteArray(size).also(input::readFully)
                heard = System.nanoTime()
                when (kind) {
                    ASK -> {
                        if (answering.incrementAndGet() > 1000) throw IOException("Too many questions")
                        workers.execute { reply(id, op, content) }
                    }
                    PART -> pending[id]?.let { p -> try { p.part?.invoke(DataInputStream(ByteArrayInputStream(content))) } catch (e: Throwable) { pending.remove(id); p.done.completeExceptionally(e) } }
                    DONE -> pending.remove(id)?.done?.complete(content)
                    FAIL -> pending.remove(id)?.done?.completeExceptionally(Trouble.read(content))
                }
            }
        } catch (_: Throwable) {
            close()
        }
    }

    private fun reply(id: Int, op: Int, content: ByteArray) {
        try {
            val r = try {
                DONE to answer(op, DataInputStream(ByteArrayInputStream(content))) { send(PART, id, op, it) }
            } catch (e: ChannelLost) {
                throw e
            } catch (e: Exception) {
                FAIL to Trouble.write(e)
            }
            send(r.first, id, op, r.second)
        } catch (_: IOException) {
            // The connection is gone, and nobody is left to hear about it.
        } finally {
            answering.decrementAndGet()
        }
    }

    override fun close() {
        synchronized(this) { if (closed) return; closed = true }
        // Closing TLS wants to say goodbye, which can block on a dead connection.
        Thread({ runCatching { socket.close() } }, "link close").apply { isDaemon = true }.start()
        clock.shutdownNow()
        workers.shutdown()
        pending.keys.toList().forEach { pending.remove(it)?.done?.completeExceptionally(ChannelLost()) }
        onClose(this)
    }

    companion object {
        private const val ASK = 0
        private const val DONE = 1
        private const val FAIL = 2
        private const val PART = 3
        private const val TICK = 4
        private const val LIMIT = 4 * 1024 * 1024
        private val EMPTY = ByteArray(0)

        /** Waits for an answer, and can be interrupted. */
        fun <T> wait(f: CompletableFuture<T>): T = try {
            f.get(1, TimeUnit.HOURS)
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        } catch (e: TimeoutException) {
            throw ChannelLost(e)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw java.io.InterruptedIOException("Stopped")
        }
    }
}

internal fun bytes(write: DataOutputStream.() -> Unit): ByteArray = ByteArrayOutputStream().also { DataOutputStream(it).write() }.toByteArray()

/** Paths can be longer than writeUTF allows. */
internal fun DataOutputStream.text(s: String) { val b = s.toByteArray(); writeInt(b.size); write(b) }
internal fun DataInputStream.text(): String {
    val n = readInt()
    if (n !in 0..65_536) throw IOException("Bad text")
    return ByteArray(n).also(::readFully).decodeToString()
}
