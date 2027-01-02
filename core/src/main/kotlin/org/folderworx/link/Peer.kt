package org.folderworx.link

import org.folderworx.ops.Transfer
import org.folderworx.vfs.AccessException
import org.folderworx.vfs.Entry
import org.folderworx.vfs.ExistsException
import org.folderworx.vfs.FileHandle
import org.folderworx.vfs.FileSystem
import org.folderworx.vfs.Location
import org.folderworx.vfs.file
import org.folderworx.vfs.leadsTo
import org.folderworx.vfs.localFile
import org.folderworx.vfs.NotFoundException
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream

/** Problems travel as a kind and a message, so they mean the same on both devices. */
internal object Trouble {
    private class NotThere(message: String) : IOException(message)
    private class Taken(message: String) : IOException(message)
    fun isNotThere(e: Throwable) = e is NotThere
    fun isTaken(e: Throwable) = e is Taken

    fun write(e: Exception) = bytes {
        writeByte(when (e) { is NotFoundException -> 1; is AccessException -> 2; is ExistsException -> 3; else -> 0 })
        text((if (e is IOException) e.message else null) ?: "The other device could not do this.")
    }

    fun read(b: ByteArray): IOException = DataInputStream(ByteArrayInputStream(b)).run {
        val kind = readUnsignedByte()
        val message = text()
        when (kind) { 1 -> NotThere(message); 2 -> AccessException(message); 3 -> Taken(message); else -> IOException(message) }
    }
}

internal object Op {
    const val WAYS = 1; const val LIST = 2; const val STAT = 3; const val OPEN = 4; const val READ = 5; const val WRITE = 6
    const val SIZE = 7; const val CUT = 8; const val SYNC = 9; const val CLOSE = 10; const val MKDIR = 11; const val RENAME = 12
    const val DELETE = 13; const val TIME = 14; const val FREE = 15; const val COPY = 16
}

/** A storage volume that other devices may use, by the name they see. */
class SharedVolume(val name: String, val path: String)

/** Answers another device's questions about this one's files. Nothing outside the volumes can be reached. */
class Host(private val local: FileSystem, private val allowed: (String) -> Boolean = { true }, private val volumes: () -> List<SharedVolume>) {
    private fun real(path: String): Location {
        val p = Location.normalize(path)
        val name = p.drop(1).substringBefore('/')
        val v = volumes().find { it.name == name } ?: throw NotFoundException(Location.local(p))
        val rest = p.drop(1 + name.length)
        val l = Location.local(v.path.trimEnd('/') + rest.ifEmpty { if (v.path == "/") "/" else "" })
        // A link must not lead out of the volume.
        val inside: String
        val c: String
        try { inside = localFile(v.path).leadsTo(); c = l.file.leadsTo() } catch (_: IOException) { throw AccessException("This folder is not shared.") } catch (_: java.nio.file.InvalidPathException) { throw NotFoundException(l) }
        if (!c.equals(inside, Location.isWindows) && !c.startsWith(inside.trimEnd(File.separatorChar) + File.separator, Location.isWindows) || !allowed(c)) throw AccessException("This folder is not shared.")
        return l
    }

    /** Below a volume. The volumes themselves can't be renamed or deleted. */
    private fun changeable(path: String) = real(path).also { if (Location.normalize(path).count { c -> c == '/' } < 2) throw AccessException("Storage volumes can’t be changed.") }

