package org.folderworx.net

import net.schmizz.keepalive.KeepAliveProvider
import com.hierynomus.sshj.key.KeyAlgorithms
import com.hierynomus.sshj.transport.mac.Macs
import net.schmizz.sshj.DefaultConfig
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.sftp.FileAttributes
import net.schmizz.sshj.sftp.FileMode
import net.schmizz.sshj.sftp.OpenMode
import net.schmizz.sshj.sftp.RemoteFile
import net.schmizz.sshj.sftp.Response.StatusCode
import net.schmizz.sshj.sftp.SFTPClient
import net.schmizz.sshj.sftp.SFTPException
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import net.schmizz.sshj.userauth.UserAuthException
import net.schmizz.sshj.userauth.method.AuthKeyboardInteractive
import net.schmizz.sshj.userauth.method.AuthPassword
import net.schmizz.sshj.userauth.method.PasswordResponseProvider
import net.schmizz.sshj.userauth.password.PasswordUtils
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.folderworx.vfs.AccessException
import org.folderworx.vfs.Entry
import org.folderworx.vfs.ExistsException
import org.folderworx.vfs.FileHandle
import org.folderworx.vfs.FileSystem
import org.folderworx.vfs.Location
import org.folderworx.vfs.NotFoundException
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Security
import java.util.Base64
import java.util.EnumSet
import java.util.concurrent.ConcurrentHashMap

class SftpFileSystem(private val servers: ServerDirectory) : FileSystem {
    private class Connection(val ssh: SSHClient, val sftp: SFTPClient, val home: String) {
        val alive get() = ssh.isConnected && ssh.isAuthenticated
        fun close() { runCatching { sftp.close() }; runCatching { ssh.disconnect() } }
    }

    private val connections = ConcurrentHashMap<String, Connection>()
    private val locks = ConcurrentHashMap<String, Any>()

    fun forget(id: String) { connections.remove(id)?.close() }
    fun home(id: String): Location = Location(Location.SFTP, id, connection(id).home)

    private fun connection(id: String): Connection = synchronized(locks.getOrPut(id) { Any() }) {
        connections[id]?.let { if (it.alive) return it else forget(id) }
        val server = servers.find(id) ?: throw ServerGone()
        connect(server).also { connections[id] = it }
    }

    private fun connect(server: Server): Connection {
        ensureProvider()
        val secrets = servers.secrets(server) ?: throw PasswordNeeded(server, false)
        val config = DefaultConfig().apply {
            keepAliveProvider = KeepAliveProvider.KEEP_ALIVE
            // Servers from before 2017 may have nothing newer. These come last, so they are only used where there is no other way.
            keyAlgorithms = keyAlgorithms + KeyAlgorithms.SSHRSA()
            macFactories = macFactories + Macs.HMACSHA1()
        }
        val ssh = SSHClient(config).apply {
            connectTimeout = 10_000
            timeout = 30_000
        }
        var question: ConnectionQuestion? = null
        ssh.addHostKeyVerifier(object : HostKeyVerifier {
            override fun verify(hostname: String, port: Int, key: PublicKey): Boolean {
                val seen = fingerprint(key)
                question = when (server.hostKey) {
                    seen -> null
                    null -> HostKeyUnknown(server, seen)
                    else -> HostKeyChanged(server, seen)
                }
                return question == null
            }
            override fun findExistingAlgorithms(hostname: String, port: Int) = emptyList<String>()
        })
        try {
            ssh.connect(server.host, server.port)
            ssh.connection.keepAlive.keepAliveInterval = 30
            if (server.useKey) {
                val finder = PasswordUtils.createOneOff(secrets.password.toCharArray()).takeIf { secrets.password.isNotEmpty() }
                val keys = try {
                    ssh.loadKeys(secrets.privateKey, null, finder).also { it.private }
                } catch (e: IOException) {
                    throw IOException("The private key for ${server.name} could not be read. Check the key and its passphrase.", e)
                }
                ssh.authPublickey(server.user, keys)
            } else {
                val password = PasswordUtils.createOneOff(secrets.password.toCharArray())
                val again = PasswordUtils.createOneOff(secrets.password.toCharArray())
                ssh.auth(server.user, AuthPassword(password), AuthKeyboardInteractive(PasswordResponseProvider(again)))
            }
            val sftp = ssh.newSFTPClient()
            sftp.sftpEngine.timeoutMs = 30_000
            return Connection(ssh, sftp, Location.normalize(sftp.canonicalize(".")))
        } catch (e: Exception) {
            runCatching { ssh.disconnect() }
            question?.let { throw it }
            throw when (e) {
                is UserAuthException -> if (server.useKey) IOException("${server.name} did not accept this key for “${server.user}”.", e) else PasswordNeeded(server, true)
                is net.schmizz.sshj.common.SSHException -> unreachable(server, e)
                is IOException -> if (e.cause is IOException) e else unreachable(server, e)
                else -> unreachable(server, e)
            }
        }
    }

    /** Runs one operation. If the connection turns out to be dead, connects again and tries once more. */
    private fun <T> run(l: Location, block: (SFTPClient) -> T): T {
        val c = connection(l.authority)
        return try {
            translate(l) { block(c.sftp) }
        } catch (e: IOException) {
            if (c.alive) throw e
            connections.remove(l.authority, c)
            c.close()
            translate(l) { block(connection(l.authority).sftp) }
        }
    }

