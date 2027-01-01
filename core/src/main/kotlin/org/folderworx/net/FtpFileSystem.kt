package org.folderworx.net

import org.apache.commons.net.ftp.FTP
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPClientConfig
import org.apache.commons.net.ftp.FTPConnectionClosedException
import org.apache.commons.net.ftp.FTPFile
import org.apache.commons.net.ftp.FTPReply
import org.apache.commons.net.ftp.parser.MLSxEntryParser
import org.apache.commons.net.io.CRLFLineReader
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
import java.io.BufferedWriter
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.net.Socket
import java.text.SimpleDateFormat
import java.time.Duration
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket

/**
 * FTP, and FTP with TLS. A connection can do one thing at a time, so a few are kept per server, lent
 * to whoever needs one, and closed when nobody has for a while.
 */
class FtpFileSystem(private val servers: ServerDirectory, private val temp: () -> File, private val idle: Long = 30) : FileSystem {
    /** The server answered, but not with yes. The connection itself is fine. */
    private class Refused(val code: Int, message: String) : IOException(message)

    /** A connected socket that says it leads to another [port]. */
    private class Posing(private val s: Socket, private val port: Int) : Socket() {
        override fun getPort() = port
        override fun getInputStream(): InputStream = s.getInputStream()
        override fun getOutputStream(): OutputStream = s.getOutputStream()
        override fun getInetAddress(): java.net.InetAddress = s.inetAddress
        override fun getLocalAddress(): java.net.InetAddress = s.localAddress
        override fun getLocalPort() = s.localPort
        override fun getRemoteSocketAddress(): java.net.SocketAddress = s.remoteSocketAddress
        override fun isConnected() = s.isConnected
        override fun isBound() = s.isBound
        override fun isClosed() = s.isClosed
        override fun isInputShutdown() = s.isInputShutdown
        override fun isOutputShutdown() = s.isOutputShutdown
        override fun shutdownInput() = s.shutdownInput()
        override fun shutdownOutput() = s.shutdownOutput()
        override fun setSoTimeout(timeout: Int) { s.soTimeout = timeout }
        override fun getSoTimeout() = s.soTimeout
        override fun setTcpNoDelay(on: Boolean) { s.tcpNoDelay = on }
        override fun getTcpNoDelay() = s.tcpNoDelay
        override fun close() = s.close()
    }

    private class Client(val server: Server) : FTPClient() {
        val certificates = Certificates(server)
        // One per connection: servers want to see the session of this very connection again for its data.
        private val tls by lazy { certificates.context().socketFactory }
        private val implicit = server.encrypted && server.port == 990
        private var protect = false
        @Volatile private var data: Socket? = null
        var used = System.nanoTime()
        var home = "/"
        var facts = false
        var setTime: String? = null
        var dashA = true

        private fun secured(plain: Socket): SSLSocket {
            // Sessions are remembered by address and port, so data connections go by the main one's port.
            // Desktop Java looks at the port given here, Android at the one the socket itself reports.
            val s = tls.createSocket(if (plain.port == server.port) plain else Posing(plain, server.port), server.host, server.port, true) as SSLSocket
            s.useClientMode = true
            // In TLS 1.3 a session can't be counted on to be there again in time for the first data connection.
            if ("TLSv1.2" in s.supportedProtocols) s.enabledProtocols = arrayOf("TLSv1.2")
            s.startHandshake()
            if (!certificates.verify(server.host, s.session)) throw certificates.question ?: IOException("The certificate of ${server.name} is not valid.")
            return s
        }

        override fun _connectAction_() {
            if (implicit) { _socket_ = secured(_socket_); protect = true }
            super._connectAction_()
        }

        fun encrypt() {
            if (!implicit) {
                if (sendCommand("AUTH", "TLS") != 234) throw IOException("${server.name} does not offer encryption. If you trust the network between you and it, edit the server and switch encryption off.")
                val s = secured(_socket_)
                _socket_ = s
                _input_ = s.inputStream
                _output_ = s.outputStream
                _controlInput_ = CRLFLineReader(InputStreamReader(_input_, controlEncoding))
                _controlOutput_ = BufferedWriter(OutputStreamWriter(_output_, controlEncoding))
            }
            sendCommand("PBSZ", "0")
            if (!FTPReply.isPositiveCompletion(sendCommand("PROT", "P"))) throw IOException("${server.name} can’t encrypt the files it sends.")
            protect = true
        }

