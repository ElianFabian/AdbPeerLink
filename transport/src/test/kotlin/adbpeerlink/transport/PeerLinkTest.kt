package adbpeerlink.transport

import java.io.EOFException
import java.io.IOException
import java.net.SocketException
import java.util.UUID
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PeerLinkTest {
    private val relay = RelayServer()
    private val peerA = Peer("A", "A")
    private val peerB = Peer("B", "B")
    private val peerC = Peer("C", "C")

    @After
    fun stopRelay() = relay.close()

    @Test(timeout = 10_000)
    fun `joining generates distinct IDs even when display names match`() = runBlocking {
        PeerLink.connectToRelay(relay.endpoint, Peer(name = "Pixel")).use { first ->
            PeerLink.connectToRelay(relay.endpoint, Peer(name = "Pixel")).use { second ->
                assertEquals("Pixel", first.localPeer.name)
                assertEquals(first.localPeer.id, UUID.fromString(first.localPeer.id).toString())
                assertTrue(first.localPeer.id != second.localPeer.id)
                assertEquals(listOf(second.localPeer), first.peers.first { it.isNotEmpty() })
            }
        }
    }

    @Test(timeout = 10_000)
    fun usesAShortDisplayNameForAGeneratedIdentity() = runBlocking {
        PeerLink.connectToRelay(relay.endpoint).use { link ->
            val id = link.localPeer.id
            assertEquals(id, UUID.fromString(id).toString())
            assertEquals("Peer ${id.take(6)}", link.localPeer.name)
        }
    }

    @Test(timeout = 10_000)
    fun `joining registers the supplied peer`() = runBlocking {
        val peer = Peer(id = "test-phone", name = "Pixel")
        PeerLink.connectToRelay(relay.endpoint, peer).use { link ->
            assertEquals(peer, link.localPeer)
        }
    }

    @Test(timeout = 10_000)
    fun `metadata reaches opted-in peers through discovery and sessions`() = runBlocking {
        val namedA = peerA.copy(metadata = "metadata A")
        val namedB = peerB.copy(metadata = "metadata B")
        PeerLink.connectToRelay(relay.endpoint, namedA).use { a ->
            PeerLink.connectToRelay(relay.endpoint, namedB).use { b ->
                assertEquals(namedB, a.peers.first { it.isNotEmpty() }.single())
                val connecting = async { a.connect(peerB.id) }
                b.accept().use { incoming ->
                    connecting.await().use { outgoing ->
                        assertEquals(namedA, incoming.remotePeer)
                        assertEquals(namedB, outgoing.remotePeer)
                    }
                }
            }
        }
    }

    @Test(timeout = 10_000)
    fun `metadata peers can still connect to peers using the original protocol`() = runBlocking {
        PeerLink.connectToRelay(relay.endpoint, peerA.copy(metadata = "metadata A")).use { a ->
            PeerLink.connectToRelay(relay.endpoint, peerB).use { b ->
                assertEquals(peerA, b.peers.first { it.isNotEmpty() }.single())
                val connecting = async { b.connect(peerA.id) }
                a.accept().use { incoming ->
                    connecting.await().use { outgoing ->
                        assertEquals(peerB, incoming.remotePeer)
                        assertEquals(peerA, outgoing.remotePeer)
                    }
                }
            }
        }
    }

    @Test(timeout = 10_000)
    fun `A and B exchange text in both directions at once`() = runBlocking {
        val linkA = PeerLink.connectToRelay(relay.endpoint, peerA)
        val linkB = PeerLink.connectToRelay(relay.endpoint, peerB)
        val connecting = async { linkA.connect(peerB.id) }
        val streamB = linkB.accept()
        val streamA = connecting.await()
        assertEquals(peerB, streamA.remotePeer)
        assertEquals(peerA, streamB.remotePeer)

        val greeting = "Hello from A. ".repeat(150_000)
        val reply = "Hola desde B. ".repeat(40_000)
        val firstWrite = "A says: "
        val expectedGreeting = firstWrite + greeting

        val receiveGreeting = async { streamB.readExactly(expectedGreeting.encodeToByteArray().size).decodeToString() }
        val receiveReply = async { streamA.readExactly(reply.encodeToByteArray().size).decodeToString() }
        val sendReply = async { streamB.write(reply.encodeToByteArray()) }

        streamA.write(firstWrite.encodeToByteArray())
        streamA.write(greeting.encodeToByteArray())

        assertEquals(expectedGreeting, receiveGreeting.await())
        assertEquals(reply, receiveReply.await())
        sendReply.await()
    }

    @Test(timeout = 10_000)
    fun `blocking streams exchange text and report EOF after the remote closes`() = runBlocking {
        PeerLink.connectToRelay(relay.endpoint, peerA).use { a ->
            PeerLink.connectToRelay(relay.endpoint, peerB).use { b ->
                val connecting = async { a.connect(peerB.id) }
                val sessionB = b.accept()
                val sessionA = connecting.await()
                sessionA.outputStream.write("Hello B".encodeToByteArray())
                assertEquals("Hello B", sessionB.readExactly(7).decodeToString())
                sessionB.write("Hello A".encodeToByteArray())
                sessionB.close()
                assertEquals("Hello A", sessionA.inputStream.readBytes().decodeToString())
                assertEquals(-1, sessionA.inputStream.read())
            }
        }
    }

    @Test(timeout = 10_000)
    fun `A closes its stream to B and can still exchange text with C`() = runBlocking {
        val linkA = PeerLink.connectToRelay(relay.endpoint, peerA)
        val linkB = PeerLink.connectToRelay(relay.endpoint, peerB)
        val linkC = PeerLink.connectToRelay(relay.endpoint, peerC)
        val connectingToB = async { linkA.connect(peerB.id) }
        val streamBA = linkB.accept()
        val streamAB = connectingToB.await()
        val connectingToC = async { linkA.connect(peerC.id) }
        val streamCA = linkC.accept()
        val streamAC = connectingToC.await()

        streamAB.write("Hello B".encodeToByteArray())
        streamAC.write("Hello C".encodeToByteArray())
        streamAB.close()

        assertEquals("Hello B", streamBA.readExactly(7).decodeToString())
        assertEquals(-1, streamBA.read(ByteArray(1)))
        assertEquals("Hello C", streamCA.readExactly(7).decodeToString())
        streamBA.close()
        streamCA.write("Hi A".encodeToByteArray())
        assertEquals("Hi A", streamAC.readExactly(4).decodeToString())
    }

    @Test(timeout = 10_000)
    fun `B remains discoverable when A closes their stream`() = runBlocking {
        val linkA = PeerLink.connectToRelay(relay.endpoint, peerA)
        val linkB = PeerLink.connectToRelay(relay.endpoint, peerB)
        withTimeout(3_000) { linkA.peers.first { peerB in it } }
        val connecting = async { linkA.connect(peerB.id) }
        val streamB = linkB.accept()
        val streamA = connecting.await()

        streamA.close()
        assertEquals(-1, streamB.read(ByteArray(1)))
        streamB.close()
        assertEquals(listOf(peerB), linkA.peers.value)

        val reconnecting = async { linkA.connect(peerB.id) }
        val streamBAgain = linkB.accept()
        val streamAAgain = reconnecting.await()
        streamAAgain.write("Back again".encodeToByteArray())
        assertEquals("Back again", streamBAgain.readExactly(10).decodeToString())
    }

    @Test(timeout = 10_000)
    fun `when B leaves the relay A sees B disappear and reaches EOF`() = runBlocking {
        val linkA = PeerLink.connectToRelay(relay.endpoint, peerA)
        val linkB = PeerLink.connectToRelay(relay.endpoint, peerB)
        withTimeout(3_000) { linkA.peers.first { peerB in it } }
        val connecting = async { linkA.connect(peerB.id) }
        val streamB = linkB.accept()
        val streamA = connecting.await()

        linkB.close()

        withTimeout(3_000) { linkA.peers.first { peerB !in it } }
        assertEquals(-1, streamA.read(ByteArray(1)))
        val readAfterClose = runCatching { streamB.read(ByteArray(1)) }
        assertTrue(readAfterClose.exceptionOrNull() is SocketException)
    }

    @Test(timeout = 10_000)
    fun `B reads text into part of a buffer and then reaches EOF`() = runBlocking {
        val linkA = PeerLink.connectToRelay(relay.endpoint, peerA)
        val linkB = PeerLink.connectToRelay(relay.endpoint, peerB)
        val connecting = async { linkA.connect(peerB.id) }
        val streamB = linkB.accept()
        val streamA = connecting.await()

        streamA.write("B".encodeToByteArray())
        streamA.close()

        val buffer = "abc".encodeToByteArray()
        assertEquals(1, streamB.read(buffer, offset = 1, length = 1))
        assertEquals("aBc", buffer.decodeToString())
        assertEquals(-1, streamB.read(buffer))
        assertTrue(runCatching { streamB.readExactly(1) }.exceptionOrNull() is EOFException)
    }

    @Test(timeout = 10_000)
    fun `B cancels a read and A can open a new stream to B`() = runBlocking {
        val linkA = PeerLink.connectToRelay(relay.endpoint, peerA)
        val linkB = PeerLink.connectToRelay(relay.endpoint, peerB)
        val connecting = async { linkA.connect(peerB.id) }
        val streamB = linkB.accept()
        val streamA = connecting.await()
        val read = async(start = CoroutineStart.UNDISPATCHED) { streamB.read(ByteArray(1)) }

        read.cancelAndJoin()

        assertEquals(-1, streamA.read(ByteArray(1)))
        val connectingAgain = async { linkA.connect(peerB.id) }
        val streamBAgain = linkB.accept()
        val streamAAgain = connectingAgain.await()
        streamAAgain.write("New stream".encodeToByteArray())
        assertEquals("New stream", streamBAgain.readExactly(10).decodeToString())
    }

    @Test(timeout = 10_000)
    fun `A and B can open a stream after cancelling connect and accept`() = runBlocking {
        val linkA = PeerLink.connectToRelay(relay.endpoint, peerA)
        val linkB = PeerLink.connectToRelay(relay.endpoint, peerB)
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { linkB.accept() }

        waiting.cancelAndJoin()
        assertEquals(null, withTimeoutOrNull(300) { linkA.connect(peerB.id) })

        val connecting = async { linkA.connect(peerB.id) }
        val streamB = linkB.accept()
        val streamA = connecting.await()
        streamB.write("Ready".encodeToByteArray())
        assertEquals("Ready", streamA.readExactly(5).decodeToString())
    }

    @Test(timeout = 10_000)
    fun `A cannot open a stream while B is offline`() = runBlocking {
        val linkA = PeerLink.connectToRelay(relay.endpoint, peerA)

        val failure = runCatching { linkA.connect(peerB.id) }.exceptionOrNull()

        assertTrue(failure is IOException)
    }

    @Test(timeout = 10_000)
    fun `B cannot interrupt the stream between A and C with an addressed message`() = runBlocking {
        val linkA = PeerLink.connectToRelay(relay.endpoint, peerA)
        val connectionB = PeerConnection.connect(relay.endpoint, peerB, readTimeoutMillis = 2_000)
        connectionB.use { linkB ->
            assertEquals(PeerEvent.PeersChanged(listOf(peerA)), linkB.receive())

            linkB.send(peerA.id, "Message for A".encodeToByteArray())
            assertTrue(linkB.receive() is PeerEvent.DeliveryFailed)
            assertTrue(runCatching { linkA.connect(peerB.id) }.exceptionOrNull() is IOException)

            val linkC = PeerLink.connectToRelay(relay.endpoint, peerC)
            val connecting = async { linkA.connect(peerC.id) }
            val streamC = linkC.accept()
            val streamA = connecting.await()
            streamA.write("Hello C".encodeToByteArray())
            assertEquals("Hello C", streamC.readExactly(7).decodeToString())
        }
    }
}