    private inline fun <T> translate(l: Location, block: () -> T): T = try {
        block()
    } catch (e: SFTPException) {
        throw when (e.statusCode) {
            StatusCode.NO_SUCH_FILE, StatusCode.NO_SUCH_PATH -> NotFoundException(l)
            StatusCode.PERMISSION_DENIED -> AccessException("The server does not allow this for “${l.name.ifEmpty { "/" }}”.")
            StatusCode.FILE_ALREADY_EXISTS -> ExistsException(l)
            StatusCode.NO_SPACE_ON_FILESYSTEM, StatusCode.QUOTA_EXCEEDED -> IOException("The server is full.", e)
            StatusCode.FAILURE -> IOException("The server could not do this with “${l.name}”.", e)
            else -> IOException(e.message ?: "The server reported an error.", e)
        }
    }

    override fun list(dir: Location, onBatch: (List<Entry>) -> Unit) = run(dir) { sftp ->
        val found = sftp.ls(dir.path).filter { Location.isSafeName(it.name) }.map { info ->
            val l = dir.child(info.name)
            val link = info.attributes.type == FileMode.Type.SYMLINK
            val a = if (link) runCatching { sftp.stat(l.path) }.getOrDefault(info.attributes) else info.attributes
            entry(l, a, link)
        }
        onBatch(found)
    }

    private fun entry(l: Location, a: FileAttributes, link: Boolean): Entry {
        val isDir = a.type == FileMode.Type.DIRECTORY
        return Entry(l, isDir, if (isDir) 0 else a.size, a.mtime * 1000, link)
    }

    override fun stat(location: Location): Entry? = try {
        run(location) { sftp ->
            val own = sftp.lstat(location.path)
            val link = own.type == FileMode.Type.SYMLINK
            entry(location, if (link) runCatching { sftp.stat(location.path) }.getOrDefault(own) else own, link)
        }
    } catch (_: NotFoundException) {
        null
    }

    override fun open(location: Location, write: Boolean): FileHandle {
        val modes = if (write) EnumSet.of(OpenMode.READ, OpenMode.WRITE) else EnumSet.of(OpenMode.READ)
        val file = run(location) { it.open(location.path, modes) }
        return object : FileHandle {
            override fun size() = translate(location) { file.length() }
            override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int) =
                translate(location) { file.read(position, buffer, offset, minOf(length, CHUNK)) }
            override fun write(position: Long, buffer: ByteArray, offset: Int, length: Int) = translate(location) {
                var n = 0
                while (n < length) {
                    val part = minOf(CHUNK, length - n)
                    file.write(position + n, buffer, offset + n, part)
                    n += part
                }
            }
            override fun truncate(size: Long) = translate(location) { file.setLength(size) }
            override fun close() = translate(location) { file.close() }
        }
    }

    // Whole files are read and written with many requests under way at once, or distance would make it crawl.
    override fun input(location: Location): InputStream {
        val file = run(location) { it.open(location.path) }
        return object : FilterInputStream(file.ReadAheadRemoteFileInputStream(32)) {
            override fun read(b: ByteArray, off: Int, len: Int) = translate(location) { super.read(b, off, len) }
            override fun close() { runCatching { super.close() }; file.close() }
        }
    }

    override fun output(location: Location): OutputStream {
        val file: RemoteFile = run(location) { it.open(location.path, EnumSet.of(OpenMode.WRITE, OpenMode.CREAT, OpenMode.TRUNC)) }
        return object : FilterOutputStream(file.RemoteFileOutputStream(0, 32)) {
            override fun write(b: ByteArray, off: Int, len: Int) = translate(location) {
                var n = 0
                while (n < len) {
                    val part = minOf(CHUNK, len - n)
                    out.write(b, off + n, part)
                    n += part
                }
            }
            // The last errors only show up here, so they must not be swallowed.
            override fun close() = translate(location) { try { out.flush(); out.close() } finally { file.close() } }
        }
    }

    override fun mkdir(location: Location) {
        if (stat(location) != null) throw ExistsException(location)
        run(location) { it.mkdir(location.path) }
    }

    override fun rename(from: Location, to: Location) {
        if (from.authority != to.authority) throw IOException("These are on different servers.")
        if (stat(to) != null) throw ExistsException(to)
        run(from) { it.rename(from.path, to.path) }
    }

    override fun delete(location: Location, isDir: Boolean) = run(location) { if (isDir) it.rmdir(location.path) else it.rm(location.path) }

    override fun setModified(location: Location, time: Long) = run(location) {
        it.setattr(location.path, FileAttributes.Builder().withAtimeMtime(time / 1000, time / 1000).build())
    }

    override fun copyRights(from: Location, to: Location) = run(from) {
        it.setattr(to.path, FileAttributes.Builder().withPermissions(it.stat(from.path).mode.permissionsMask).build())
    }

    companion object {
        /** The size every SFTP server has to accept. */
        private const val CHUNK = 32 * 1024

        /** The same form OpenSSH prints, so it can be compared by eye. */
        fun fingerprint(key: PublicKey): String {
            val blob = net.schmizz.sshj.common.Buffer.PlainBuffer().putPublicKey(key).compactData
            return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(blob))
        }

        /**
         * Android ships a cut-down provider that is also called "BC"; sshj needs the full one.
         * Adapted from SecurityProviderHelper in Material Files, Copyright (c) 2021 Hai Zhang, GPL-3.0.
         */
        @Synchronized
        fun ensureProvider() {
            if (Security.getProvider("BC") is BouncyCastleProvider) return
            Security.removeProvider("BC")
            Security.addProvider(BouncyCastleProvider())
        }
    }
}
