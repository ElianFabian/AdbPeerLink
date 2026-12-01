package adbpeerlink.sample

import adbpeerlink.AdbPeerLink
import adbpeerlink.Peer
import adbpeerlink.PeerLink
import adbpeerlink.PeerSession
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.EOFException
import java.io.IOException

internal class SampleViewModel : ViewModel() {
	private val link = MutableStateFlow<PeerLink?>(null)
	private val status = MutableStateFlow(RelayUiState().status)
	private val scan = MutableStateFlow<ScanState>(ScanState.Stopped())
	private val listenJob = MutableStateFlow<Job?>(null)
	private val pending = MutableStateFlow<Map<String, Job>>(emptyMap())
	private val connections = MutableStateFlow<Map<String, Connection>>(emptyMap())
	private val sendJob = MutableStateFlow<Job?>(null)
	private val sending = sendJob.map { it != null }
	private val recipient = MutableStateFlow<Recipient>(Recipient.None)
	private val messages = MutableStateFlow<List<SampleMessage>>(emptyList())
	private val draft = MutableStateFlow("")

	@OptIn(ExperimentalCoroutinesApi::class)
	private val relayState = link.flatMapLatest { activeLink ->
		if (activeLink == null) return@flatMapLatest status.map { RelayUiState(status = it) }

		val relay = combine(status, listenJob, pending, connections) { status, listener, attempts, sessions ->
			RelayUiState(
				localPeer = activeLink.localPeer,
				status = status,
				listening = listener != null,
				connecting = attempts.keys,
				connected = sessions.values.map { it.session.remotePeer },
			)
		}

		combine(relay, scan, activeLink.peers) { current, scanState, livePeers ->
			val visiblePeers = when (scanState) {
				ScanState.Active -> livePeers
				is ScanState.Stopped -> scanState.results
			}
			current.copy(scanning = scanState == ScanState.Active, discovered = visiblePeers)
		}
	}

	val state: StateFlow<SampleUiState> = combine(relayState, recipient, messages, draft, sending, ::SampleUiState)
		.stateIn(viewModelScope, SharingStarted.Eagerly, SampleUiState())

	init {
		viewModelScope.launch {
			AdbPeerLink.withLinks(
				localPeerName = { name, serial -> name.take(99 - serial.length) + "\n" + serial },
				onConnectionError = { failure ->
					Log.w("PeerLinkSample", "Failed to join the host relay", failure)
					status.value = "Could not join the relay. Check adbSample or adbWatch on your computer."
				},
				onLink = { connectedLink ->
					link.value = connectedLink
					status.value = "Ready · scan for peers or start listening"
					try {
						connectedLink.awaitDisconnected()
						status.value = "Relay disconnected. Waiting for settings from the host."
					} finally {
						closeConnections()
						scan.value = ScanState.Stopped()
						link.value = null
					}
				},
			)
		}
	}

	fun sendAction(action: SampleAction) {
		when (action) {
			SampleAction.StartScan -> {
				if (link.value != null) {
					scan.value = ScanState.Active
				}
			}
			SampleAction.StopScan -> {
				if (scan.value == ScanState.Active) {
					scan.value = ScanState.Stopped(link.value?.peers?.value.orEmpty())
				}
			}
			SampleAction.ToggleListening -> {
				val active = listenJob.value
				if (active != null) {
					listenJob.value = null
					active.cancel()
					status.value = "Stopped listening"
					return
				}

				val currentLink = link.value ?: return
				val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
					var failureMessage: String? = null
					try {
						while (true) {
							addConnection(currentLink.accept())
						}
					}
					catch (cancelled: CancellationException) {
						throw cancelled
					}
					catch (failure: IOException) {
						failureMessage = failure.message ?: "Could not accept a connection"
					}
					finally {
						if (listenJob.value === coroutineContext[Job]) {
							listenJob.value = null
							failureMessage?.let { status.value = it }
						}
					}
				}
				listenJob.value = job
				status.value = "Listening for incoming connections…"
				job.start()
			}

			is SampleAction.Connect -> {
				val peer = action.peer
				val currentLink = link.value ?: return
				if (peer.id in connections.value || peer.id in pending.value) return
				val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
					var failureMessage: String? = null
					try {
						addConnection(currentLink.connect(peer.id))
					}
					catch (cancelled: CancellationException) {
						throw cancelled
					}
					catch (failure: IOException) {
						failureMessage = failure.message ?: "Could not connect to ${peer.displayName}"
					}
					finally {
						if (pending.value[peer.id] === coroutineContext[Job]) {
							pending.value -= peer.id
							failureMessage?.let { status.value = it }
						}
					}
				}
				pending.value += peer.id to job
				status.value = "Connecting to ${peer.displayName}…"
				job.start()
			}
			is SampleAction.Disconnect -> {
				val peerId = action.peerId
				val connection = connections.value[peerId] ?: return
				removeConnection(peerId)
				connection.reader.cancel()
				connection.session.close()
				status.value = "Disconnected from ${connection.session.remotePeer.displayName}"
			}
			SampleAction.ClearMessages -> {
				messages.value = emptyList()
			}
			SampleAction.SelectAll -> {
				if (connections.value.isNotEmpty()) {
					recipient.value = Recipient.All
				}
			}
			is SampleAction.SelectRecipient -> {
				if (action.peerId in connections.value) {
					recipient.value = Recipient.Device(action.peerId)
				}
			}
			is SampleAction.EditDraft -> {
				draft.value = action.text
			}