        override fun _openDataConnection_(command: String?, arg: String?): Socket? {
            val plain = try {
                super._openDataConnection_(command, arg)
            } catch (e: java.net.SocketException) {
                again(command, arg, e)
            } catch (e: java.net.SocketTimeoutException) {
                again(command, arg, e)
            } ?: return null
            data = plain
            return if (protect) try { secured(plain) } catch (e: IOException) { runCatching { plain.close() }; throw e } else plain
        }

        /** Some firewalls only know the older way of agreeing on a port, and let nothing else through. */
        private fun again(command: String?, arg: String?, first: IOException): Socket? {
            // Without an answer to the main connection there is no point.
            if (!FTPReply.isPositiveCompletion(replyCode) || _socket_.isClosed) throw first
            val blocked = "${server.name} accepted the login, but its firewall seems to block the extra connection FTP needs for lists and files. If the server offers SFTP, use that; otherwise its passive ports have to be opened."
            if (!isUseEPSVwithIPv4) throw IOException(blocked, first)
            isUseEPSVwithIPv4 = false
            return try {
                super._openDataConnection_(command, arg)
            } catch (e: java.net.SocketException) {
                throw if (FTPReply.isPositiveCompletion(replyCode)) IOException(blocked, e) else e
            } catch (e: java.net.SocketTimeoutException) {
                throw if (FTPReply.isPositiveCompletion(replyCode)) IOException(blocked, e) else e
            }
        }

        /** Also ends whatever is still being sent. */
        fun drop() {
            runCatching { data?.close() }
            runCatching { _socket_?.close() }
            runCatching { disconnect() }
        }

        fun leave() { runCatching { soTimeout = 2000; logout() }; drop() }
    }

    private inner class Pool(val id: String) {
        private val lock = Object()
        private val free = ArrayDeque<Client>()
        private val all = HashSet<Client>()
        private var opening = 0
        private var limit = 4
        private var closed = false

        fun take(): Pair<Client, Boolean> {
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            while (true) {
                synchronized(lock) {
                    while (true) {
                        if (closed) throw IOException("The connection was closed.")
                        val c = free.removeLastOrNull()
                        if (c != null) return c to false
                        if (all.size + opening < limit) { opening++; return@synchronized }
                        val left = TimeUnit.NANOSECONDS.toMillis(end - System.nanoTime())
                        if (left <= 0) throw IOException("The server allows only $limit connections at a time, and all of them are busy.")
                        lock.wait(left)
                    }
                }
                var made: Client? = null
                try {
                    made = connect(servers.find(id) ?: throw ServerGone())
                } catch (e: Refused) {
                    synchronized(lock) {
                        // Too many at once: make do with those there are.
                        if (all.isEmpty()) throw IOException(e.message, e)
                        limit = all.size
                    }
                    continue
                } finally {
                    synchronized(lock) {
                        opening--
                        if (made != null && !closed) all += made
                        lock.notifyAll()
                    }
                }
                if (synchronized(lock) { closed }) { made.drop(); throw IOException("The connection was closed.") }
                return made to true
            }
        }

        fun give(c: Client, good: Boolean) {
            val keep = synchronized(lock) {
                val keep = good && !closed && c.isConnected
                if (keep) { c.used = System.nanoTime(); free.addLast(c) } else all -= c
                lock.notifyAll()
                keep
            }
            if (!keep) c.drop()
        }

        fun tidy() {
            val old = synchronized(lock) {
                free.filter { System.nanoTime() - it.used > TimeUnit.SECONDS.toNanos(idle) }.also { free.removeAll(it.toSet()); all.removeAll(it.toSet()) }
            }
            old.forEach { it.leave() }
        }

        fun close() {
            val c = synchronized(lock) { closed = true; lock.notifyAll(); all.toList().also { all.clear(); free.clear() } }
            c.forEach { it.drop() }
        }
    }

    private val pools = ConcurrentHashMap<String, Pool>()
    private val sweeper by lazy {
        Executors.newSingleThreadScheduledExecutor { Thread(it, "ftp idle").apply { isDaemon = true } }
            .scheduleWithFixedDelay({ pools.values.forEach { runCatching { it.tidy() } } }, idle, maxOf(1, idle / 3), TimeUnit.SECONDS)
    }

    private fun pool(id: String) = pools.getOrPut(id) { sweeper; Pool(id) }

    fun forget(id: String) { pools.remove(id)?.close() }
    fun home(id: String): Location = with(Location(Location.FTP, id, "/")) { copy(path = run(this) { it.home }) }

