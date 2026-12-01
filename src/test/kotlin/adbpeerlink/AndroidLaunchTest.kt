package adbpeerlink

import adbpeerlink.transport.AndroidTestConfig
import adbpeerlink.transport.Peer
import adbpeerlink.transport.RelayEndpoint
import adbpeerlink.transport.RelayPeerLink

import java.io.IOException
import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.runBlocking

class AndroidLaunchTest {
    @Test
    fun `A and B must both explicitly report ready`() {
        LaunchFixture().use { fixture ->
            fixture.readyB = false
            val failure = assertThrows(IOException::class.java) {
                fixture.run.launchAndroidTests(COMPONENT, readinessTimeoutMillis = 150)
            }
            assertTrue(failure.message.orEmpty().contains("B registered but did not report ready"))
            assertEquals(listOf("B", "A"), fixture.stopped)
            assertTrue(fixture.mappings.isEmpty())
        }
    }

    @Test
    fun `an Android launch error rolls back A and redacts the token`() {
        LaunchFixture().use { fixture ->
            fixture.launchError = true
            val failure = assertThrows(IOException::class.java) {
                fixture.run.launchAndroidTests(COMPONENT)
            }
            assertTrue(failure.message.orEmpty().contains("B"))
            assertFalse(failure.stackTraceToString().contains(fixture.token))
            assertEquals(listOf("B", "A"), fixture.stopped)
            assertTrue(fixture.mappings.isEmpty())
        }
    }

    @Test
    fun `a peer that connected and left cannot satisfy readiness`() {
        LaunchFixture().use { fixture ->
            fixture.disconnectA = true
            val failure = assertThrows(IOException::class.java) {
                fixture.run.launchAndroidTests(COMPONENT, readinessTimeoutMillis = 150)
            }
            assertTrue(failure.message.orEmpty().contains("A did not register"))
            assertTrue(fixture.mappings.isEmpty())
        }
    }

    @Test
    fun `interrupting startup still releases both endpoint requests and tunnels`() {
        LaunchFixture().use { fixture ->
            fixture.interruptB = true
            assertThrows(InterruptedException::class.java) { fixture.run.launchAndroidTests(COMPONENT) }
            assertEquals(listOf("B", "A"), fixture.stopped)
            assertTrue(fixture.mappings.isEmpty())
        }
    }

    @Test
    fun `A and B become ready and stay connected until the run closes`() {
        LaunchFixture().use { fixture ->
            fixture.run.launchAndroidTests(COMPONENT)
            assertTrue(fixture.stopped.isEmpty())
            fixture.run.close()
            assertEquals(listOf("B", "A"), fixture.stopped)
            assertTrue(fixture.mappings.isEmpty())
        }
    }

    @Test
    fun `a passing run waits for a result from both A and B`() {
        LaunchFixture().use { fixture ->
            fixture.run.launchAndroidTests(COMPONENT)
            fixture.result("A", passed = true)
            fixture.result("B", passed = true)
            fixture.run.awaitAndroidTestResult(timeoutMillis = 500)
        }
    }

    @Test
    fun `B failing is reported even while A is still running`() {
        LaunchFixture().use { fixture ->
            fixture.run.launchAndroidTests(COMPONENT)
            fixture.result("B", passed = false)
            val failure = assertThrows(IOException::class.java) {
                fixture.run.awaitAndroidTestResult(timeoutMillis = 500)
            }
            assertTrue(failure.message.orEmpty().contains("peer B failed"))
        }
    }

    @Test
    fun `the result deadline identifies the outstanding peer`() {
        LaunchFixture().use { fixture ->
            fixture.run.launchAndroidTests(COMPONENT)
            fixture.result("A", passed = true)
            val failure = assertThrows(IOException::class.java) {
                fixture.run.awaitAndroidTestResult(timeoutMillis = 100)
            }
            assertTrue(failure.message.orEmpty().contains("Timed out waiting for test results from B"))
        }
    }

