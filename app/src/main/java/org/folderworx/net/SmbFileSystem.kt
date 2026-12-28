package org.folderworx.net

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msdtyp.FileTime
import com.hierynomus.mserref.NtStatus
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.msfscc.fileinformation.FileAllInformation
import com.hierynomus.msfscc.fileinformation.FileBasicInformation
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.common.SMBRuntimeException
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.File
import com.rapid7.client.dcerpc.mssrvs.ServerService
import com.rapid7.client.dcerpc.transport.SMBTransportFactories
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
import java.util.EnumSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** Windows and Samba shares, SMB 2 and 3. The first part of a path is the share's name. */
class SmbFileSystem(private val servers: ServerDirectory, private val timeout: Long = 30) : FileSystem {
    private val client by lazy {
        SMBClient(SmbConfig.builder().withTimeout(timeout, TimeUnit.SECONDS).withSoTimeout(60, TimeUnit.SECONDS).withDfsEnabled(true).build())
    }
    private val sessions = ConcurrentHashMap<String, Session>()
    private val locks = ConcurrentHashMap<String, Any>()

    fun forget(id: String) { sessions.remove(id)?.let { s -> runCatching { s.connection.close(true) } } }

    private fun session(id: String): Session = synchronized(locks.getOrPut(id) { Any() }) {
        sessions[id]?.let { if (it.connection.isConnected) return it else forget(id) }
        val server = servers.find(id) ?: throw ServerGone()
        val secrets = if (server.isGuest) Secrets() else servers.secrets(server) ?: throw PasswordNeeded(server, false)
        SftpFileSystem.ensureProvider()
        val connection = try {
            client.connect(server.host, server.port)
        } catch (e: Exception) {
            throw unreachable(server, e)
        }
        val who = if (server.isGuest) AuthenticationContext.guest()
        else AuthenticationContext(server.user, secrets.password.toCharArray(), server.domain)
        try {
            connection.authenticate(who).also {
                // Guests have no secret to sign with. Old servers, many routers among them, refuse what a guest signs.
                if (it.isGuest || it.isAnonymous) it.sessionContext.apply { setSessionKey(null); setSigningKey(null) }
                sessions[id] = it
            }
        } catch (e: Exception) {
            runCatching { connection.close(true) }
            throw when ((e as? SMBApiException)?.status) {
                NtStatus.STATUS_LOGON_FAILURE, NtStatus.STATUS_ACCESS_DENIED -> PasswordNeeded(server, true)
                NtStatus.STATUS_ACCOUNT_DISABLED -> IOException("The account “${server.user}” is disabled on ${server.name}.", e)
                NtStatus.STATUS_PASSWORD_EXPIRED -> IOException("The password for “${server.user}” has expired.", e)
                null -> unreachable(server, e)
                else -> IOException("${server.name} refused to sign in: ${(e as SMBApiException).status}", e)
            }
        }
    }

    private fun shareName(l: Location) = l.path.drop(1).substringBefore('/')
    private fun inner(l: Location) = l.path.drop(1).substringAfter('/', "").replace('/', '\\')

    private fun share(session: Session, l: Location): DiskShare =
        session.connectShare(shareName(l)) as? DiskShare ?: throw IOException("“${shareName(l)}” is not a folder share.")

    private fun <T> run(l: Location, block: (Session) -> T): T {
        val s = session(l.authority)
        return try {
            translate(l) { block(s) }
        } catch (e: IOException) {
            if (s.connection.isConnected) throw e
            sessions.remove(l.authority, s)
            translate(l) { block(session(l.authority)) }
        }
    }

    private fun <T> onShare(l: Location, block: (DiskShare, String) -> T): T {
        if (l.isRoot) throw IOException("Choose a share first.")
        return run(l) { block(share(it, l), inner(l)) }
    }

