package adbpeerlink

import adbpeerlink.transport.Peer as TransportPeer
import adbpeerlink.transport.PeerLink as TransportPeerLink
import java.io.Closeable
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.StateFlow

typealias RelayEndpoint = adbpeerlink.transport.RelayEndpoint

/** A live peer registration. Closing the link also closes its open sessions. */
interface PeerLink : Closeable {
    val localPeer: Peer

    /** Other registered peers, including peers with no open session. */
    val peers: StateFlow<List<Peer>>

    suspend fun connect(peerId: String): PeerSession
    suspend fun accept(): PeerSession
    suspend fun awaitDisconnected()
    override fun close()

    companion object {
        /** Joins [endpoint] using the Android device name and a new ID by default. */
        suspend fun connectToRelay(
            endpoint: RelayEndpoint,
            localPeer: Peer = Peer(),
        ): PeerLink = AndroidPeerLink(TransportPeerLink.connectToRelay(endpoint, localPeer.transportPeer))
    }
}

internal class AndroidPeerLink(private val link: TransportPeerLink) : PeerLink {
    override val localPeer = link.localPeer.toAndroidPeer()
    override val peers = object : StateFlow<List<Peer>> {
        override val value: List<Peer> get() = link.peers.value.map(TransportPeer::toAndroidPeer)
        override val replayCache: List<List<Peer>> get() = listOf(value)

        override suspend fun collect(collector: FlowCollector<List<Peer>>): Nothing =
            link.peers.collect { value ->
                collector.emit(value.map(TransportPeer::toAndroidPeer))
            }
    }

    override suspend fun connect(peerId: String): PeerSession = PeerSession(link.connect(peerId))
    override suspend fun accept(): PeerSession = PeerSession(link.accept())
    override suspend fun awaitDisconnected() = link.awaitDisconnected()
    override fun close() = link.close()
}