    @Test
    fun `a disconnect before results fails the test`() {
        LaunchFixture().use { fixture ->
            fixture.run.launchAndroidTests(COMPONENT)
            fixture.disconnect("B")
            val failure = assertThrows(IOException::class.java) {
                fixture.run.awaitAndroidTestResult(timeoutMillis = 500)
            }
            assertTrue(failure.message.orEmpty().contains("B disconnected"))
        }
    }

    @Test
    fun `a missing reverse tunnel reports the command before launching either service`() {
        LaunchFixture().use { fixture ->
            fixture.mappings.remove("2")
            val failure = assertThrows(IOException::class.java) {
                fixture.run.launchAndroidTests(COMPONENT)
            }
            assertTrue(failure.message.orEmpty().contains("adb -s \"B\" reverse --list"))
            assertTrue(fixture.started.isEmpty())
            assertTrue(fixture.mappings.isEmpty())
        }
    }

    @Test
    fun `a tunnel to a different relay is rejected and preserved`() {
        LaunchFixture().use { fixture ->
            val otherRelay = if (fixture.mappings.getValue("2") == 9090) 9091 else 9090
            fixture.mappings["2"] = otherRelay
            val failure = assertThrows(IOException::class.java) {
                fixture.run.launchAndroidTests(COMPONENT)
            }
            assertTrue(failure.message.orEmpty().contains("tcp:41002"))
            assertTrue(fixture.started.isEmpty())
            assertEquals(mapOf("2" to otherRelay), fixture.mappings)
        }
    }

    @Test
    fun `the sample launches existing apps in each current Android user`() {
        LaunchFixture().use { fixture ->
            fixture.run.launchSample()
            assertEquals(listOf("A" to "0", "B" to "10"), fixture.sampleStarts)
        }
    }

    @Test
    fun `the sample reports the missing app and launches neither peer`() {
        LaunchFixture().use { fixture ->
            fixture.missingSampleOnB = true
            val failure = assertThrows(IOException::class.java) { fixture.run.launchSample() }

            assertTrue(failure.message.orEmpty().contains("peer B (B), Android user 10"))
            assertTrue(failure.message.orEmpty().contains("sample-debug.apk"))
            assertTrue(fixture.sampleStarts.isEmpty())
        }
    }
    @Test
    fun `a custom app receives the ADB serial and relay endpoint for each selected device`() {
        LaunchFixture("com.example.app/.MainActivity").use { fixture ->
            fixture.run.launchAndroidApp("com.example.app/.MainActivity")

            assertEquals(listOf("A" to "0", "B" to "10"), fixture.sampleStarts)
            assertEquals(mapOf("A" to "A", "B" to "B"), fixture.launchSerials)
        }
    }

    @Test
    fun `an app can join from the broadcast without launching an activity`() {
        LaunchFixture("com.example.app/.MainActivity").use { fixture ->
            fixture.run.configureAndroidApp("com.example.app")

            assertTrue(fixture.sampleStarts.isEmpty())
            assertEquals(mapOf("A" to "A", "B" to "B"), fixture.launchSerials)
        }
    }

    private class LaunchFixture(private val appComponent: String = "adbpeerlink.sample/.MainActivity") : AutoCloseable {
        val mappings = mutableMapOf<String, Int>()
        val started = mutableListOf<String>()
        val stopped = mutableListOf<String>()
        val sampleStarts = mutableListOf<Pair<String, String>>()
        val launchSerials = mutableMapOf<String, String>()
        var missingSampleOnB = false
        private val links = mutableMapOf<String, RelayPeerLink>()
        private var nextPort = 41001
        var launchError = false
        var disconnectA = false
        var interruptB = false
        var readyB = true
        lateinit var token: String
        private lateinit var runId: String

