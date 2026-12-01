package adbpeerlink.transport

import java.net.ProtocolException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class RelayTest {
    private val relay = RelayServer()
    private val connections = mutableListOf<PeerConnection>()
    private val peerA = Peer("A", "A")
    private val peerB = Peer("B", "B")
    private val peerC = Peer("C", "C")

    @After
    fun closeConnections() {
        connections.asReversed().forEach { it.close() }
        relay.close()
    }

    @Test
    fun `A sends different text to B and C`() {
        val linkA = connect(peerA)
        linkA.expectPeers()
        val linkB = connect(peerB)
        linkA.expectPeers(peerB)
        linkB.expectPeers(peerA)
        val linkC = connect(peerC)
        linkA.expectPeers(peerB, peerC)
        linkB.expectPeers(peerA, peerC)
        linkC.expectPeers(peerA, peerB)

        val greeting = "A".repeat(PeerConnection.MAX_MESSAGE_BYTES)
        linkA.send(peerB.id, greeting.encodeToByteArray())
        linkA.send(peerC.id, "Hello C".encodeToByteArray())
        linkB.send(peerA.id, "Hi A".encodeToByteArray())

        linkB.expectText(peerA, greeting)
        linkC.expectText(peerA, "Hello C")
        linkA.expectText(peerB, "Hi A")
    }

    @Test
    fun `A sees B leave and rejoin the relay`() {
        val linkA = connect(peerA)
        linkA.expectPeers()
        val linkB = connect(peerB)
        linkA.expectPeers(peerB)

        linkB.close()
        linkA.expectPeers()
        linkA.send(peerB.id, "Are you there?".encodeToByteArray())
        assertEquals(PeerEvent.DeliveryFailed("Peer is unavailable: B"), linkA.receive())

        val linkBAgain = connect(peerB)
        linkA.expectPeers(peerB)
        linkBAgain.expectPeers(peerA)
        linkBAgain.send(peerA.id, "B is back".encodeToByteArray())
        linkA.expectText(peerB, "B is back")
    }

    @Test
    fun `the relay rejects a wrong token or a duplicate peer ID`() {
        assertThrows(ProtocolException::class.java) {
            connect(peerA, RelayEndpoint(relay.port, "wrong-token-12345678"))
        }
        connect(peerA)
        assertThrows(ProtocolException::class.java) {
            connect(peerA)
        }
    }

    private fun connect(peer: Peer, endpoint: RelayEndpoint = relay.endpoint): PeerConnection =
        PeerConnection.connect(endpoint, peer, readTimeoutMillis = 2_000)
            .also { connections += it }

    private fun PeerConnection.expectPeers(vararg peers: Peer) {
        assertEquals(PeerEvent.PeersChanged(peers.toList()), receive())
    }

    private fun PeerConnection.expectText(peer: Peer, text: String) {
        val data = receive() as PeerEvent.Data
        assertEquals(peer.id, data.from)
        assertEquals(text, data.bytes.decodeToString())
    }
}
