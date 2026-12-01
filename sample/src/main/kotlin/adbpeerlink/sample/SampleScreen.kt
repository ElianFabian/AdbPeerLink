package adbpeerlink.sample

import adbpeerlink.Peer
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.first

private val SampleColors = darkColorScheme(
    primary = Color(0xFF73E3CB),
    onPrimary = Color(0xFF10231F),
    background = Color(0xFF101821),
    onBackground = Color(0xFFEDF5F9),
    surface = Color(0xFF192531),
    onSurface = Color(0xFFEDF5F9),
    surfaceVariant = Color(0xFF2B3D4B),
    onSurfaceVariant = Color(0xFFABBECC),
    outline = Color(0xFF617888),
)

@Composable
internal fun SampleScreen(state: SampleUiState, onAction: (SampleAction) -> Unit) {
    MaterialTheme(colorScheme = SampleColors) {
        Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize()) {
            val listState = rememberLazyListState()
            LaunchedEffect(state.messages.lastOrNull()) {
                if (state.messages.isNotEmpty()) {
                    val count = snapshotFlow { listState.layoutInfo.totalItemsCount }.first { it >= state.messages.size + 4 }
                    listState.animateScrollToItem(count - 1)
                }
            }
            Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).imePadding()) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text("PeerLink", style = MaterialTheme.typography.headlineLarge, modifier = Modifier.semantics { heading() })
                            state.relay.localPeer?.let { DeviceIdentity(it) }
                            Text(state.relay.status, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    item { DiscoveredDevices(state.relay, onAction) }
                    item { ConnectedDevices(state.relay.connected, onAction) }
                    item {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Messages", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f).semantics { heading() })
                            TextButton(
                                onClick = { onAction(SampleAction.ClearMessages) },
                                enabled = state.messages.isNotEmpty(),
                            ) { Text("Clear") }
                        }
                        if (state.messages.isEmpty()) {
                            Text("No messages yet", color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))
                        }
                    }
                    items(state.messages) { message ->
                        val canReply = message.direction == MessageDirection.RECEIVED &&
                            state.relay.connected.any { it.id == message.peer.id }
                        MessageCard(message, canReply) { onAction(SampleAction.SelectRecipient(message.peer.id)) }
                    }
                }
                Composer(state, onAction)
            }
        }
    }
}

