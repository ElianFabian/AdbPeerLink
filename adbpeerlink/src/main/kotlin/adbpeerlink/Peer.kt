package adbpeerlink

import adbpeerlink.transport.Peer as TransportPeer
import android.os.Build
import java.util.UUID

/** An Android peer. Supply an ID to reuse an existing identity. */
data class Peer(
    val id: String = UUID.randomUUID().toString(),
    val name: String = androidDeviceName() ?: TransportPeer(id = id).name,
    val metadata: String? = null,
) {
    internal val transportPeer = TransportPeer(id, name, metadata)
}

internal fun TransportPeer.toAndroidPeer(): Peer = Peer(id, name, metadata)

internal fun androidDeviceName(
    deviceManufacturer: String = Build.MANUFACTURER.orEmpty(),
    deviceModel: String = Build.MODEL.orEmpty(),
): String? {
    val manufacturer = deviceManufacturer.filterNot(Char::isISOControl).trim()
    val model = deviceModel.filterNot(Char::isISOControl).trim()
    return when {
        model.isEmpty() -> manufacturer
        manufacturer.isEmpty() || model.equals(manufacturer, ignoreCase = true) ||
            model.startsWith("$manufacturer ", ignoreCase = true) -> model
        else -> "$manufacturer $model"
    }.take(100).ifEmpty { null }
}
