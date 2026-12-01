package adbpeerlink.transport

import adbpeerlink.transport.Wire.readPeer
import adbpeerlink.transport.Wire.writePeer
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

class RelayPeerLink private constructor(
    override val localPeer: Peer,
    private val address: InetSocketAddress,
    private val token: String,
    private val control: Socket,
    private val capability: String,
    private val input: DataInputStream,
) : PeerLink {
    private val withMetadata = localPeer.metadata != null
    private val lock = Any()
    private var closed = false
    private val sockets = mutableSetOf<Socket>()
    private val offers = Channel<String>(Wire.MAX_STREAMS)
    private val directory = MutableStateFlow<List<Peer>>(emptyList())
    override val peers = directory.asStateFlow()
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
                            val snapshot = List(count) { input.readPeer(withMetadata) }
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

    override suspend fun awaitDisconnected() = disconnected.await()

    suspend fun reportTestReady() = readinessLock.withLock {
        if (!reportedReady) {
            socketOperation(::close) { control.getOutputStream().write(Wire.TEST_READY) }
            reportedReady = true
        }
    }

    suspend fun reportTestResult(passed: Boolean) = readinessLock.withLock {
        socketOperation(::close) {
            control.getOutputStream().write(if (passed) Wire.TEST_PASSED else Wire.TEST_FAILED)
        }
    }

    override suspend fun connect(peerId: String): PeerSession = open(Wire.OPEN, peerId)

    override suspend fun accept(): PeerSession {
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
                val peer = streamInput.readPeer(withMetadata)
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
        suspend fun connect(endpoint: RelayEndpoint, peer: Peer): RelayPeerLink {
            val token = endpoint.token
            Wire.validateToken(token)
            val address = InetSocketAddress(endpoint.host, endpoint.port)
            return onSocket { socket ->
                socket.connect(address, Wire.HANDSHAKE_TIMEOUT_MS)
                socket.tcpNoDelay = true
                socket.soTimeout = Wire.HANDSHAKE_TIMEOUT_MS
                val output = DataOutputStream(socket.getOutputStream())
                val input = DataInputStream(socket.getInputStream().buffered())
                val withMetadata = peer.metadata != null
                output.writeByte(if (withMetadata) Wire.LINK_METADATA_VERSION else Wire.LINK_VERSION)
                output.writeUTF(token)
                output.writePeer(peer, withMetadata)
                output.flush()
                when (input.readUnsignedByte()) {
                    Wire.ACCEPTED -> Unit
                    Wire.ERROR -> throw ProtocolException(input.readUTF())
                    else -> throw ProtocolException("Unexpected relay handshake")
                }
                val capability = input.readUTF()
                socket.soTimeout = 0
                RelayPeerLink(peer, address, token, socket, capability, input)
            }
        }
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

internal suspend fun <T> socketOperation(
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
