package adbpeerlink.transport

import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidTestEndpointTest {
    @Test(timeout = 5_000)
    fun `overlapping starts and stale stops leave the active run alone`() = runBlocking {
        RelayServer().use { relay ->
            val endpoint = AndroidTestEndpoint()
            val first = config(relay)
            val entered = CompletableDeferred<Unit>()
            val running = launch {
                endpoint.run(first) { entered.complete(Unit) }
            }
            try {
                entered.await()
                assertFalse(endpoint.run(config(relay)) { error("Competing test ran") })
                assertFalse(endpoint.stop(UUID.randomUUID().toString()))
                assertTrue(endpoint.isRunning)
                assertTrue(endpoint.stop(first.runId))
                running.join()
                assertFalse(endpoint.isRunning)
            } finally {
                running.cancelAndJoin()
            }
        }
    }

    @Test(timeout = 5_000)
    fun `losing the relay cancels device work and frees the endpoint`() = runBlocking {
        RelayServer().use { relay ->
            val endpoint = AndroidTestEndpoint()
            val entered = CompletableDeferred<Unit>()
            val running = launch(Dispatchers.Default) {
                endpoint.run(config(relay)) { entered.complete(Unit) }
            }
            entered.await()
            relay.close()
            running.join()
            assertFalse(endpoint.isRunning)
        }
    }

    private fun config(relay: RelayServer) = AndroidTestConfig(
        UUID.randomUUID().toString(), "A", relay.port, relay.endpoint.token,
    )
}
