package adbpeerlink.sample

import adbpeerlink.Peer

internal data class SampleUiState(
    val relay: RelayUiState = RelayUiState(),
    val recipient: Recipient = Recipient.None,
    val messages: List<SampleMessage> = emptyList(),
    val draft: String = "",
    val sending: Boolean = false,
)

internal sealed interface Recipient {
    data object None : Recipient
    data object All : Recipient
    data class Device(val id: String) : Recipient
}

internal data class RelayUiState(
    val localPeer: Peer? = null,
    val status: String = "Start adbSample on your computer to join the relay.",
    val scanning: Boolean = false,
    val listening: Boolean = false,
    val discovered: List<Peer> = emptyList(),
    val connecting: Set<String> = emptySet(),
    val connected: List<Peer> = emptyList(),
) {
    val available: Boolean get() = localPeer != null
}

internal data class SampleMessage(val peer: Peer, val text: String, val direction: MessageDirection)

internal enum class MessageDirection { RECEIVED, SENT, FAILED }

internal sealed interface SampleAction {
    data object StartScan : SampleAction
    data object StopScan : SampleAction
    data object ToggleListening : SampleAction
    data class Connect(val peer: Peer) : SampleAction
    data class Disconnect(val peerId: String) : SampleAction
    data class SelectRecipient(val peerId: String) : SampleAction
    data object SelectAll : SampleAction
    data object ClearMessages : SampleAction
    data class EditDraft(val text: String) : SampleAction
    data object Send : SampleAction
}