    /** The files one device has open here. */
    inner class Session {
        private val open = ConcurrentHashMap<Int, FileHandle>()
        private val number = AtomicInteger()
        private fun handle(id: Int) = open[id] ?: throw IOException("This file is not open any more.")

        /** Half copies being written. If the link breaks, the other device can't remove them any more. */
        private val halves = ConcurrentHashMap<Int, Location>()

        fun close() {
            open.keys.toList().forEach { id ->
                open.remove(id)?.let { h -> runCatching { synchronized(h) { h.close() } } }
                halves.remove(id)?.let { l -> runCatching { local.delete(l, false) } }
            }
        }

        fun answer(op: Int, i: DataInputStream, part: (ByteArray) -> Unit): ByteArray = when (op) {
            Op.LIST -> {
                val path = i.text()
                if (Location.normalize(path) == "/") part(pack(volumes().map { Entry(Location.local("/" + it.name), true) }))
                else local.list(real(path)) { batch -> batch.chunked(500).forEach { part(pack(it)) } }
                NOTHING
            }
            Op.STAT -> {
                val path = i.text()
                val e = if (Location.normalize(path) == "/") Entry(Location.local("/"), true) else try { local.stat(real(path)) } catch (_: NotFoundException) { null }
                bytes { writeBoolean(e != null); e?.let { put(it) } }
            }
            Op.OPEN -> {
                val path = i.text()
                val mode = i.readUnsignedByte()
                val l = if (mode == READ) real(path) else changeable(path)
                if (mode == CREATE) local.output(l).close()
                val h = local.open(l, mode != READ)
                val id = number.incrementAndGet()
                if (mode == CREATE && Transfer.isPart(l.name)) halves[id] = l
                open[id] = h
                bytes { writeInt(id); writeLong(h.size()) }
            }
            Op.READ -> {
                val h = handle(i.readInt())
                val at = i.readLong()
                val b = ByteArray(i.readInt().coerceIn(0, 1 shl 20))
                var n = 0
                synchronized(h) { while (n < b.size) { val r = h.read(at + n, b, n, b.size - n); if (r <= 0) break; n += r } }
                if (n == b.size) b else b.copyOf(n)
            }
            Op.WRITE -> {
                val h = handle(i.readInt())
                val at = i.readLong()
                val b = i.readBytes()
                synchronized(h) { h.write(at, b, 0, b.size) }
                NOTHING
            }
            Op.SIZE -> handle(i.readInt()).let { h -> bytes { writeLong(synchronized(h) { h.size() }) } }
            Op.CUT -> { val h = handle(i.readInt()); val n = i.readLong(); synchronized(h) { h.truncate(n) }; NOTHING }
            Op.SYNC -> { val h = handle(i.readInt()); synchronized(h) { h.sync() }; NOTHING }
            Op.CLOSE -> { val id = i.readInt(); halves.remove(id); open.remove(id)?.let { h -> synchronized(h) { h.close() } }; NOTHING }
            Op.MKDIR -> { local.mkdir(changeable(i.text())); NOTHING }
            Op.RENAME -> { local.rename(changeable(i.text()), changeable(i.text())); NOTHING }
            Op.DELETE -> { local.delete(changeable(i.text()), i.readBoolean()); NOTHING }
            Op.TIME -> { local.setModified(changeable(i.text()), i.readLong()); NOTHING }
            Op.FREE -> { val f = local.freeSpace(real(i.text())); bytes { writeLong(f ?: -1) } }
            Op.COPY -> {
                val from = real(i.text())
                val to = changeable(i.text())
                local.input(from).use { a -> local.output(to).use { b -> a.copyTo(b, 256 * 1024) } }
                NOTHING
            }
            else -> throw IOException("The other device has a newer version of FolderWorX.")
        }
    }

    companion object {
        const val READ = 0
        const val CHANGE = 1
        const val CREATE = 2
        private val NOTHING = ByteArray(0)

        internal fun DataOutputStream.put(e: Entry) {
            text(e.location.name); writeBoolean(e.isDir); writeLong(e.size); writeLong(e.modified); writeBoolean(e.isLink)
        }

        /** Names compress well, and over Bluetooth every byte counts. */
        internal fun pack(list: List<Entry>): ByteArray = ByteArrayOutputStream().also { raw ->
            DataOutputStream(DeflaterOutputStream(raw)).use { o -> o.writeInt(list.size); list.forEach { o.put(it) } }
        }.toByteArray()
    }
}

/** Another device, for as long as at least one connection to it is up. */
class Peer(val id: String, val name: String, private val host: Host, private val onEnd: (Peer) -> Unit) {
    private val session = host.Session()
    private val channels = CopyOnWriteArrayList<Channel>()
    /** Where the other device can be reached over Wi-Fi. Set by whoever looks after connections. */
    var ways: ((DataInputStream) -> ByteArray)? = null

    /** Called whenever either side wants something. */
    var busy: (() -> Unit)? = null
    /** Called when one of several connections is gone. */
    var changed: (() -> Unit)? = null

    val isUp get() = channels.any { !it.closed }
    val isFast get() = channels.any { it.fast && !it.closed }

    fun attach(socket: Socket, fast: Boolean): Channel {
        val c = Channel(socket, fast, { op, i, part -> busy?.invoke(); if (op == Op.WAYS) ways?.invoke(i) ?: ByteArray(0) else session.answer(op, i, part) }, ::lost)
        channels += c
        c.start()
        return c
    }

