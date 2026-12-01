package adbpeerlink.transport

import java.io.Closeable
import java.io.DataInputStream
import java.net.Socket
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** A full-duplex byte stream. Closing it releases only this session. */
class PeerSession internal constructor(
    val remotePeer: Peer,
    private val socket: Socket,
    private val release: (Socket) -> Unit,
) : Closeable {
    @Deprecated("Use remotePeer", ReplaceWith("remotePeer"))
    val peer: Peer get() = remotePeer

    private val input = DataInputStream(socket.getInputStream())
    private val output = socket.getOutputStream()

    /** Blocking stream for adapters. Use one reader and close the session to unblock I/O. */
    val inputStream: java.io.InputStream get() = input

    /** Blocking stream for adapters. Serialize writes and close the session to release it. */
    val outputStream: java.io.OutputStream get() = output
    private val readLock = Mutex()
    private val writeLock = Mutex()

    /** Returns the number of bytes read, or -1 at end of stream. */
    suspend fun read(buffer: ByteArray, offset: Int = 0, length: Int = buffer.size - offset): Int =
        readLock.withLock {
            socketOperation(::close) { input.read(buffer, offset, length) }
        }

    /** Reads [size] bytes or throws EOFException if the stream ends first. */
    suspend fun readExactly(size: Int): ByteArray {
        require(size >= 0) { "Size must be non-negative" }
        return readLock.withLock {
            socketOperation(::close) { ByteArray(size).also { input.readFully(it) } }
        }
    }

    /** Writes the requested bytes. The receiver may see them in multiple reads. */
    suspend fun write(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset) {
        writeLock.withLock {
            socketOperation(::close) { output.write(bytes, offset, length) }
        }
    }

    override fun close() = release(socket)
}
