package adbpeerlink.transport

import java.io.Closeable
import kotlinx.coroutines.flow.StateFlow

/** A live peer registration. Closing the link also closes its open sessions. */
interface PeerLink : Closeable {

    /** The identity registered for this link. */
    val localPeer: Peer

    /** Other registered peers. Membership does not imply an open session. */
    val peers: StateFlow<List<Peer>>

    /** Opens a session with the selected peer after it accepts the offer. */
    suspend fun connect(peerId: String): PeerSession

    /** Waits for an incoming offer and opens a session with its initiator. */
    suspend fun accept(): PeerSession

    /** Suspends until the link disconnects or is closed locally. */
    suspend fun awaitDisconnected()

    /** Closes this link and its sessions. */
    override fun close()

    companion object {
        /** Joins [endpoint] as [localPeer]. Omitting the peer generates a new identity. */
        suspend fun connectToRelay(
            endpoint: RelayEndpoint,
            localPeer: Peer = Peer(),
        ): PeerLink = RelayPeerLink.connect(endpoint, localPeer)
    }
}