    private fun connect(server: Server): Client {
        val secrets = if (server.isGuest) Secrets("guest") else servers.secrets(server) ?: throw PasswordNeeded(server, false)
        val c = Client(server)
        try {
            c.setConnectTimeout(10_000)
            c.defaultTimeout = 30_000
            c.dataTimeout = Duration.ofSeconds(60)
            c.controlEncoding = "UTF-8"
            // The address is the one we already talk to, whatever the server believes it is called.
            c.isUseEPSVwithIPv4 = true
            c.setPassiveNatWorkaroundStrategy { c.remoteAddress.hostAddress }
            c.configure(FTPClientConfig().apply { serverTimeZoneId = "UTC"; setUnparseableEntries(true) })
            c.listHiddenFiles = true
            c.connect(server.host, server.port)
            c.soTimeout = 60_000
            c.keepAlive = true
            if (!FTPReply.isPositiveCompletion(c.replyCode)) throw Refused(c.replyCode, "${server.name} did not let us in: ${said(c)}")
            if (server.encrypted) c.encrypt()
            if (!c.login(server.user.ifBlank { "anonymous" }, secrets.password)) {
                if (c.replyCode == 421) throw Refused(421, "${server.name} did not let us in: ${said(c)}")
                if (Regex("too many|maximum|connections", RegexOption.IGNORE_CASE).containsMatchIn(c.replyString)) throw Refused(c.replyCode, "${server.name} did not let us in: ${said(c)}")
                // Says so before looking at the password.
                if (!server.encrypted && Regex("TLS|SSL|encrypt", RegexOption.IGNORE_CASE).containsMatchIn(c.replyString)) throw IOException("${server.name} insists on encryption. Edit the server and switch it on.")
                throw PasswordNeeded(server, true)
            }
            c.enterLocalPassiveMode()
            c.setFileType(FTP.BINARY_FILE_TYPE)
            if (c.hasFeature("UTF8")) c.sendCommand("OPTS", "UTF8 ON")
            c.facts = c.hasFeature("MLST") || c.hasFeature("MLSD")
            // The second is an old habit of some servers that lack the first.
            c.setTime = if (c.hasFeature("MFMT")) "MFMT" else if (c.hasFeature("MDTM")) "MDTM" else null
            c.home = Location.normalize(c.printWorkingDirectory() ?: "/")
            return c
        } catch (e: Exception) {
            c.drop()
            c.certificates.question?.let { throw it }
            throw when (e) {
                is ConnectionQuestion, is Refused -> e
                is FTPConnectionClosedException -> Refused(421, "${server.name} did not let us in: ${said(c).ifEmpty { "it closed the connection." }}")
                is javax.net.ssl.SSLException -> IOException("An encrypted connection to ${server.name} could not be made. ${e.message.orEmpty()}".trim(), e)
                is java.net.SocketException, is java.net.SocketTimeoutException, is java.net.UnknownHostException -> unreachable(server, e)
                is IOException -> e
                else -> unreachable(server, e)
            }
        }
    }

    private fun said(c: FTPClient) = c.replyString.orEmpty().trim().lines().last().drop(4).trim().take(200)

    /** Throws whatever the last answer means, unless it was a yes. */
    private fun Client.must(ok: Boolean, l: Location) {
        if (ok) return
        val code = replyCode
        val text = said(this)
        throw when (code) {
            421 -> FTPConnectionClosedException(text)
            452, 552 -> IOException("The server is full.")
            // The same number stands for "not there" and "not allowed".
            450, 550, 553 -> if (find(this, l) == null) NotFoundException(l) else AccessException("The server refused this for “${l.name.ifEmpty { "/" }}”: $text")
            530, 532 -> AccessException("The server does not allow this for “${l.name.ifEmpty { "/" }}”.")
            425, 426 -> IOException("The server could not open or keep the connection for the data: $text")
            else -> Refused(code, "The server could not do this with “${l.name}”: $text")
        }
    }

    private fun path(l: Location): String {
        // Each command is one line, so this would smuggle in another command.
        if (l.path.any { it == '\r' || it == '\n' }) throw IOException("FTP can’t handle a line break in a name.")
        return l.path
    }