    private fun lost(c: Channel) {
        channels -= c
        if (channels.isEmpty()) { session.close(); onEnd(this) } else changed?.invoke()
    }

    fun close() = channels.toList().forEach { it.close() }

    fun channel(): Channel = channels.firstOrNull { it.fast && !it.closed } ?: channels.firstOrNull { !it.closed } ?: throw ChannelLost()

    /** Asks over the best connection. What can safely be asked twice is asked again over the other one if the first breaks. */
    internal fun ask(op: Int, again: Boolean = true, part: ((DataInputStream) -> Unit)? = null, write: DataOutputStream.() -> Unit): DataInputStream {
        val content = bytes(write)
        var parts = 0
        busy?.invoke()
        while (true) try {
            return DataInputStream(ByteArrayInputStream(Channel.wait(channel().ask(op, content, part?.let { p -> { i -> parts++; p(i) } }))))
        } catch (e: ChannelLost) {
            if (!again || parts > 0 || !isUp) throw e
        }
    }

    /** The same without waiting. [Later.get] waits, and asks again if need be. */
    internal inner class Later(private val op: Int, private val content: ByteArray) {
        private var answer = start()
        private fun start(): CompletableFuture<ByteArray> = try { busy?.invoke(); channel().ask(op, content) } catch (e: ChannelLost) { CompletableFuture<ByteArray>().apply { completeExceptionally(e) } }
        fun get(): ByteArray {
            while (true) try { return Channel.wait(answer) } catch (e: ChannelLost) { if (!isUp) throw e; answer = start() }
        }
    }
}

/** The files of connected devices. The first part of a path is the storage volume. */
class PeerFileSystem(private val find: (String) -> Peer) : FileSystem {
    private inline fun <T> on(l: Location, block: (Peer) -> T): T = try {
        block(find(l.authority))
    } catch (e: IOException) {
        throw if (Trouble.isNotThere(e)) NotFoundException(l) else if (Trouble.isTaken(e)) ExistsException(l) else e
    }

    /** Over Bluetooth alone, nothing should be fetched that nobody asked for. */
    fun isSlow(l: Location) = runCatching { !find(l.authority).isFast }.getOrDefault(true)

    private fun DataInputStream.entry(at: (String) -> Location?): Entry? {
        val name = text()
        val dir = readBoolean(); val size = readLong(); val time = readLong(); val link = readBoolean()
        return at(name)?.let { Entry(it, dir, size, time, link) }
    }

    override fun list(dir: Location, onBatch: (List<Entry>) -> Unit) = on(dir) { p ->
        p.ask(Op.LIST, part = { raw ->
            val i = DataInputStream(InflaterInputStream(raw).buffered())
            val n = i.readInt()
            if (n !in 0..500) throw IOException("Bad list")
            onBatch(List(n) { i.entry { name -> if (Location.isSafeName(name)) dir.child(name) else null } }.filterNotNull())
        }) { text(dir.path) }
        Unit
    }

    override fun stat(location: Location): Entry? = on(location) { p ->
        p.ask(Op.STAT) { text(location.path) }.run { if (readBoolean()) entry { location } else null }
    }

    private fun open(p: Peer, l: Location, mode: Int): Pair<Int, Long> = p.ask(Op.OPEN, again = false) { text(l.path); writeByte(mode) }.run { readInt() to readLong() }

    override fun open(location: Location, write: Boolean): FileHandle = on(location) { p ->
        val (id, _) = open(p, location, if (write) Host.CHANGE else Host.READ)
        object : FileHandle {
            override fun size() = on(location) { p.ask(Op.SIZE) { writeInt(id) }.readLong() }
            override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int = on(location) {
                val b = p.ask(Op.READ) { writeInt(id); writeLong(position); writeInt(minOf(length, p.channel().chunk)) }.readBytes()
                b.copyInto(buffer, offset)
                if (b.isEmpty() && length > 0) -1 else b.size
            }
            override fun write(position: Long, buffer: ByteArray, offset: Int, length: Int) = on(location) {
                var n = 0
                while (n < length) {
                    val k = minOf(length - n, p.channel().chunk)
                    p.ask(Op.WRITE) { writeInt(id); writeLong(position + n); write(buffer, offset + n, k) }
                    n += k
                }
            }
            override fun truncate(size: Long) = on(location) { p.ask(Op.CUT) { writeInt(id); writeLong(size) }; Unit }
            override fun sync() = on(location) { p.ask(Op.SYNC) { writeInt(id) }; Unit }
            override fun close() = on(location) { p.ask(Op.CLOSE) { writeInt(id) }; Unit }
        }
    }

