package adbpeerlink

import adbpeerlink.Wire.readPeer
import adbpeerlink.Wire.writePeer
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ProtocolException
import java.net.Socket
import kotlin.concurrent.thread
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class PeerSession internal constructor(
    val remotePeer: Peer,
    private val socket: Socket,
    private val release: (Socket) -> Unit,
) : Closeable {
    @Deprecated("Use remotePeer", ReplaceWith("remotePeer"))
    val peer: Peer get() = remotePeer

    private val input = DataInputStream(socket.getInputStream())
    private val output = socket.getOutputStream()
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

    suspend fun write(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset) {
        writeLock.withLock {
            socketOperation(::close) { output.write(bytes, offset, length) }
        }
    }

    override fun close() = release(socket)
}

class PeerLink private constructor(
    private val address: InetSocketAddress,
    private val token: String,
    private val control: Socket,
    private val capability: String,
    private val input: DataInputStream,
) : Closeable {
    private val lock = Any()
    private var closed = false
    private val sockets = mutableSetOf<Socket>()
    private val offers = Channel<String>(Wire.MAX_STREAMS)
    private val directory = MutableStateFlow<List<Peer>>(emptyList())
    val peers = directory.asStateFlow()
    private val disconnected = CompletableDeferred<Unit>()
    private val readinessLock = Mutex()
    private var reportedReady = false

    init {
        thread(isDaemon = true, name = "peer-link-directory") {
            try {
                while (true) {
                    when (input.readUnsignedByte()) {
                        Wire.PEERS -> {
                            val count = input.readUnsignedByte()
                            if (count >= Wire.MAX_PEERS) throw ProtocolException("Invalid peer count")
                            val snapshot = List(count) { input.readPeer() }
                            synchronized(lock) { if (!closed) directory.value = snapshot }
                        }
                        Wire.OFFER -> offers.trySend(input.readUTF())
                        else -> throw ProtocolException("Unexpected peer link event")
                    }
                }
            } catch (_: IOException) {
                // A lost directory connection terminates this link and its sessions.
            } finally {
                close()
            }
        }
    }

    suspend fun awaitDisconnected() = disconnected.await()

    internal suspend fun reportTestReady() = readinessLock.withLock {
        if (!reportedReady) {
            socketOperation(::close) { control.getOutputStream().write(Wire.TEST_READY) }
            reportedReady = true
        }
    }

    internal suspend fun reportTestResult(passed: Boolean) = readinessLock.withLock {
        socketOperation(::close) {
            control.getOutputStream().write(if (passed) Wire.TEST_PASSED else Wire.TEST_FAILED)
        }
    }

    suspend fun connect(peerId: String): PeerSession = open(Wire.OPEN, peerId)

    suspend fun accept(): PeerSession {
        while (true) {
            val offer = offers.receive()
            try {
                return open(Wire.ACCEPT, offer)
            } catch (_: ExpiredOffer) {
                // The initiating side may have stopped waiting before this accept.
            }
        }
    }

    private suspend fun open(action: Int, argument: String): PeerSession =
        onSocket(::release) { socket ->
            synchronized(lock) {
                if (closed) throw IOException("Peer link is closed")
                sockets.add(socket)
            }
            try {
                socket.connect(address, Wire.HANDSHAKE_TIMEOUT_MS)
                socket.tcpNoDelay = true
                socket.soTimeout = Wire.HANDSHAKE_TIMEOUT_MS * 2
                val output = DataOutputStream(socket.getOutputStream())
                val streamInput = DataInputStream(socket.getInputStream())
                output.writeByte(Wire.STREAM_VERSION)
                output.writeUTF(token)
                output.writeUTF(capability)
                output.writeByte(action)
                output.writeUTF(argument)
                output.flush()
                when (streamInput.readUnsignedByte()) {
                    Wire.ACCEPTED -> Unit
                    Wire.ERROR -> throw IOException(streamInput.readUTF())
                    Wire.OFFER_EXPIRED -> throw ExpiredOffer()
                    else -> throw ProtocolException("Unexpected session response")
                }
                val peer = streamInput.readPeer()
                socket.soTimeout = 0
                PeerSession(peer, socket, ::release)
            } catch (failure: Exception) {
                release(socket)
                throw failure
            }
        }

    private fun release(socket: Socket) {
        synchronized(lock) { sockets.remove(socket) }
        socket.close()
    }

    override fun close() {
        val active = synchronized(lock) {
            if (closed) return
            closed = true
            directory.value = emptyList()
            sockets.toList().also { sockets.clear() }
        }
        offers.cancel()
        try {
            control.close()
            active.forEach { it.close() }
        } finally {
            disconnected.complete(Unit)
        }
    }

    private class ExpiredOffer : IOException("Stream offer expired")

    companion object {
        suspend fun connectToRelay(endpoint: RelayEndpoint, peer: Peer): PeerLink =
            connectToRelay(endpoint.port, endpoint.token, peer, endpoint.host)

        suspend fun connectToRelay(
            port: Int,
            token: String,
            peer: Peer,
            host: String = "127.0.0.1",
        ): PeerLink {
            Wire.validateToken(token)
            val address = InetSocketAddress(host, port)
            return onSocket { socket ->
                socket.connect(address, Wire.HANDSHAKE_TIMEOUT_MS)
                socket.tcpNoDelay = true
                socket.soTimeout = Wire.HANDSHAKE_TIMEOUT_MS
                val output = DataOutputStream(socket.getOutputStream())
                val input = DataInputStream(socket.getInputStream().buffered())
                output.writeByte(Wire.LINK_VERSION)
                output.writeUTF(token)
                output.writePeer(peer)
                output.flush()
                when (input.readUnsignedByte()) {
                    Wire.ACCEPTED -> Unit
                    Wire.ERROR -> throw ProtocolException(input.readUTF())
                    else -> throw ProtocolException("Unexpected relay handshake")
                }
                val capability = input.readUTF()
                socket.soTimeout = 0
                PeerLink(address, token, socket, capability, input)
            }
        }

        @Deprecated("Use connectToRelay", ReplaceWith("connectToRelay(port, token, peer, host)"))
        suspend fun join(
            port: Int,
            token: String,
            peer: Peer,
            host: String = "127.0.0.1",
        ): PeerLink = connectToRelay(port, token, peer, host)
    }
}

private suspend fun <T> onSocket(
    closeSocket: (Socket) -> Unit = Socket::close,
    action: (Socket) -> T,
): T {
    val socket = Socket()
    return socketOperation({ closeSocket(socket) }) {
        try {
            action(socket)
        } catch (failure: Exception) {
            closeSocket(socket)
            throw failure
        }
    }
}

private suspend fun <T> socketOperation(
    onCancel: () -> Unit,
    action: () -> T,
): T = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { onCancel() }
    Dispatchers.IO.dispatch(EmptyCoroutineContext) {
        if (continuation.isActive) {
            try {
                continuation.resume(action())
            } catch (failure: Exception) {
                continuation.resumeWithException(failure)
            }
        }
    }
}