    /** Borrows a connection for [block], which hands it back itself if it returns [keep]. */
    private fun <T> lend(l: Location, keep: Boolean, block: (Client, Pool) -> T): T {
        val pool = pool(l.authority)
        repeat(6) {
            val (c, fresh) = pool.take()
            var good = false
            var done = false
            try {
                return block(c, pool).also { good = true; done = true }
            } catch (e: IOException) {
                val broken = e is java.net.SocketException || e is java.net.SocketTimeoutException || e is FTPConnectionClosedException || e is javax.net.ssl.SSLException || e is java.io.EOFException
                good = !broken
                // One that sat idle may have been closed by the server without us noticing.
                if (!broken || fresh) throw if (broken) IOException("The connection to the server was lost: ${e.message ?: e.javaClass.simpleName}", e) else e
            } finally {
                if (!(done && keep)) pool.give(c, good)
            }
        }
        throw IOException("The connection to the server was lost.")
    }

    private fun <T> run(l: Location, block: (Client) -> T): T = lend(l, false) { c, _ -> block(c) }

    private fun time(f: FTPFile) = f.timestamp?.timeInMillis ?: 0

    private fun isLink(f: FTPFile) = f.isSymbolicLink || f.isUnknown && Regex("type=OS\\.unix=s(ym)?link", RegexOption.IGNORE_CASE).containsMatchIn(f.rawListing.orEmpty())

    private fun entry(c: Client, l: Location, f: FTPFile): Entry {
        val link = isLink(f)
        val isDir = if (link) c.changeWorkingDirectory(path(l)) else f.isDirectory
        val size = if (isDir) 0 else if (link) c.getSize(path(l))?.trim()?.toLongOrNull() ?: f.size else f.size
        return Entry(l, isDir, size, time(f), link)
    }

    /** Links come as "type=OS.unix=symlink", and the library gives up on such a line because of the second "=". */
    private fun odd(line: String): FTPFile? =
        MLSxEntryParser.parseEntry(line.replaceFirst(Regex("type=OS\\.[^;]*;", RegexOption.IGNORE_CASE), "type=other;"))?.apply { rawListing = line }

    private fun entries(c: Client, dir: Location): List<FTPFile> {
        // Going there first avoids every question of how the server reads spaces and dashes in a name.
        c.must(c.changeWorkingDirectory(path(dir)), dir)
        fun read(hidden: Boolean): Array<FTPFile> {
            c.listHiddenFiles = hidden
            val l = if (c.facts) c.mlistDir() else c.listFiles()
            c.must(FTPReply.isPositiveCompletion(c.replyCode), dir)
            return l
        }
        var l = if (c.facts || !c.dashA) read(false) else try { read(true) } catch (_: Refused) { emptyArray() }
        // With hidden files there is always at least "." in the answer, unless the option isn't understood.
        if (!c.facts && c.dashA && l.isEmpty()) { l = read(false); if (l.isNotEmpty()) c.dashA = false }
        return l.filterNotNull().mapNotNull { if (it.isValid) it else if (c.facts) odd(it.rawListing.orEmpty()) else null }.filter { Location.isSafeName(it.name.orEmpty()) }
    }

    override fun list(dir: Location, onBatch: (List<Entry>) -> Unit) = onBatch(run(dir) { c -> entries(c, dir).map { entry(c, dir.child(it.name), it) } })

    override fun stat(location: Location): Entry? = run(location) { find(it, location) }

    private fun find(c: Client, l: Location): Entry? {
        if (l.isRoot) return Entry(l, true)
        if (c.facts) {
            val f = c.mlistFile(path(l))
            if (f != null && !f.isDirectory) return entry(c, l, f)
            if (f == null && c.replyCode == 550) return null
        }
        // Without facts, a file is something that has a size.
        val size = if (c.facts) null else c.getSize(path(l))?.trim()?.toLongOrNull()
        if (size != null) return Entry(l, false, size, c.getModificationTime(path(l))?.let { t -> runCatching { MLSxEntryParser.parseGMTdateTime(t.trim())?.timeInMillis }.getOrNull() } ?: 0)
        if (!c.facts && c.replyCode == 550 && !c.changeWorkingDirectory(path(l))) return null
        // Only the listing tells whether a folder is really a link to one. Asked directly, servers pass off
        // the one as the other, and deleting it would then empty the folder behind the link.
        val up = l.parent!!
        if (!c.changeWorkingDirectory(path(up))) return if (c.changeWorkingDirectory(path(l))) Entry(l, true) else null
        return entries(c, up).find { it.name == l.name }?.let { entry(c, l, it) }
    }

