package adbpeerlink.sample

import adbpeerlink.AdbPeerLaunchReceiver
import adbpeerlink.AndroidTestConfig
import adbpeerlink.Peer
import adbpeerlink.PeerLink
import adbpeerlink.transport.RelayServer
import android.content.ContextWrapper
import android.content.Intent
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import java.nio.ByteBuffer
import java.util.Base64
import java.util.concurrent.Executors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SampleViewModelTest {
    private val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()

    private val relay = RelayServer()
    private lateinit var model: SampleViewModel

    @Before fun setMain() {
        Dispatchers.setMain(main)
        publishLaunch()
        model = runBlocking(main) { SampleViewModel() }
    }

    private fun publishLaunch(server: RelayServer = relay, serial: String = "serial-A") {
        val encodedSerial = Base64.getUrlEncoder().withoutPadding().encodeToString(serial.encodeToByteArray())
        val intent = object : Intent() {
            override fun getStringExtra(name: String): String? = when (name) {
                AndroidTestConfig.TOKEN -> server.endpoint.token
                AndroidTestConfig.PEER_ID -> "A"
                "adbpeerlink.sample.serial" -> encodedSerial
                else -> null
            }

            override fun getIntExtra(name: String, defaultValue: Int): Int =
                if (name == AndroidTestConfig.PORT) server.endpoint.port else defaultValue
        }
        AdbPeerLaunchReceiver().onReceive(ContextWrapper(null), intent)
    }

    @Test fun resendingTheSameSettingsReconnectsTheViewModel() = runBlocking {
        withTimeout(10_000) {
            model.state.first { it.relay.available }
            relay.disconnectPeer("A")
            model.state.first { !it.relay.available }
            publishLaunch()
            assertEquals("A", model.state.first { it.relay.available }.relay.localPeer?.id)
        }
    }

    @After fun resetMain() {
        relay.close()
        runBlocking { model.viewModelScope.coroutineContext[Job]!!.cancelAndJoin() }
        Dispatchers.resetMain()
        main.close()
    }

    @Test fun `new launch settings replace the relay without recreating the ViewModel`() = runBlocking<Unit> {
        withTimeout(10_000) {
            model.state.first { it.relay.available }
            PeerLink.connectToRelay(relay.endpoint, Peer(id = "B")).use { observer ->
                observer.peers.first { peers -> peers.any { it.id == "A" } }
                RelayServer().use { nextRelay ->
                    publishLaunch(nextRelay, serial = "serial-B")
                    val joined = model.state.first { it.relay.localPeer?.name?.endsWith("\nserial-B") == true }
                    assertEquals("A", joined.relay.localPeer?.id)
                    observer.peers.first { peers -> peers.none { it.id == "A" } }
                }
            }
        }
    }

    @Test fun `losing the relay clears the registered identity and active peer operations`() = runBlocking {
        withTimeout(10_000) {
            val registered = model.state.first { it.relay.available }
            assertEquals(Peer("A", "Android device\nserial-A"), registered.relay.localPeer)

            PeerLink.connectToRelay(relay.endpoint, Peer(id = "B")).use { b ->
                withContext(main) {
                    model.sendAction(SampleAction.StartScan)
                    model.sendAction(SampleAction.ToggleListening)
                }
                model.state.first { b.localPeer in it.relay.discovered && it.relay.listening }
                b.connect("A").use {
                    model.state.first { b.localPeer in it.relay.connected && it.recipient == Recipient.Device("B") }
                    relay.close()
                    val closed = model.state.first {
                        !it.relay.available && it.recipient == Recipient.None && it.relay.status.startsWith("Relay disconnected")
                    }
                    assertNull(closed.relay.localPeer)
                    assertFalse(closed.relay.available)
                    assertFalse(closed.relay.listening)
                    assertFalse(closed.relay.scanning)
                    assertEquals(emptyList<Peer>(), closed.relay.discovered)
                    assertEquals(emptyList<Peer>(), closed.relay.connected)
                    assertEquals(Recipient.None, closed.recipient)
                }
            }
        }
    }

    @Test fun `an outgoing connection leaves the pending list when the peer accepts`() = runBlocking {
        withTimeout(10_000) {
            model.state.first { it.relay.available }
            PeerLink.connectToRelay(relay.endpoint, Peer(id = "B")).use { b ->
                withContext(main) { model.sendAction(SampleAction.Connect(b.localPeer)) }
                model.state.first { "B" in it.relay.connecting }
                b.accept().use {
                    val connected = model.state.first { b.localPeer in it.relay.connected && it.relay.connecting.isEmpty() }
                    assertEquals(Recipient.Device("B"), connected.recipient)
                    withContext(main) { model.sendAction(SampleAction.Disconnect("B")) }
                    val disconnected = model.state.first { it.relay.connected.isEmpty() && it.recipient == Recipient.None }
                    assertEquals("A", disconnected.relay.localPeer?.id)
                }
            }
        }
    }

    @Test fun `disconnecting B leaves the draft unaddressed while C stays connected`() = runBlocking {
        withTimeout(10_000) {
            model.state.first { it.relay.available }
            withContext(main) { model.sendAction(SampleAction.ToggleListening) }
            PeerLink.connectToRelay(relay.endpoint, Peer(id = "B")).use { b ->
                PeerLink.connectToRelay(relay.endpoint, Peer(id = "C")).use { c ->
                    b.connect("A").use {
                        model.state.first { it.recipient == Recipient.Device("B") }
                        c.connect("A").use { session ->
                            model.state.first { it.relay.connected.size == 2 }
                            withContext(main) {
                                model.sendAction(SampleAction.EditDraft("For B"))
                                model.sendAction(SampleAction.Disconnect("B"))
                            }
                            val remaining = model.state.first { it.relay.connected == listOf(c.localPeer) && it.relay.status == "Disconnected from B" }
                            assertEquals(Recipient.None, remaining.recipient)
                            assertEquals("For B", remaining.draft)

                            withContext(main) {
                                model.sendAction(SampleAction.Send)
                                model.sendAction(SampleAction.SelectRecipient("C"))
                                model.sendAction(SampleAction.EditDraft("For C"))
                                model.sendAction(SampleAction.Send)
                            }
                            val length = ByteBuffer.wrap(session.readExactly(Int.SIZE_BYTES)).int
                            assertEquals("For C", session.readExactly(length).decodeToString())
                            model.state.first { it.messages.any { message -> message.text == "For C" } }
                            withContext(main) { model.sendAction(SampleAction.ClearMessages) }
                            val cleared = model.state.first { it.messages.isEmpty() }
                            assertEquals(Recipient.Device("C"), cleared.recipient)
                        }
                    }
                }
            }
        }
    }
}
