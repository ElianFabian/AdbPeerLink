package adbpeerlink

import adbpeerlink.transport.RelayServer

import java.io.IOException
import java.util.concurrent.TimeUnit

/** Maintains the device mappings for one interactive relay. Call from the host runner thread. */
internal class AdbDeviceWatcher(
    private val adb: AdbClient,
    private val run: AdbRun,
    private val activity: String,
    private val nowMillis: () -> Long = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) },
    private val report: (String) -> Unit,
) {
    private val attached = linkedMapOf<AdbDevice, Attachment>()
    private val failures = mutableMapOf<AdbDevice, String>()

    fun refresh() {
        val available = adb.devices().filter { it.state == "device" }.toSet()
        failures.keys.retainAll(available)
        val iterator = attached.iterator()
        while (iterator.hasNext()) {
            val (device, attachment) = iterator.next()
            val online = device in available
            if (online) {
                val tunnelAvailable = hasTunnel(device, attachment) ?: continue
                if (tunnelAvailable) {
                    checkRegistration(device, attachment)
                    continue
                }
            }

            iterator.remove()
            try {
                run.detachAndroidApp(attachment.peer, transportAvailable = online)
                report(if (online) "Tunnel lost on ${device.serial}. Reconnecting." else "Disconnected ${device.serial}")
            } catch (failure: IOException) {
                report("Could not finish cleanup for ${device.serial}: ${failure.message}")
            }
        }

        val identities = attached.values.mapTo(mutableSetOf()) { it.identity }
        for (device in available) {
            if (device in attached || attached.size >= RelayServer.MAX_PEERS) continue
            try {
                val identity = adb.identity(device)
                if (identity in identities) continue
                val peer = run.attachAndroidApp(device, identity, activity)
                attached[device] = Attachment(identity, peer, nowMillis())
                identities.add(identity)
                failures.remove(device)
                report("Waiting for ${device.serial} to join the relay")
            } catch (failure: IOException) {
                reportFailure(device, failure)
            }
        }
    }

    private fun checkRegistration(device: AdbDevice, attachment: Attachment) {
        if (run.isAndroidAppRegistered(attachment.peer)) {
            if (!attachment.registered) report("Connected ${device.serial} to the relay")
            attachment.registered = true
            failures.remove(device)
            return
        }

        if (!attachment.registered && nowMillis() - attachment.lastLaunch < JOIN_TIMEOUT_MILLIS) return

        attachment.registered = false
        try {
            run.redeliverAndroidApp(attachment.peer, activity.substringBefore('/'))
            failures.remove(device)
            report("Waiting for ${device.serial} to rejoin the relay")
        } catch (failure: IOException) {
            reportFailure(device, failure)
        } finally {
            attachment.lastLaunch = nowMillis()
        }
    }

    private fun hasTunnel(device: AdbDevice, attachment: Attachment): Boolean? = try {
        run.hasAndroidAppTunnel(attachment.peer)
    } catch (failure: IOException) {
        reportFailure(device, failure)
        null
    }

    private fun reportFailure(device: AdbDevice, failure: IOException) {
        val message = failure.message ?: "ADB command failed"
        if (failures.put(device, message) != message) report("${device.serial}: $message")
    }

    private class Attachment(val identity: String, val peer: String, var lastLaunch: Long) {
        var registered = false
    }

    private companion object {
        const val JOIN_TIMEOUT_MILLIS = 20_000L
    }
}
