package adbpeerlink

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Receives settings from the ADB launcher. The library manifest requires android.permission.DUMP for senders. */
class AdbPeerLaunchReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        AdbPeerLaunch.read(intent)?.let(AdbPeerLink::receive)
    }
}