    private inline fun <T> translate(l: Location, block: () -> T): T = try {
        block()
    } catch (e: SMBApiException) {
        throw when (e.status) {
            NtStatus.STATUS_OBJECT_NAME_NOT_FOUND, NtStatus.STATUS_OBJECT_PATH_NOT_FOUND, NtStatus.STATUS_NO_SUCH_FILE,
            NtStatus.STATUS_NOT_FOUND, NtStatus.STATUS_DELETE_PENDING -> NotFoundException(l)
            NtStatus.STATUS_BAD_NETWORK_NAME -> IOException("There is no share called “${shareName(l)}”.", e)
            NtStatus.STATUS_ACCESS_DENIED -> AccessException("The server does not allow this for “${l.name}”.")
            NtStatus.STATUS_OBJECT_NAME_COLLISION -> ExistsException(l)
            NtStatus.STATUS_SHARING_VIOLATION -> IOException("“${l.name}” is in use on the server.", e)
            NtStatus.STATUS_DIRECTORY_NOT_EMPTY -> IOException("The folder “${l.name}” is not empty.", e)
            NtStatus.STATUS_DISK_FULL -> IOException("The server is full.", e)
            NtStatus.STATUS_OBJECT_NAME_INVALID -> IOException("The server can’t use the name “${l.name}”.", e)
            else -> IOException("The server reported ${e.status} for “${l.name}”.", e)
        }
    } catch (e: SMBRuntimeException) {
        throw IOException("Lost the connection to the server.", e)
    }

    override fun list(dir: Location, onBatch: (List<Entry>) -> Unit) {
        if (dir.isRoot) return onBatch(shares(dir))
        onShare(dir) { share, path ->
            onBatch(share.list(path).filter { Location.isSafeName(it.fileName) }.map { i ->
                val isDir = has(i.fileAttributes, FileAttributes.FILE_ATTRIBUTE_DIRECTORY)
                Entry(
                    dir.child(i.fileName), isDir, if (isDir) 0 else i.endOfFile, i.lastWriteTime.toEpochMillis(),
                    has(i.fileAttributes, FileAttributes.FILE_ATTRIBUTE_REPARSE_POINT),
                )
            })
        }
    }

    private fun shares(root: Location): List<Entry> {
        val named = servers.find(root.authority)?.start.orEmpty().trim('/').substringBefore('/')
        val found = try {
            run(root) { s ->
                ServerService(SMBTransportFactories.SRVSVC.getTransport(s)).shares1
                    // The low bits are the kind of share, 0 being a folder. Hidden ones end in "$".
                    .filter { it.type and 0xffff == 0 && !it.netName.endsWith("$") }.map { it.netName }
            }
        } catch (e: ConnectionQuestion) {
            throw e
        } catch (e: Exception) {
            if (named.isEmpty()) throw IOException("This server does not show its shares. Edit it and enter the share’s name as the start folder.", e)
            emptyList()
        }
        return (found + listOf(named).filter { it.isNotEmpty() && it !in found }).filter(Location::isSafeName).map { Entry(root.child(it), true) }
    }

    private fun has(bits: Long, a: FileAttributes) = bits and a.value != 0L

    override fun stat(location: Location): Entry? {
        if (location.isRoot) return Entry(location, true)
        return try {
            onShare(location) { share, path ->
                if (path.isEmpty()) return@onShare Entry(location, true)
                val i: FileAllInformation = share.getFileInformation(path)
                val isDir = i.standardInformation.isDirectory
                Entry(location, isDir, if (isDir) 0 else i.standardInformation.endOfFile, i.basicInformation.lastWriteTime.toEpochMillis())
            }
        } catch (_: NotFoundException) {
            null
        }
    }

