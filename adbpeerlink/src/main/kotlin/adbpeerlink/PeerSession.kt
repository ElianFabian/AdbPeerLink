package adbpeerlink

import adbpeerlink.transport.PeerSession as TransportPeerSession
import java.io.Closeable

/** A full-duplex byte stream. Closing it releases only this session. */
class PeerSession internal constructor(private val session: TransportPeerSession) : Closeable {
    val remotePeer: Peer = session.remotePeer.toAndroidPeer()

    @Deprecated("Use remotePeer", ReplaceWith("remotePeer"))
    val peer: Peer get() = remotePeer

    /** Returns the number of bytes read, or -1 at end of stream. */
    suspend fun read(buffer: ByteArray, offset: Int = 0, length: Int = buffer.size - offset): Int =
        session.read(buffer, offset, length)

    /** Reads [size] bytes or throws EOFException if the stream ends first. */
    suspend fun readExactly(size: Int): ByteArray = session.readExactly(size)

    /** Writes the requested bytes. The receiver may see them in multiple reads. */
    suspend fun write(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset) =
        session.write(bytes, offset, length)

    override fun close() = session.close()
}