        val run = AdbClient { args ->
            val transport = args.getOrNull(1).orEmpty()
            when {
                args.first() == "devices" ->
                    "List of devices attached\nA device transport_id:1\nB device transport_id:2\n"
                "getprop" in args -> "launch-device-$transport"
                "--no-rebind" in args -> {
                    mappings[transport] = args.last().substringAfter(':').toInt()
                    (nextPort++).toString()
                }
                "--list" in args -> mappings[transport]?.let {
                    "local tcp:${41000 + transport.toInt()} tcp:$it"
                }.orEmpty()
                "--remove" in args -> {
                    mappings.remove(transport)
                    ""
                }
                "get-current-user" in args -> if (transport == "1") "0" else "10"
                "pm" in args && "path" in args -> {
                    assertEquals(if (transport == "1") "0" else "10", args[args.indexOf("--user") + 1])
                    assertEquals(appComponent.substringBefore('/'), args.last())
                    if (transport == "2" && missingSampleOnB) throw IOException("Package not found")
                    "package:/sample.apk"
                }
                appComponent in args -> {
                    assertTrue("start" in args)
                    assertTrue(AndroidTestConfig.TOKEN !in args)
                    assertTrue("adbpeerlink.sample.serial" !in args)
                    val peer = if (transport == "1") "A" else "B"
                    val user = args[args.indexOf("--user") + 1]
                    assertTrue(peer !in launchSerials)
                    sampleStarts.add(peer to user)
                    "Starting activity"
                }
                "${appComponent.substringBefore('/')}/adbpeerlink.AdbPeerLaunchReceiver" in args -> {
                    assertTrue("broadcast" in args)
                    assertEquals(if (transport == "1") "0" else "10", args[args.indexOf("--user") + 1])
                    val peer = args[args.indexOf(AndroidTestConfig.PEER_ID) + 1]
                    val encodedSerial = args[args.indexOf("adbpeerlink.sample.serial") + 1]
                    launchSerials[peer] = java.util.Base64.getUrlDecoder().decode(encodedSerial).toString(Charsets.UTF_8)
                    assertEquals((41000 + transport.toInt()).toString(), args[args.indexOf(AndroidTestConfig.PORT) + 1])
                    val token = args[args.indexOf(AndroidTestConfig.TOKEN) + 1]
                    links[peer] = runBlocking {
                        RelayPeerLink.connect(RelayEndpoint(mappings.getValue(transport), token), Peer(peer, peer))
                    }
                    "Broadcast completed: result=0"
                }
                AndroidTestConfig.STOP_ACTION in args -> {
                    assertEquals(runId, args[args.indexOf(AndroidTestConfig.RUN_ID) + 1])
                    val peer = if (transport == "1") "A" else "B"
                    stopped.add(peer)
                    links.remove(peer)?.close()
                    "Starting service"
                }
                AndroidTestConfig.START_ACTION in args -> {
                    val peer = args[args.indexOf(AndroidTestConfig.PEER_ID) + 1]
                    started.add(peer)
                    token = args[args.indexOf(AndroidTestConfig.TOKEN) + 1]
                    runId = args[args.indexOf(AndroidTestConfig.RUN_ID) + 1]
                    if (peer == "B" && interruptB) throw InterruptedException()
                    if (peer == "B" && launchError) {
                        "Error: unable to launch $token"
                    } else {
                        val link = runBlocking {
                            RelayPeerLink.connect(RelayEndpoint(mappings.getValue(transport), token), Peer(peer, peer))
                        }
                        links[peer] = link
                        if (peer == "A" || readyB) runBlocking { link.reportTestReady() }
                        if (peer == "A" && disconnectA) link.close()
                        "Starting service"
                    }
                }
                else -> error("Unexpected ADB command")
            }
        }.startRun()

        fun result(peer: String, passed: Boolean) = runBlocking {
            links.getValue(peer).reportTestResult(passed)
        }

        fun disconnect(peer: String) = links.getValue(peer).close()

        override fun close() {
            run.close()
            links.values.forEach(RelayPeerLink::close)
        }
    }

    private companion object {
        const val COMPONENT = "example.test/.TestService"
    }
}