    private fun openFile(share: DiskShare, path: String, access: Set<AccessMask>, how: SMB2CreateDisposition): File = share.openFile(
        path, access, EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL), SMB2ShareAccess.ALL, how, EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE),
    )

    /** Says goodbye only while somebody is listening. Otherwise it would wait for an answer until the timeout. */
    private fun File.finish() {
        if (diskShare.treeConnect.session.connection.isConnected) close() else throw IOException("Lost the connection to the server.")
    }

    override fun open(location: Location, write: Boolean): FileHandle {
        val access = if (write) EnumSet.of(AccessMask.GENERIC_READ, AccessMask.GENERIC_WRITE) else EnumSet.of(AccessMask.GENERIC_READ)
        val file = onShare(location) { s, p -> openFile(s, p, access, SMB2CreateDisposition.FILE_OPEN) }
        return object : FileHandle {
            override fun size() = translate(location) { file.fileInformation.standardInformation.endOfFile }
            override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int) = translate(location) { file.read(buffer, position, offset, length) }
            override fun write(position: Long, buffer: ByteArray, offset: Int, length: Int) = translate(location) {
                var n = 0
                while (n < length) n += file.write(buffer, position + n, offset + n, length - n).toInt()
            }
            override fun truncate(size: Long) = translate(location) { file.setLength(size) }
            override fun sync() = translate(location) { file.flush() }
            override fun close() = translate(location) { file.finish() }
        }
    }

    override fun input(location: Location): InputStream {
        val file = onShare(location) { s, p -> openFile(s, p, EnumSet.of(AccessMask.GENERIC_READ), SMB2CreateDisposition.FILE_OPEN) }
        return object : FilterInputStream(file.inputStream) {
            override fun read(b: ByteArray, off: Int, len: Int) = translate(location) { super.read(b, off, len) }
            override fun close() { runCatching { super.close() }; translate(location) { file.finish() } }
        }
    }

    override fun output(location: Location): OutputStream {
        val file = onShare(location) { s, p -> openFile(s, p, EnumSet.of(AccessMask.GENERIC_WRITE), SMB2CreateDisposition.FILE_OVERWRITE_IF) }
        return object : FilterOutputStream(file.outputStream) {
            override fun write(b: ByteArray, off: Int, len: Int) = translate(location) { out.write(b, off, len) }
            override fun close() = translate(location) { try { if (file.diskShare.treeConnect.session.connection.isConnected) out.close() } finally { file.finish() } }
        }
    }

    override fun mkdir(location: Location) {
        if (stat(location) != null) throw ExistsException(location)
        onShare(location) { s, p -> s.mkdir(p) }
    }

    override fun rename(from: Location, to: Location) {
        if (from.authority != to.authority || shareName(from) != shareName(to)) throw IOException("These are on different shares.")
        if (inner(from).isEmpty() || inner(to).isEmpty()) throw IOException("Shares can’t be renamed.")
        onShare(from) { s, p ->
            s.open(p, EnumSet.of(AccessMask.DELETE, AccessMask.FILE_READ_ATTRIBUTES), null, SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_OPEN, null).use {
                it.rename(inner(to), false)
            }
        }
    }

    override fun delete(location: Location, isDir: Boolean) = onShare(location) { s, p ->
        if (p.isEmpty()) throw IOException("Shares can’t be deleted.")
        if (isDir) s.rmdir(p, false) else s.rm(p)
    }

    override fun setModified(location: Location, time: Long) = onShare(location) { s, p ->
        val keep = FileBasicInformation.DONT_SET
        s.setFileInformation(p, FileBasicInformation(keep, keep, FileTime.ofEpochMillis(time), keep, 0))
    }

    override fun freeSpace(location: Location): Long? =
        if (location.isRoot) null else runCatching { onShare(location) { s, _ -> s.shareInformation.callerFreeSpace } }.getOrNull()

    override fun copyWithin(from: Location, to: Location): Boolean {
        if (from.authority != to.authority || shareName(from) != shareName(to)) return false
        return try {
            onShare(from) { s, p ->
                openFile(s, p, EnumSet.of(AccessMask.GENERIC_READ), SMB2CreateDisposition.FILE_OPEN).use { source ->
                    openFile(s, inner(to), EnumSet.of(AccessMask.GENERIC_READ, AccessMask.GENERIC_WRITE), SMB2CreateDisposition.FILE_OVERWRITE_IF).use { source.remoteCopyTo(it) }
                }
            }
            true
        } catch (_: IOException) {
            false // Not every server can; the ordinary way always works.
        }
    }
}
