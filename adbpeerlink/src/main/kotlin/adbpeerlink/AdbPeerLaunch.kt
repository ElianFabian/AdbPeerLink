package adbpeerlink

import android.content.Intent
import android.os.Build
import java.util.Base64

/** Connection settings and device identity provided by the host's ADB launcher. */
internal class AdbPeerLaunch(
    val endpoint: RelayEndpoint,
    val serial: String,
    val peerId: String,
    deviceModel: String = Build.MODEL.orEmpty(),
    deviceManufacturer: String = Build.MANUFACTURER.orEmpty(),
) {
    val deviceName: String

    init {
        require(serial.isNotBlank() && serial.length <= 90 && serial.none(Char::isISOControl)) { "Invalid ADB serial" }
        require(endpoint.port in 1..65535) { "Invalid device-side relay port" }
        require(endpoint.token.length in 16..128) { "Invalid relay token length" }
        deviceName = androidDeviceName(deviceManufacturer, deviceModel) ?: "Android device"
        Peer(peerId, deviceName)
    }

    /** Joins with the host-assigned ID and defaults to the device manufacturer and model as the display name. */
    suspend fun connectToRelay(localPeerName: String = deviceName, localPeerMetadata: String? = null): PeerLink =
        PeerLink.connectToRelay(endpoint, Peer(id = peerId, name = localPeerName, metadata = localPeerMetadata))


    companion object {
        internal const val SERIAL_EXTRA = "adbpeerlink.sample.serial"

        internal fun read(intent: Intent): AdbPeerLaunch? {
            val encodedSerial = intent.getStringExtra(SERIAL_EXTRA) ?: return null
            val token = intent.getStringExtra(AndroidTestConfig.TOKEN) ?: return null
            val peerId = intent.getStringExtra(AndroidTestConfig.PEER_ID) ?: return null
            val port = intent.getIntExtra(AndroidTestConfig.PORT, 0)
            return try {
                val serial = Base64.getUrlDecoder().decode(encodedSerial).toString(Charsets.UTF_8)
                AdbPeerLaunch(RelayEndpoint(port, token), serial, peerId)
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }
}
