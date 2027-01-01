package org.folderworx.desktop

import java.io.File
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE

/** Starting the app again shows the window that is already there, as only one copy can talk to other devices. */
class OneCopy(private val folder: File) {
    private val socket = File(folder, "running")
    private var lock: Any? = null

    /** False if another copy is running. It has been told to show [place]. */
    fun claim(place: String, show: (String) -> Unit): Boolean {
        folder.makePrivateFolder()
        val l = try { FileChannel.open(File(folder, "lock").toPath(), CREATE, WRITE).tryLock() } catch (_: IOException) { return true }
        if (l == null) return !runCatching { SocketChannel.open(UnixDomainSocketAddress.of(socket.toPath())).use { it.write(ByteBuffer.wrap(place.toByteArray())) } }.isSuccess
        lock = l
        runCatching {
            socket.delete()
            val door = ServerSocketChannel.open(StandardProtocolFamily.UNIX).bind(UnixDomainSocketAddress.of(socket.toPath()))
            Thread({ while (true) runCatching { door.accept().use { s -> show(Channels.newInputStream(s).readNBytes(10_000).decodeToString()) } }.onFailure { if (!door.isOpen) return@Thread } }, "other copies").apply { isDaemon = true }.start()
        }
        return true
    }
}
