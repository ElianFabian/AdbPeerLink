package adbpeerlink

import adbpeerlink.transport.RelayServer
import java.io.IOException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class AdbPeerLaunchTest {
    @Test(timeout = 10_000)
    fun withLinksUsesTheLatestLaunchAndClosesReplacedLinks() = runBlocking {
        RelayServer().use { firstRelay ->
            RelayServer().use { secondRelay ->
                AdbPeerLink.receive(AdbPeerLaunch(firstRelay.endpoint, "serial-A", "A", "Pixel", "Google"))
                val links = Channel<PeerLink>()
                val connection = launch {
                    AdbPeerLink.withLinks(
                        localPeerName = { name, serial -> "$name\n$serial" },
                    ) { link ->
                        links.send(link)
                        link.awaitDisconnected()
                    }
                }
                val first = links.receive()
                assertEquals(Peer("A", "Google Pixel\nserial-A"), first.localPeer)

                AdbPeerLink.receive(AdbPeerLaunch(secondRelay.endpoint, "serial-B", "B"))
                val second = links.receive()
                assertEquals("B", second.localPeer.id)
                first.awaitDisconnected()

                connection.cancelAndJoin()
                second.awaitDisconnected()
            }
        }
    }

    @Test(timeout = 10_000)
    fun withLinksReportsConnectionFailureAndWaitsForNewSettings() = runBlocking {
        RelayServer().use { relay ->
            val rejected = RelayEndpoint(relay.port, "invalid-relay-token")
            AdbPeerLink.receive(AdbPeerLaunch(rejected, "serial-A", "A"))
            val failures = Channel<IOException>(capacity = 1)
            val links = Channel<PeerLink>()
            val connection = launch {
                AdbPeerLink.withLinks(onConnectionError = { check(failures.trySend(it).isSuccess) }) { link ->
                    links.send(link)
                    link.awaitDisconnected()
                }
            }
            failures.receive()
            AdbPeerLink.receive(AdbPeerLaunch(relay.endpoint, "serial-A", "A"))
            assertEquals("A", links.receive().localPeer.id)
            connection.cancelAndJoin()
        }
    }

    @Test(timeout = 10_000)
    fun directConnectionRegistersTheDefaultAndroidPeer() = runBlocking {
        RelayServer().use { relay ->
            PeerLink.connectToRelay(relay.endpoint).use { local ->
                val expectedName = androidDeviceName() ?: "Peer ${local.localPeer.id.take(6)}"
                assertEquals(expectedName, local.localPeer.name)
                PeerLink.connectToRelay(relay.endpoint, Peer(id = "B", name = "Phone B")).use { remote ->
                    assertEquals(listOf(local.localPeer), remote.peers.first { it.isNotEmpty() })
                }
            }
        }
    }

    @Test(timeout = 10_000)
    fun usesManufacturerAndModelAsTheDefaultDisplayName() = runBlocking {
        RelayServer().use { relay ->
            val launch = AdbPeerLaunch(
                relay.endpoint,
                "127.0.0.1:5601",
                "A",
                deviceModel = "Pixel 8 Pro",
                deviceManufacturer = "Google",
            )
            launch.connectToRelay().use { link ->
                assertEquals(Peer("A", "Google Pixel 8 Pro"), link.localPeer)
            }
        }
    }

    @Test
    fun omitsTheManufacturerWhenItAlreadyPrefixesTheModel() {
        RelayServer().use { relay ->
            val launch = AdbPeerLaunch(
                relay.endpoint,
                "serial-A",
                "A",
                deviceModel = "Samsung Galaxy S24",
                deviceManufacturer = "samsung",
            )
            assertEquals("Samsung Galaxy S24", launch.deviceName)
        }
    }
}