			SampleAction.Send -> {
				if (sendJob.value != null) return
				val current = draft.value
				val targets = when (val target = recipient.value) {
					Recipient.None -> return
					Recipient.All -> connections.value.values.toList()
					is Recipient.Device -> listOfNotNull(connections.value[target.id])
				}
				if (targets.isEmpty() || current.isBlank()) {
					return
				}
				val bytes = current.encodeToByteArray()
				if (bytes.size > MAX_MESSAGE_BYTES) {
					status.value = "Message is too long. Use up to 16 KiB of text."
					return
				}
				val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
					try {
						val frame = encodeSampleMessage(bytes)
						val results = targets.map { connection ->
							async {
								val session = connection.session
								val direction = try {
									session.write(frame)
									MessageDirection.SENT
								}
								catch (_: IOException) {
									MessageDirection.FAILED
								}
								SampleMessage(session.remotePeer, current, direction)
							}
						}.awaitAll()
						results.forEach(::addMessage)
						if (results.any { it.direction == MessageDirection.SENT } && draft.value == current) {
							draft.value = ""
						}
					}
					finally {
						if (sendJob.value === coroutineContext[Job]) {
							sendJob.value = null
						}
					}
				}
				sendJob.value = job
				job.start()
			}
		}
	}

	private fun addConnection(session: PeerSession) {
		val peer = session.remotePeer
		if (peer.id in connections.value) {
			session.close()
			return
		}

		val reader = viewModelScope.launch(start = CoroutineStart.LAZY) {
			var endMessage = "${peer.displayName} disconnected"
			try {
				session.use {
					while (true) {
						addMessage(SampleMessage(peer, it.readSampleMessage(), MessageDirection.RECEIVED))
					}
				}
			}
			catch (_: EOFException) {
				// The other endpoint closed this stream.
			}
			catch (cancelled: CancellationException) {
				throw cancelled
			}
			catch (failure: IOException) {
				endMessage = "${peer.displayName} · ${failure.message ?: "Connection ended"}"
			}
			finally {
				if (connections.value[peer.id]?.reader === coroutineContext[Job]) {
					removeConnection(peer.id)
					status.value = endMessage
				}
			}
		}
		val wasEmpty = connections.value.isEmpty()
		connections.value += peer.id to Connection(session, reader)
		if (wasEmpty) {
			recipient.value = Recipient.Device(peer.id)
		}
		status.value = "Connected to ${peer.displayName}"
		reader.start()
	}

	private fun addMessage(message: SampleMessage) {
		messages.update { (it + message).takeLast(MAX_HISTORY) }
	}

	private fun removeConnection(id: String) {
		connections.value -= id
		if (connections.value.isEmpty() || recipient.value == Recipient.Device(id)) {
			recipient.value = Recipient.None
		}
	}

	private fun closeConnections() {
		val sender = sendJob.value
		sendJob.value = null
		sender?.cancel()

		val listener = listenJob.value
		listenJob.value = null
		listener?.cancel()

		val attempts = pending.value
		pending.value = emptyMap()
		attempts.values.forEach { it.cancel() }

		val sessions = connections.value
		connections.value = emptyMap()
		recipient.value = Recipient.None
		sessions.values.forEach { session ->
			session.reader.cancel()
			session.session.close()
		}
	}

	private sealed interface ScanState {
		data object Active : ScanState
		data class Stopped(val results: List<Peer> = emptyList()) : ScanState
	}

	private class Connection(val session: PeerSession, val reader: Job)

	companion object {
		private const val MAX_HISTORY = 50
	}
}


internal val Peer.displayName: String get() = name.substringBefore('\n')
internal val Peer.adbSerial: String get() = name.substringAfter('\n', missingDelimiterValue = "")
