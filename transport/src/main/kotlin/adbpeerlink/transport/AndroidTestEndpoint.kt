package adbpeerlink.transport

import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

class AndroidTestConfig(
    val runId: String,
    val peerId: String,
    port: Int,
    token: String,
) {
    init {
        require(UUID.fromString(runId).toString() == runId) { "Invalid test run ID" }
        require(peerId == "A" || peerId == "B") { "Invalid test peer ID" }
        require(port in 1..65535) { "Invalid test relay port" }
        Wire.validateToken(token)
    }

    val relay = RelayEndpoint(port, token)

    companion object {
        const val START_ACTION = "adbpeerlink.action.START_TEST"
        const val STOP_ACTION = "adbpeerlink.action.STOP_TEST"
        const val RUN_ID = "adbpeerlink.runId"
        const val PEER_ID = "adbpeerlink.peerId"
        const val PORT = "adbpeerlink.port"
        const val TOKEN = "adbpeerlink.token"
    }
}

/** Keep one instance in the test service process and share it across launch intents. */
class AndroidTestEndpoint {
    private var active: ActiveRun? = null

    @get:Synchronized
    val isRunning: Boolean get() = active != null

    /**
     * Reports readiness after preparation and a result after the test returns or throws.
     * Keeps the link open until stopped, disconnected or the lifetime expires.
     * Returns false if an existing run owns the endpoint.
     */
    suspend fun run(
        config: AndroidTestConfig,
        lifetimeMillis: Long = 300_000,
        prepare: suspend (PeerLink) -> Unit = {},
        onFailure: (Throwable) -> Unit = {},
        localPeer: Peer = Peer(config.peerId, config.peerId),
        test: suspend (PeerLink) -> Unit,
    ): Boolean = coroutineScope {
        require(localPeer.id == config.peerId) { "The local peer ID must match the test role" }
        val current = ActiveRun(config.runId, coroutineContext[Job]!!)
        synchronized(this@AndroidTestEndpoint) {
            if (active != null) return@coroutineScope false
            active = current
        }
        try {
            withTimeout(lifetimeMillis) {
                RelayPeerLink.connect(config.relay, localPeer).use { link ->
                    val monitor = launch {
                        link.awaitDisconnected()
                        current.job.cancel()
                    }
                    try {
                        try {
                            prepare(link)
                            link.reportTestReady()
                            test(link)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Throwable) {
                            if (failure !is Exception && failure !is AssertionError) throw failure
                            // Device logs and exception details stay on the device.
                            link.reportTestResult(false)
                            onFailure(failure)
                            awaitCancellation()
                        }
                        link.reportTestResult(true)
                        awaitCancellation()
                    } finally {
                        monitor.cancel()
                    }
                }
            }
        } finally {
            synchronized(this@AndroidTestEndpoint) { active = null }
        }
    }

    /** A delayed stop for an older run leaves the current run active. */
    @Synchronized
    fun stop(runId: String): Boolean {
        val current = active?.takeIf { it.id == runId } ?: return false
        current.job.cancel()
        return true
    }

    private data class ActiveRun(val id: String, val job: Job)
}
