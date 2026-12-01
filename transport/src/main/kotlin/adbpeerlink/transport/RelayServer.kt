package adbpeerlink.transport

import adbpeerlink.transport.Wire.readPayload
import adbpeerlink.transport.Wire.readPeer
import adbpeerlink.transport.Wire.writePayload
import adbpeerlink.transport.Wire.writePeer
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ProtocolException
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class RelayServer(private val token: String = UUID.randomUUID().toString(), port: Int = 0) : Closeable {
    init {
        Wire.validateToken(token)
    }

    private val listener = ServerSocket(port, Wire.MAX_PEERS, InetAddress.getByName("127.0.0.1"))
    private val lock = Object()
    private val sockets = mutableSetOf<Socket>()
    private val peers = mutableMapOf<String, Session>()
    private var readyTestSessions = emptyMap<String, Session>()
    private val streams = mutableMapOf<String, Stream>()
    val port: Int = listener.localPort
    val endpoint = RelayEndpoint(listener.localPort, token)

    private val acceptor = thread(isDaemon = true, name = "relay-accept") {
        try {
            while (!listener.isClosed) {
                val socket = listener.accept()
                val admitted = synchronized(lock) {
                    !listener.isClosed && sockets.size < Wire.MAX_PEERS + Wire.MAX_STREAMS * 2 && sockets.add(socket)
                }
                if (admitted) {
                    thread(isDaemon = true, name = "relay-reader") { serve(socket) }
                } else {
                    socket.close()
                }
            }
        } catch (failure: IOException) {
            if (!listener.isClosed) throw failure
        } finally {
            close()
        }
    }

    fun awaitClosed() = acceptor.join()

    fun disconnectPeer(peerId: String) {
        synchronized(lock) {
            val session = peers[peerId] ?: return
            session.close()
            removeSession(session)
        }
    }

    fun isPeerRegistered(peerId: String): Boolean = synchronized(lock) { peerId in peers }

    fun awaitAppPeers(expected: Set<String>, timeoutMillis: Long) {
        awaitTestState(timeoutMillis, "Timed out waiting for Android app peers: ") {
            expected.filterNot(peers::containsKey)
        }
    }

    fun awaitTestReady(expected: Set<String>, timeoutMillis: Long) {
        awaitTestState(timeoutMillis, "Timed out waiting for test peers: ") {
            expected.mapNotNull { peerId ->
                val session = peers[peerId]
                when {
                    session?.testResult == false && !session.testReady -> throw IOException("Android test setup failed: peer $peerId failed during preparation")
                    session == null -> "$peerId did not register or disconnected"
                    !session.testReady -> "$peerId registered but did not report ready"
                    else -> null
                }
            }.also { waiting ->
                if (waiting.isEmpty()) readyTestSessions = expected.associateWith(peers::getValue)
            }
        }
    }

    fun awaitTestResult(expected: Set<String>, timeoutMillis: Long) {
        awaitTestState(timeoutMillis, "Timed out waiting for test results from ") {
            expected.mapNotNull { peerId ->
                val session = readyTestSessions.getValue(peerId)
                if (peers[peerId] !== session) throw IOException("Android test interrupted: peer $peerId disconnected")
                when (session.testResult) {
                    false -> throw IOException("Android test failed: peer $peerId failed. Check its test service logs.")
                    true -> null
                    null -> peerId
                }
            }
        }
    }

    private fun awaitTestState(timeoutMillis: Long, timeoutMessage: String, waitingFor: () -> List<String>) {
        val timeout = TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        val start = System.nanoTime()
        synchronized(lock) {
            while (true) {
                if (listener.isClosed) throw IOException("Test relay closed")
                val waiting = waitingFor()
                if (waiting.isEmpty()) return
                val remaining = timeout - (System.nanoTime() - start)
                if (remaining <= 0) throw IOException(timeoutMessage + waiting.joinToString(", "))
                TimeUnit.NANOSECONDS.timedWait(lock, remaining)
            }
        }
    }

    private fun serve(socket: Socket) {
        var session: Session? = null
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = 5_000
            val version = socket.getInputStream().read()
            if (version < 0) return
            val input = DataInputStream(if (version == Wire.STREAM_VERSION) socket.getInputStream()
                else BufferedInputStream(socket.getInputStream()))
            val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
            if (version !in Wire.VERSION..Wire.LINK_METADATA_VERSION ||
                !MessageDigest.isEqual(input.readUTF().toByteArray(), token.toByteArray())) {
                output.reject("Protocol version or relay token rejected")
                return
            }
            if (version == Wire.STREAM_VERSION) {
                serveStream(socket, input, output)
                return
            }
            val withMetadata = version == Wire.LINK_METADATA_VERSION
            val supportsStreams = version == Wire.LINK_VERSION || withMetadata
            val peer = input.readPeer(withMetadata)
            val connected = synchronized(lock) {
                if (peers.containsKey(peer.id) || peers.size >= Wire.MAX_PEERS) null
                else Session(peer, socket, output, supportsStreams, withMetadata).also {
                    it.enqueue {
                        writeByte(Wire.ACCEPTED)
                        it.capability?.let { capability -> writeUTF(capability) }
                    }
                    peers[peer.id] = it
                    publishPeers()
                }
            }
            if (connected == null) {
                output.reject("Peer registry is full or ID is already connected: ${peer.id}")
                return
            }
            session = connected
            socket.soTimeout = 0
            if (supportsStreams) {
                while (true) {
                    val event = input.read()
                    synchronized(lock) {
                        when {
                            event == Wire.TEST_READY && !connected.testReady && connected.testResult == null ->
                                connected.testReady = true
                            event == Wire.TEST_PASSED && connected.testReady && connected.testResult == null ->
                                connected.testResult = true
                            event == Wire.TEST_FAILED && connected.testResult == null ->
                                connected.testResult = false
                            else -> return
                        }
                        lock.notifyAll()
                    }
                }
            }
            while (input.readUnsignedByte() == Wire.DATA) {
                val to = input.readUTF()
                val bytes = input.readPayload()
                val destination = synchronized(lock) { peers[to] }
                if (destination != null && destination.capability == null && destination.enqueue {
                        writeByte(Wire.DATA)
                        writeUTF(peer.id)
                        writePayload(bytes)
                    }
                ) continue
                connected.enqueue {
                    writeByte(Wire.ERROR)
                    writeUTF("Peer is unavailable: $to")
                }
            }
        } catch (_: IOException) {
            // A lost or invalid connection only affects that peer.
        } catch (_: IllegalArgumentException) {
            // Invalid registration metadata is scoped to its own connection.
        } finally {
            session?.close()
            socket.close()
            synchronized(lock) {
                sockets.remove(socket)
                session?.let(::removeSession)
            }
        }
    }

    private fun removeSession(session: Session) {
        if (peers.remove(session.peer.id, session)) {
            streams.values.filter { it.involves(session) }.forEach { end(it) }
            publishPeers()
        }
    }

    private fun serveStream(socket: Socket, input: DataInputStream, output: DataOutputStream) {
        val capability = input.readUTF()
        val action = input.readUnsignedByte()
        val argument = input.readUTF()
        val stream = synchronized(lock) {
            val owner = peers.values.firstOrNull { it.capability == capability }
            if (owner == null) null else when (action) {
                Wire.OPEN -> {
                    val target = peers[argument]
                    if (target?.capability == null || target === owner || streams.size >= Wire.MAX_STREAMS) null
                    else Stream(owner, target, socket).takeIf { pending ->
                        streams[pending.id] = pending
                        target.enqueue {
                            writeByte(Wire.OFFER)
                            writeUTF(pending.id)
                        }.also { if (!it) streams.remove(pending.id) }
                    }
                }
                Wire.ACCEPT -> streams[argument]?.takeIf { it.target === owner && it.destination == null }
                    ?.also { it.destination = socket }
                else -> null
            }
        }
        if (stream == null) {
            if (action == Wire.ACCEPT) {
                output.writeByte(Wire.OFFER_EXPIRED)
                output.flush()
            } else output.reject("Could not open a stream to peer '$argument'")
            return
        }

        try {
            val initiator = action == Wire.OPEN
            val otherSocket = if (initiator) awaitDestination(stream, input, socket) else stream.source
            if (otherSocket == null) {
                output.reject("Timed out waiting for peer '${stream.target.peer.id}'")
                return
            }
            output.writeByte(Wire.ACCEPTED)
            val owner = if (initiator) stream.initiator else stream.target
            val remote = if (initiator) stream.target else stream.initiator
            output.writePeer(remote.peer, owner.withMetadata)
            output.flush()
            stream.announced.countDown()
            if (!stream.announced.await(Wire.HANDSHAKE_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)) return
            socket.soTimeout = 0
            val destination = otherSocket.getOutputStream()
            input.copyTo(destination, bufferSize = 64 * 1024)
            otherSocket.shutdownOutput()
            stream.finished.countDown()
            stream.finished.await()
        } finally {
            synchronized(lock) { end(stream) }
        }
    }

    private fun awaitDestination(stream: Stream, input: DataInputStream, socket: Socket): Socket? {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Wire.HANDSHAKE_TIMEOUT_MS.toLong())
        // Before acceptance the client sends no data, so EOF here means it cancelled.
        socket.soTimeout = 100
        while (stream.destination == null && System.nanoTime() < deadline) {
            try {
                input.read()
                throw IOException("Initiating stream closed before acceptance")
            } catch (_: SocketTimeoutException) {
                // Keep checking for acceptance until the offer expires.
            }
        }
        return stream.destination
    }

    private fun end(stream: Stream) {
        if (!streams.remove(stream.id, stream)) return
        stream.source.close()
        stream.destination?.close()
        repeat(2) {
            stream.announced.countDown()
            stream.finished.countDown()
        }
    }

    private fun DataOutputStream.reject(message: String) {
        writeByte(Wire.ERROR)
        writeUTF(message)
        flush()
    }

    private fun publishPeers() {
        lock.notifyAll()
        val snapshot = peers.values.map { it.peer }.sortedBy { it.id }
        for (session in peers.values) {
            val otherPeers = snapshot.filter { it.id != session.peer.id }
            session.enqueue {
                writeByte(Wire.PEERS)
                writeByte(otherPeers.size)
                otherPeers.forEach { writePeer(it, session.withMetadata) }
            }
        }
    }

    override fun close() {
        listener.close()
        synchronized(lock) {
            streams.values.toList().forEach { end(it) }
            sockets.forEach { it.close() }
            lock.notifyAll()
        }
    }

    private class Stream(val initiator: Session, val target: Session, val source: Socket) {
        val id = UUID.randomUUID().toString()
        @Volatile var destination: Socket? = null
        val announced = CountDownLatch(2)
        val finished = CountDownLatch(2)

        fun involves(session: Session) = initiator === session || target === session
    }

    private class Session(
        val peer: Peer,
        private val socket: Socket,
        output: DataOutputStream,
        streams: Boolean,
        val withMetadata: Boolean,
    ) : Closeable {
        var testReady = false
        var testResult: Boolean? = null
        val capability = if (streams) UUID.randomUUID().toString() else null
        private val pending = ArrayBlockingQueue<DataOutputStream.() -> Unit>(32)
        private val writer = thread(isDaemon = true, name = "relay-writer-${peer.id}") {
            try {
                while (!socket.isClosed) {
                    pending.take().invoke(output)
                    output.flush()
                }
            } catch (_: IOException) {
                socket.close()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }

        fun enqueue(write: DataOutputStream.() -> Unit): Boolean {
            if (socket.isClosed) return false
            if (pending.offer(write)) return true
            close()
            return false
        }

        override fun close() {
            socket.close()
            writer.interrupt()
        }
    }

    companion object {
        const val MAX_PEERS = Wire.MAX_PEERS
    }
}