@Composable
private fun DiscoveredDevices(state: RelayUiState, onAction: (SampleAction) -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Discovered devices", style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
            if (state.discovered.isEmpty()) {
                Text(
                    if (state.scanning) "Looking for devices on this relay…" else "No discovered devices",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            for (peer in state.discovered) {
                val connected = state.connected.any { it.id == peer.id }
                val connecting = peer.id in state.connecting
                DeviceRow(peer, onClick = {
                    if (connected) onAction(SampleAction.SelectRecipient(peer.id))
                    else if (!connecting) onAction(SampleAction.Connect(peer))
                }) {
                    if (connected) {
                        Text("Connected", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        OutlinedButton(
                            onClick = { onAction(SampleAction.Connect(peer)) },
                            enabled = state.available && !connecting,
                            modifier = Modifier.semantics { contentDescription = "Connect to ${peer.displayName} ${peer.adbSerial}" },
                        ) {
                            Text(if (connecting) "Connecting…" else "Connect")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ConnectedDevices(devices: List<Peer>, onAction: (SampleAction) -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Connected devices", style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
            if (devices.isEmpty()) Text("No connected devices", color = MaterialTheme.colorScheme.onSurfaceVariant)
            for (peer in devices) {
                DeviceRow(peer, onClick = { onAction(SampleAction.SelectRecipient(peer.id)) }) {
                    OutlinedButton(
                        onClick = { onAction(SampleAction.Disconnect(peer.id)) },
                        modifier = Modifier.semantics { contentDescription = "Disconnect ${peer.displayName} ${peer.adbSerial}" },
                    ) {
                        Text("Disconnect")
                    }
                }
            }
        }
    }
}

@Composable
private fun DeviceRow(peer: Peer, onClick: () -> Unit, action: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).clickable(onClick = onClick).padding(vertical = 8.dp)) { DeviceIdentity(peer) }
        action()
    }
}

@Composable
private fun DeviceIdentity(peer: Peer) {
    Text(peer.displayName, style = MaterialTheme.typography.titleSmall)
    if (peer.adbSerial.isNotEmpty()) {
        Text(peer.adbSerial, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun MessageCard(message: SampleMessage, canReply: Boolean, onReply: () -> Unit) {
    val title = when (message.direction) {
        MessageDirection.RECEIVED -> "${message.peer.displayName} → You"
        MessageDirection.SENT -> "You → ${message.peer.displayName}"
        MessageDirection.FAILED -> "Could not send to ${message.peer.displayName}"
    }
    val received = message.direction == MessageDirection.RECEIVED
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth(), horizontalArrangement = if (received) Arrangement.Start else Arrangement.End) {
        Card(colors = CardDefaults.cardColors(containerColor = if (received) colors.surfaceVariant else colors.primaryContainer)) {
            Column(
                Modifier.widthIn(max = 280.dp).clickable(enabled = canReply, onClickLabel = "Select sender", onClick = onReply).padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(title, style = MaterialTheme.typography.labelLarge)
                if (message.peer.adbSerial.isNotEmpty()) Text(message.peer.adbSerial, style = MaterialTheme.typography.bodySmall)
                Text(message.text)
            }
        }
    }
}

@Composable
private fun Composer(state: SampleUiState, onAction: (SampleAction) -> Unit) {
    val connected = state.relay.connected
    val selectedDevice = (state.recipient as? Recipient.Device)?.let { target -> connected.find { it.id == target.id } }
    val hasTarget = selectedDevice != null || (state.recipient == Recipient.All && connected.isNotEmpty())
    val canSend = hasTarget && state.draft.isNotBlank() && !state.sending
    val send = { onAction(SampleAction.Send) }
    Surface(color = MaterialTheme.colorScheme.surface, tonalElevation = 3.dp) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            RecipientSelector(connected, state.recipient, selectedDevice, onAction)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = state.draft,
                    onValueChange = { onAction(SampleAction.EditDraft(it.take(4_000))) },
                    enabled = state.relay.available,
                    singleLine = true,
                    label = { Text("Message") },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { if (canSend) send() }),
                    modifier = Modifier.weight(1f),
                )
                Button(onClick = send, enabled = canSend) { Text("Send") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { onAction(if (state.relay.scanning) SampleAction.StopScan else SampleAction.StartScan) }, enabled = state.relay.available, modifier = Modifier.weight(1f)) {
                    Text(if (state.relay.scanning) "Stop scan" else "Scan")
                }
                OutlinedButton(onClick = { onAction(SampleAction.ToggleListening) }, enabled = state.relay.available, modifier = Modifier.weight(1f)) {
                    Text(if (state.relay.listening) "Stop listening" else "Listen")
                }
            }
        }
    }
}

@Composable
private fun RecipientSelector(
    devices: List<Peer>,
    recipient: Recipient,
    selectedDevice: Peer?,
    onAction: (SampleAction) -> Unit,
) {
    if (devices.isEmpty()) {
        Text("No connected devices", style = MaterialTheme.typography.labelLarge)
        return
    }
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { expanded = true }, modifier = Modifier.fillMaxWidth()) {
            when {
                selectedDevice != null -> Column { DeviceIdentity(selectedDevice) }
                recipient == Recipient.All -> Text("All connected devices")
                else -> Text("Select recipient")
            }
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            devices.forEach { device ->
                DropdownMenuItem(
                    text = { Column { DeviceIdentity(device) } },
                    onClick = {
                        onAction(SampleAction.SelectRecipient(device.id))
                        expanded = false
                    },
                )
            }
            DropdownMenuItem(
                text = { Text("All connected devices") },
                onClick = {
                    onAction(SampleAction.SelectAll)
                    expanded = false
                },
            )
        }
    }
}
