package adbpeerlink

import android.util.Log
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull

/** Receives connection settings from the host launcher. */
object AdbPeerLink {
    private val latestLaunch = MutableStateFlow<AdbPeerLaunch?>(null)

    /**
     * Waits for the host and calls [onLink] for each successful connection.
     * The link is closed when the block ends, the caller is cancelled, or the host
     * sends settings again. Use [PeerLink.awaitDisconnected] inside the block to keep it open.
     * A failed connection calls [onConnectionError] and waits for another launch.
     * [localPeerName] can customize the device label using the model name and ADB serial.
     */
    suspend fun withLinks(
        localPeerName: (deviceName: String, adbSerial: String) -> String = { name, _ -> name },
        onConnectionError: (IOException) -> Unit = { Log.w("AdbPeerLink", "Could not join the host relay", it) },
        localPeerMetadata: String? = null,
        onLink: suspend (PeerLink) -> Unit,
    ) {
        latestLaunch.filterNotNull().collectLatest { launch ->
            val name = localPeerName(launch.deviceName, launch.serial)
            val link = try {
                launch.connectToRelay(name, localPeerMetadata)
            } catch (failure: IOException) {
                onConnectionError(failure)
                return@collectLatest
            }
            link.use { onLink(it) }
        }
    }

    internal fun receive(launch: AdbPeerLaunch) {
        latestLaunch.value = launch
    }
}