    private fun reading(l: Location, from: Long): InputStream = lend(l, true) { c, pool ->
        c.restartOffset = from
        val s = c.retrieveFileStream(path(l)) ?: run { c.must(false, l); throw IOException() }
        object : InputStream() {
            private var ended = false
            private var closed = false
            private val one = ByteArray(1)
            override fun read() = if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (ended) return -1
                val n = s.read(b, off, len)
                if (n < 0) {
                    ended = true
                    // A dropped connection can look like the end of the file. Only the server knows.
                    var fine = false
                    try { s.close(); fine = c.completePendingCommand() } finally { closed = true; pool.give(c, fine) }
                    if (!fine) throw IOException("The server stopped sending “${l.name}”.")
                }
                return n
            }
            override fun close() {
                if (closed) return
                closed = true
                // Stopping halfway leaves the two sides out of step on some servers, so this one is not used again.
                pool.give(c, false)
            }
        }
    }

    override fun input(location: Location): InputStream = reading(location, 0)

    override fun output(location: Location): OutputStream = lend(location, true) { c, pool ->
        // Some servers write over the old content and leave the rest of a longer file in place.
        if (find(c, location)?.let { !it.isLink && !it.isDir && it.size > 0 } == true) c.must(c.deleteFile(path(location)), location)
        val s = c.storeFileStream(path(location)) ?: run { c.must(false, location); throw IOException() }
        object : OutputStream() {
            private var closed = false
            private var failed = false
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
            override fun write(b: ByteArray, off: Int, len: Int) = try { s.write(b, off, len) } catch (e: IOException) { failed = true; throw e }
            override fun flush() = s.flush()
            override fun close() {
                if (closed) return
                closed = true
                var fine = false
                try {
                    if (!failed) { s.close(); fine = c.completePendingCommand() }
                    if (!fine) throw IOException(if (failed || !c.isConnected) "The connection to the server was lost." else "The server did not take “${location.name}”: ${said(c)}")
                } finally {
                    pool.give(c, fine)
                }
            }
        }
    }

    override fun open(location: Location, write: Boolean): FileHandle {
        val e = stat(location) ?: throw NotFoundException(location)
        if (e.isDir) throw IOException("“${location.name}” is a folder.")
        if (!write) return StreamHandle(e.size) { reading(location, it) }
        return EditedCopy(e.size, temp(), { f -> input(location).use { i -> f.outputStream().use { i.copyTo(it) } } }) { f -> replace(location, f) }
    }

    /** The old file stays until the new one is complete. */
    private fun replace(l: Location, f: File) {
        val part = l.parent!!.child(Transfer.partName(l.name))
        val aside = l.parent!!.child(".${l.name}.fwxold")
        try {
            f.inputStream().use { i -> output(part).use { i.copyTo(it) } }
            if (stat(part)?.size != f.length()) throw IOException("“${l.name}” did not arrive completely.")
            val there = stat(l)
            if (there?.isLink == true) { delete(part, false); return f.inputStream().use { i -> output(l).use { i.copyTo(it) } } }
            if (there != null) { stat(aside)?.let { delete(aside, false) }; rename(l, aside) }
            try {
                rename(part, l)
            } catch (e: IOException) {
                if (there != null) rename(aside, l)
                throw e
            }
            if (there != null) runCatching { delete(aside, false) }
        } catch (e: IOException) {
            runCatching { delete(part, false) }
            throw e
        }
    }

    override fun mkdir(location: Location) = run(location) { c ->
        if (find(c, location) != null) throw ExistsException(location)
        c.must(c.makeDirectory(path(location)), location.parent!!)
    }

    override fun rename(from: Location, to: Location) {
        if (from.authority != to.authority) throw IOException("These are on different servers.")
        run(from) { c ->
            if (find(c, to) != null) throw ExistsException(to)
            c.must(c.rename(path(from), path(to)), from)
        }
    }

    override fun delete(location: Location, isDir: Boolean) = run(location) { c ->
        c.must(if (isDir) c.removeDirectory(path(location)) else c.deleteFile(path(location)), location)
    }

    /** Not every server can do this, and a wrong date is better than a failed copy. */
    override fun setModified(location: Location, time: Long) = run(location) { c ->
        val stamp = SimpleDateFormat("yyyyMMddHHmmss", Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(time))
        c.setTime?.let { c.sendCommand(it, "$stamp ${path(location)}") }
        Unit
    }

    override fun keepsTimes(location: Location) = run(location) { it.facts && it.setTime != null }
}
