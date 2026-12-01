package adbpeerlink.transport

import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ProtocolException
import java.util.UUID

class RelayEndpoint(
    val port: Int,
    val token: String,
    val host: String = "127.0.0.1",
)

private val peerUuidPattern = Regex("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")

/** A peer's identity and display name. Supply an ID to reuse an existing identity. */
data class Peer(
    val id: String = UUID.randomUUID().toString(),
    val name: String = if (id.matches(peerUuidPattern)) "Peer ${id.take(6)}" else id,
    val metadata: String? = null,
) {
    init {
        require(id.matches(Regex("[A-Za-z0-9_.-]{1,64}"))) { "Invalid peer ID" }
        require(name.isNotBlank() && name.length <= 100) { "Invalid peer name" }
        require(metadata == null || metadata.length in 1..256) { "Invalid peer metadata length" }
    }
}

sealed interface PeerEvent {
    data class PeersChanged(val peers: List<Peer>) : PeerEvent
    data class Data(val from: String, val bytes: ByteArray) : PeerEvent
    data class DeliveryFailed(val message: String) : PeerEvent
}

internal object Wire {
    const val VERSION = 1
    const val LINK_VERSION = 2
    const val STREAM_VERSION = 3
    const val LINK_METADATA_VERSION = 4
    const val ACCEPTED = 1
    const val PEERS = 2
    const val DATA = 3
    const val ERROR = 4
    const val OFFER = 5
    const val OFFER_EXPIRED = 6
    const val TEST_READY = 7
    const val TEST_PASSED = 8
    const val TEST_FAILED = 9
    const val OPEN = 1
    const val ACCEPT = 2
    const val MAX_PEERS = 16
    const val MAX_STREAMS = 32
    const val HANDSHAKE_TIMEOUT_MS = 5_000
    const val MAX_BYTES = 256 * 1024

    fun validateToken(token: String) {
        require(token.length in 16..128) { "Use a relay token of 16–128 characters" }
    }

    fun DataOutputStream.writePayload(bytes: ByteArray) {
        require(bytes.size <= MAX_BYTES) { "A message can contain at most $MAX_BYTES bytes" }
        writeInt(bytes.size)
        write(bytes)
    }

    fun DataInputStream.readPayload(): ByteArray {
        val size = readInt()
        if (size !in 0..MAX_BYTES) throw ProtocolException("Invalid payload length: $size")
        return ByteArray(size).also { readFully(it) }
    }

    fun DataOutputStream.writePeer(peer: Peer, withMetadata: Boolean = false) {
        writeUTF(peer.id)
        writeUTF(peer.name)
        if (withMetadata) writeUTF(peer.metadata.orEmpty())
    }

    fun DataInputStream.readPeer(withMetadata: Boolean = false): Peer {
        val id = readUTF()
        val name = readUTF()
        val metadata = if (withMetadata) readUTF().ifEmpty { null } else null
        return try {
            Peer(id, name, metadata)
        } catch (failure: IllegalArgumentException) {
            throw ProtocolException("Invalid peer descriptor").apply { initCause(failure) }
        }
    }
}
