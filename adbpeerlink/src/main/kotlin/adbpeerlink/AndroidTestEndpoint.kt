package adbpeerlink

import adbpeerlink.transport.AndroidTestEndpoint as TransportTestEndpoint

typealias AndroidTestConfig = adbpeerlink.transport.AndroidTestConfig

/** Keep one instance in the test service process and share it across launch intents. */
class AndroidTestEndpoint {
    private val endpoint = TransportTestEndpoint()
    val isRunning: Boolean get() = endpoint.isRunning

    /** Reports readiness after preparation and a result after the test returns or throws. */
    suspend fun run(
        config: AndroidTestConfig,
        lifetimeMillis: Long = 300_000,
        prepare: suspend (PeerLink) -> Unit = {},
        onFailure: (Throwable) -> Unit = {},
        localPeer: Peer = Peer(config.peerId, config.peerId),
        test: suspend (PeerLink) -> Unit,
    ): Boolean {
        lateinit var link: PeerLink
        return endpoint.run(config, lifetimeMillis, prepare = { transportLink ->
            link = AndroidPeerLink(transportLink)
            prepare(link)
        }, onFailure = onFailure, localPeer = localPeer.transportPeer) { test(link) }
    }

    fun stop(runId: String): Boolean = endpoint.stop(runId)
}
