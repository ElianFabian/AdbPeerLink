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
import java.net.InetSocketAddress
import java.net.ProtocolException
import java.net.Socket

class PeerConnection private constructor(
    private val socket: Socket,
    private val input: DataInputStream,
    private val output: DataOutputStream,
) : Closeable {
    @Synchronized
    fun send(to: String, bytes: ByteArray) {
        require(to.matches(Regex("[A-Za-z0-9_.-]{1,64}"))) { "Invalid destination ID" }
        require(bytes.size <= Wire.MAX_BYTES) { "Message is too large" }
        output.writeByte(Wire.DATA)
        output.writeUTF(to)
        output.writePayload(bytes)
        output.flush()
    }

    /** Call from one reader thread. End of stream means this connection has closed. */
    fun receive(): PeerEvent = when (val kind = input.readUnsignedByte()) {
        Wire.PEERS -> {
            val count = input.readUnsignedByte()
            if (count > Wire.MAX_PEERS) throw ProtocolException("Invalid peer count")
            PeerEvent.PeersChanged(List(count) { input.readPeer() })
        }
        Wire.DATA -> PeerEvent.Data(input.readUTF(), input.readPayload())
        Wire.ERROR -> PeerEvent.DeliveryFailed(input.readUTF())
        else -> throw ProtocolException("Unknown relay event: $kind")
    }

    override fun close() = socket.close()

    companion object {
        const val MAX_MESSAGE_BYTES: Int = Wire.MAX_BYTES

        /** Use a background thread on Android. The default host is the device side of an ADB reverse tunnel. */
        fun connect(endpoint: RelayEndpoint, peer: Peer, readTimeoutMillis: Int = 0): PeerConnection =
            connect(endpoint.port, endpoint.token, peer, endpoint.host, readTimeoutMillis)

        fun connect(
            port: Int,
            token: String,
            peer: Peer,
            host: String = "127.0.0.1",
            readTimeoutMillis: Int = 0,
        ): PeerConnection {
            Wire.validateToken(token)
            val socket = Socket()
            try {
                socket.connect(InetSocketAddress(host, port), 5_000)
                socket.tcpNoDelay = true
                socket.soTimeout = 5_000
                val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
                val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
                output.writeByte(Wire.VERSION)
                output.writeUTF(token)
                output.writePeer(peer)
                output.flush()
                when (input.readUnsignedByte()) {
                    Wire.ACCEPTED -> Unit
                    Wire.ERROR -> throw ProtocolException(input.readUTF())
                    else -> throw ProtocolException("Unexpected relay handshake")
                }
                socket.soTimeout = readTimeoutMillis
                return PeerConnection(socket, input, output)
            } catch (failure: Exception) {
                socket.close()
                throw failure
            }
        }
    }
}