    /** Asks for the next pieces before they are needed, or every piece would cost a round trip. */
    override fun input(location: Location): java.io.InputStream = on(location) { p ->
        val (id, _) = open(p, location, Host.READ)
        object : java.io.InputStream() {
            private inner class Piece(val at: Long, val size: Int) { val later = p.Later(Op.READ, bytes { writeInt(id); writeLong(at); writeInt(size) }) }
            private val coming = ArrayDeque<Piece>()
            private var asked = 0L
            private var now = ByteArray(0)
            private var used = 0
            private var ended = false
            private var closed = false

            private fun fill() = on(location) {
                val c = p.channel()
                while (coming.size < c.window) { coming.addLast(Piece(asked, c.chunk)); asked += c.chunk }
                val piece = coming.removeFirst()
                now = piece.later.get()
                used = 0
                // A short piece is the end, unless the file has been growing meanwhile.
                if (now.size < piece.size) { coming.clear(); asked = piece.at + now.size; if (now.isEmpty()) ended = true }
            }

            override fun read(): Int { val one = ByteArray(1); return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (closed) throw IOException("Closed")
                if (len == 0) return 0
                while (used == now.size) { if (ended) return -1; fill() }
                val n = minOf(len, now.size - used)
                now.copyInto(b, off, used, used + n)
                used += n
                return n
            }
            override fun available() = now.size - used
            override fun close() { if (!closed) { closed = true; runCatching { p.ask(Op.CLOSE) { writeInt(id) } } } }
        }
    }

    override fun output(location: Location): java.io.OutputStream = on(location) { p ->
        val (id, _) = open(p, location, Host.CREATE)
        object : java.io.OutputStream() {
            private val going = ArrayDeque<Peer.Later>()
            private var buffer = ByteArray(p.channel().chunk)
            private var n = 0
            private var at = 0L
            private var closed = false

            private fun push() {
                if (n == 0) return
                val from = at
                going.addLast(p.Later(Op.WRITE, bytes { writeInt(id); writeLong(from); write(buffer, 0, n) }))
                at += n
                n = 0
                val c = p.channel()
                while (going.size >= c.window) going.removeFirst().get()
                if (buffer.size != c.chunk) buffer = ByteArray(c.chunk)
            }

            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
            override fun write(b: ByteArray, off: Int, len: Int) = on(location) {
                if (closed) throw IOException("Closed")
                var done = 0
                while (done < len) {
                    val k = minOf(len - done, buffer.size - n)
                    b.copyInto(buffer, n, off + done, off + done + k)
                    n += k; done += k
                    if (n == buffer.size) push()
                }
            }
            override fun flush() = on(location) { push(); while (going.isNotEmpty()) going.removeFirst().get() }
            override fun close() {
                if (closed) return
                try { flush() } finally { closed = true; on(location) { p.ask(Op.CLOSE) { writeInt(id) } } }
            }
        }
    }

    override fun mkdir(location: Location) = on(location) { it.ask(Op.MKDIR, false) { text(location.path) }; Unit }
    override fun rename(from: Location, to: Location) {
        if (from.authority != to.authority) throw IOException("These are on different devices.")
        // What may be in the way is the target.
        try { on(from) { it.ask(Op.RENAME, false) { text(from.path); text(to.path) } } } catch (_: ExistsException) { throw ExistsException(to) }
    }
    override fun delete(location: Location, isDir: Boolean) = on(location) { it.ask(Op.DELETE, false) { text(location.path); writeBoolean(isDir) }; Unit }
    override fun setModified(location: Location, time: Long) = on(location) { it.ask(Op.TIME) { text(location.path); writeLong(time) }; Unit }
    override fun freeSpace(location: Location): Long? =
        if (location.isRoot) null else on(location) { p -> p.ask(Op.FREE) { text(location.path) }.readLong().takeIf { it >= 0 } }
    override fun copyWithin(from: Location, to: Location): Boolean {
        if (from.authority != to.authority) return false
        on(from) { it.ask(Op.COPY, false) { text(from.path); text(to.path) } }
        return true
    }
}
