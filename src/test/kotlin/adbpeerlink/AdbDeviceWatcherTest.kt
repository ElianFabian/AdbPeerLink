package adbpeerlink

import adbpeerlink.transport.AndroidTestConfig
import adbpeerlink.transport.PeerLink
import adbpeerlink.transport.Peer
import adbpeerlink.transport.RelayEndpoint

import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AdbDeviceWatcherTest {
    @Test fun `devices can join and reconnect without restarting their remaining peers`() = runBlocking<Unit> {
        withTimeout(10_000) {
            val adb = HotplugAdb()
            AdbRun.open(adb.client, emptyList(), emptyList()).use { run ->
                val watcher = AdbDeviceWatcher(adb.client, run, "example.app/.MainActivity") {}
                watcher.refresh()
                assertTrue(run.endpoints.isEmpty())

                adb.devices[1] = "A device transport_id:1"
                adb.devices[2] = "B unauthorized transport_id:2"
                watcher.refresh()
                val originalA = adb.launches.getValue(1)
                assertEquals(setOf(1), adb.launches.keys)

                adb.devices[2] = "B device transport_id:2"
                watcher.refresh()
                assertEquals(originalA, adb.launches.getValue(1))
                val b = adb.launches.getValue(2)
                PeerLink.connectToRelay(b.endpoint, Peer(id = b.peerId)).use { linkB ->
                    PeerLink.connectToRelay(originalA.endpoint, Peer(id = originalA.peerId)).use { linkA ->
                        linkB.peers.first { it.any { peer -> peer.id == originalA.peerId } }
                        adb.devices.remove(1)
                        watcher.refresh()
                        linkA.awaitDisconnected()
                        assertEquals(emptyList<Peer>(), linkB.peers.first { it.isEmpty() })
                        assertEquals(setOf(b.peerId), run.endpoints.keys)

                        adb.devices[3] = "A device transport_id:3"
                        // Wireless ADB can expose the same device-side listener on the new transport.
                        adb.mappings[3 to 41000] = adb.mappings.getValue(1 to 41000)
                        adb.mappings.remove(1 to 41000)
                        watcher.refresh()
                        assertTrue(3 to 41000 !in adb.mappings)
                        val reconnectedA = adb.launches.getValue(3)
                        assertNotEquals(originalA.peerId, reconnectedA.peerId)
                        assertEquals(b.endpoint.port, reconnectedA.endpoint.port)
                        assertEquals(b.endpoint.token, reconnectedA.endpoint.token)
                        PeerLink.connectToRelay(reconnectedA.endpoint, Peer(id = reconnectedA.peerId)).use {
                            linkB.peers.first { peers -> peers.any { peer -> peer.id == reconnectedA.peerId } }
                        }
                        assertEquals(b, adb.launches.getValue(2))
                    }
                }
            }
            assertEquals(listOf(2, 3, 3), adb.removed.sorted())
            assertEquals(9000, adb.mappings[2 to 9090])
        }
    }

    @Test(timeout = 15_000)
    fun `devices join a new relay and exchange bytes after the watcher restarts`() = runBlocking {
        val adb = HotplugAdb()
        adb.devices[1] = "A device transport_id:1"
        adb.devices[2] = "B device transport_id:2"

        AdbRun.open(adb.client, emptyList(), emptyList()).use { firstRun ->
            AdbDeviceWatcher(adb.client, firstRun, "example.app/.MainActivity") {}.refresh()
            val firstA = adb.launches.getValue(1)
            val firstB = adb.launches.getValue(2)

            PeerLink.connectToRelay(firstA.endpoint, Peer(id = firstA.peerId)).use { oldA ->
                PeerLink.connectToRelay(firstB.endpoint, Peer(id = firstB.peerId)).use { oldB ->
                    assertEquals(firstB.peerId, oldA.peers.first { it.isNotEmpty() }.single().id)
                    val connecting = async { oldA.connect(firstB.peerId) }
                    oldB.accept().use { incoming ->
                        connecting.await().use { outgoing ->
                            outgoing.write(byteArrayOf(1))
                            assertEquals(1.toByte(), incoming.readExactly(1).single())

                            firstRun.close()
                            oldA.awaitDisconnected()
                            oldB.awaitDisconnected()
                            assertEquals(setOf(2 to 9090), adb.mappings.keys)
                        }
                    }
                }
            }

            AdbRun.open(adb.client, emptyList(), emptyList()).use { secondRun ->
                AdbDeviceWatcher(adb.client, secondRun, "example.app/.MainActivity") {}.refresh()
                val secondA = adb.launches.getValue(1)
                val secondB = adb.launches.getValue(2)
                assertNotEquals(firstA.endpoint.token, secondA.endpoint.token)
                assertEquals(secondA.endpoint.token, secondB.endpoint.token)

                PeerLink.connectToRelay(secondA.endpoint, Peer(id = secondA.peerId)).use { newA ->
                    PeerLink.connectToRelay(secondB.endpoint, Peer(id = secondB.peerId)).use { newB ->
                        assertEquals(secondB.peerId, newA.peers.first { it.isNotEmpty() }.single().id)
                        val connecting = async { newA.connect(secondB.peerId) }
                        newB.accept().use { incoming ->
                            connecting.await().use { outgoing ->
                                incoming.write(byteArrayOf(2))
                                assertEquals(2.toByte(), outgoing.readExactly(1).single())
                            }
                        }
                    }
                }
            }
        }
        assertEquals(mapOf((2 to 9090) to 9000), adb.mappings)
    }

    @Test fun `a missing tunnel is rebuilt without changing other devices`() {
        val adb = HotplugAdb()
        adb.devices[1] = "A device transport_id:1"
        adb.devices[2] = "B device transport_id:2"
        AdbRun.open(adb.client, emptyList(), emptyList()).use { run ->
            val watcher = AdbDeviceWatcher(adb.client, run, "example.app/.MainActivity") {}
            watcher.refresh()
            val a = adb.launches.getValue(1)
            val b = adb.launches.getValue(2)
            adb.mappings.remove(1 to run.endpoints.getValue(a.peerId).port)

            watcher.refresh()

            assertNotEquals(a.peerId, adb.launches.getValue(1).peerId)
            assertEquals(b, adb.launches.getValue(2))
            assertEquals(2, run.endpoints.size)
        }
    }

    @Test fun anAppThatNeverRegistersGetsTheConfigurationAgainAfterTheDeadline() {
        val adb = HotplugAdb()
        adb.devices[1] = "A device transport_id:1"
        var elapsed = 0L
        AdbRun.open(adb.client, emptyList(), emptyList()).use { run ->
            val watcher = AdbDeviceWatcher(adb.client, run, "example.app/.MainActivity", nowMillis = { elapsed }) {}
            watcher.refresh()
            val original = adb.launches.getValue(1)
            val originalPort = run.endpoints.getValue(original.peerId).port

            elapsed = 19_999
            watcher.refresh()
            assertEquals(original, adb.launches.getValue(1))

            elapsed = 20_000
            watcher.refresh()
            val repeated = adb.launches.getValue(1)
            assertNotEquals(original, repeated)
            assertEquals(original.peerId, repeated.peerId)
            assertEquals(originalPort, run.endpoints.getValue(original.peerId).port)
            assertEquals(listOf(1), adb.activityStarts)
            assertTrue(adb.removed.isEmpty())
        }
    }

    @Test fun anAppThatLosesItsLinkGetsNewSettingsWhileOtherPeersStayConnected() = runBlocking {
        withTimeout(10_000) {
            val adb = HotplugAdb()
            adb.devices[1] = "A device transport_id:1"
            adb.devices[2] = "B device transport_id:2"
            AdbRun.open(adb.client, emptyList(), emptyList()).use { run ->
                val watcher = AdbDeviceWatcher(adb.client, run, "example.app/.MainActivity") {}
                watcher.refresh()
                val a = adb.launches.getValue(1)
                val b = adb.launches.getValue(2)
                val originalPort = run.endpoints.getValue(a.peerId).port

                PeerLink.connectToRelay(b.endpoint, Peer(id = b.peerId)).use { linkB ->
                    PeerLink.connectToRelay(a.endpoint, Peer(id = a.peerId)).use {
                        linkB.peers.first { peers -> peers.any { peer -> peer.id == a.peerId } }
                        watcher.refresh()
                    }
                    linkB.peers.first { it.isEmpty() }
                    watcher.refresh()

                    val repeated = adb.launches.getValue(1)
                    assertNotEquals(a, repeated)
                    assertEquals(a.peerId, repeated.peerId)
                    assertEquals(b, adb.launches.getValue(2))
                    assertEquals(originalPort, run.endpoints.getValue(a.peerId).port)
                    assertTrue(adb.removed.isEmpty())
                    PeerLink.connectToRelay(repeated.endpoint, Peer(id = repeated.peerId)).use {
                        linkB.peers.first { peers -> peers.any { peer -> peer.id == a.peerId } }
                    }
                }
            }
        }
        Unit
    }

    @Test fun aMissingAppIsReportedOnceAcrossPolls() {
        val adb = HotplugAdb()
        adb.devices[1] = "A device transport_id:1"
        adb.missingApp = true
        AdbRun.open(adb.client, emptyList(), emptyList()).use { run ->
            val reports = mutableListOf<String>()
            val watcher = AdbDeviceWatcher(adb.client, run, "example.app/.MainActivity", report = { reports.add(it) })
            watcher.refresh()
            watcher.refresh()

            assertEquals(1, reports.size)
            assertTrue(reports.single().contains("example.app is unavailable"))
            assertTrue(run.endpoints.isEmpty())
        }
    }

    private class HotplugAdb {
        val devices = linkedMapOf<Int, String>()
        val mappings = mutableMapOf((2 to 9090) to 9000)
        val removed = mutableListOf<Int>()
        val activityStarts = mutableListOf<Int>()
        val launches = mutableMapOf<Int, Launch>()
        var missingApp = false
        private var nextPort = 41000

        val client = AdbClient { args ->
            if (args.first() == "devices") {
                "List of devices attached\n" + devices.values.joinToString("\n")
            } else {
                val transport = args[1].toInt()
                when {
                    "--no-rebind" in args -> {
                        val port = nextPort++
                        mappings[transport to port] = args.last().substringAfter(':').toInt()
                        port.toString()
                    }
                    "--list" in args -> mappings.entries.filter { it.key.first == transport }.joinToString("\n") {
                        "local tcp:${it.key.second} tcp:${it.value}"
                    }
                    "--remove" in args -> {
                        removed += transport
                        mappings.remove(transport to args.last().substringAfter(':').toInt())
                        ""
                    }
                    "getprop" in args -> "watch-test-${devices.getValue(transport).substringBefore(' ')}"
                    "get-current-user" in args -> "0"
                    "path" in args -> if (missingApp) "" else "package:/app.apk"
                    "start" in args -> {
                        activityStarts += transport
                        "Starting activity"
                    }
                    "broadcast" in args -> {
                        val peer = args[args.indexOf(AndroidTestConfig.PEER_ID) + 1]
                        val devicePort = args[args.indexOf(AndroidTestConfig.PORT) + 1].toInt()
                        val token = args[args.indexOf(AndroidTestConfig.TOKEN) + 1]
                        launches[transport] = Launch(peer, RelayEndpoint(mappings.getValue(transport to devicePort), token))
                        "Broadcast completed: result=0"
                    }
                    else -> error("Unexpected ADB command")
                }
            }
        }
    }

    private class Launch(val peerId: String, val endpoint: RelayEndpoint)
}
