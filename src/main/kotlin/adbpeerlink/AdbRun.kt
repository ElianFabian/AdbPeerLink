package adbpeerlink

import adbpeerlink.transport.AndroidTestConfig
import adbpeerlink.transport.RelayEndpoint
import adbpeerlink.transport.RelayServer

import java.io.Closeable
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.util.Base64
import java.util.UUID

internal class AdbReverseException(message: String, cause: IOException? = null) : IOException(message, cause)

class AdbRun private constructor(private val adb: AdbClient) : Closeable {
    private val mappings = linkedMapOf<String, Mapping>()
    private val detachedPorts = mutableMapOf<String, MutableSet<Int>>()
    private var relay: RelayServer? = null
    private var closed = false
    private val launched = mutableListOf<Launch>()
    private var testReady = false

    /** Device-side endpoints keyed by peer role, in selection order. */
    val endpoints: Map<String, RelayEndpoint>
        get() {
            val server = checkNotNull(relay) { "The ADB run is closed" }
            return mappings.mapValues { (_, mapping) -> RelayEndpoint(mapping.port, server.endpoint.token) }
        }

    /**
     * Starts an installed foreground test service on both devices and waits for the two ready signals.
     * A failed or interrupted launch closes this run.
     */
    @Synchronized
    fun launchAndroidTests(component: String, readinessTimeoutMillis: Long = 15_000) {
        require(component.matches(Regex("[A-Za-z0-9_.]+/[A-Za-z0-9_.]+"))) { "Invalid Android service component" }
        require(readinessTimeoutMillis > 0) { "Readiness timeout must be positive" }
        val server = checkNotNull(relay) { "The ADB run is closed" }
        check(launched.isEmpty()) { "Android test endpoints are already launched" }
        val runId = UUID.randomUUID().toString()
        try {
            mappings.values.forEach { verifyReverseTunnel(it, server.port) }
            for ((peer, mapping) in mappings) {
                launched.add(Launch(mapping, component, runId))
                val output = try {
                    adb.forDevice(mapping.device, "shell", "am", "start-foreground-service", "-n", component,
                        "-a", AndroidTestConfig.START_ACTION, "--es", AndroidTestConfig.RUN_ID, runId,
                        "--es", AndroidTestConfig.PEER_ID, peer, "--ei", AndroidTestConfig.PORT, mapping.port.toString(),
                        "--es", AndroidTestConfig.TOKEN, server.endpoint.token)
                } catch (interrupted: InterruptedException) {
                    throw interrupted
                } catch (_: IOException) {
                    throw IOException("Could not send the test launch to peer $peer on ${mapping.device.serial}")
                }
                if (activityManagerFailed(output)) {
                    throw IOException("Android rejected the test service launch for peer $peer on ${mapping.device.serial}. Check that $component is installed and accepts ADB launches.")
                }
            }
            server.awaitTestReady(mappings.keys, readinessTimeoutMillis)
            testReady = true
        } catch (failure: Exception) {
            try {
                close()
            } catch (cleanup: Exception) {
                failure.addSuppressed(cleanup)
            }
            throw failure
        }
    }

    /** Waits for both Android test endpoints to pass, or throws on failure, disconnect or timeout. */
    fun awaitAndroidTestResult(timeoutMillis: Long = 60_000) {
        require(timeoutMillis > 0) { "Test timeout must be positive" }
        val server = synchronized(this) {
            check(testReady) { "Launch the Android test endpoints first" }
            checkNotNull(relay) { "The ADB run is closed" }
        }
        server.awaitTestResult(mappings.keys, timeoutMillis)
    }

    /** Opens the installed app, broadcasts relay settings, and waits for all selected devices to join. */
    @Synchronized
    fun launchAndroidApp(component: String, readinessTimeoutMillis: Long = 20_000) {
        require(component.matches(Regex("[A-Za-z0-9_.]+/[A-Za-z0-9_.]+"))) { "Invalid Android activity component" }
        val packageName = component.substringBefore('/')
        prepareAndroidApp(packageName, component, readinessTimeoutMillis, "Install the app in that profile and retry.")
    }

    /** Sends settings to an app that can join without opening an Activity. */
    @Synchronized
    fun configureAndroidApp(packageName: String, readinessTimeoutMillis: Long = 20_000) {
        require(packageName.matches(Regex("[A-Za-z0-9_.]+"))) { "Invalid Android package name" }
        prepareAndroidApp(packageName, null, readinessTimeoutMillis, "Install the app in that profile and retry.")
    }

    @Synchronized
    internal fun launchSample() = prepareAndroidApp(
        "adbpeerlink.sample",
        "adbpeerlink.sample/.MainActivity",
        20_000,
        "Install sample/build/outputs/apk/debug/sample-debug.apk in that profile and run adbSample again.",
    )

    private fun prepareAndroidApp(
        packageName: String,
        activity: String?,
        readinessTimeoutMillis: Long,
        installHint: String,
    ) {
        require(readinessTimeoutMillis > 0) { "Readiness timeout must be positive" }
        val server = checkNotNull(relay) { "The ADB run is closed" }
        val users = mappings.mapValues { (peer, mapping) ->
            installedUser(peer, mapping.device, packageName, installHint)
        }
        mappings.values.forEach { verifyReverseTunnel(it, server.port) }
        for ((peer, mapping) in mappings) {
            deliverAndroidSettings(peer, mapping, packageName, activity, users.getValue(peer), server)
        }
        server.awaitAppPeers(mappings.keys, timeoutMillis = readinessTimeoutMillis)
    }

    private fun installedUser(peer: String?, device: AdbDevice, packageName: String, installHint: String): Int {
        val target = if (peer == null) device.serial else "peer $peer (${device.serial})"
        val user = adb.forDevice(device, "shell", "am", "get-current-user").trim().toIntOrNull()
            ?: throw IOException("Could not determine the Android user for $target")
        val missing = "$packageName is unavailable for $target, Android user $user. $installHint"
        val installed = try {
            adb.forDevice(device, "shell", "pm", "path", "--user", user.toString(), packageName)
        } catch (failure: IOException) {
            throw IOException(missing, failure)
        }
        if (installed.lineSequence().none { it.startsWith("package:") }) throw IOException(missing)
        return user
    }

    private fun deliverAndroidSettings(
        peer: String,
        mapping: Mapping,
        packageName: String,
        activity: String?,
        androidUser: Int,
        server: RelayServer,
    ) {
        val user = androidUser.toString()
        if (activity != null) {
            val output = try {
                adb.forDevice(mapping.device, "shell", "am", "start", "--user", user, "-n", activity)
            } catch (_: IOException) {
                throw IOException("Could not launch $packageName on peer $peer (${mapping.device.serial})")
            }
            if (activityManagerFailed(output)) {
                throw IOException("Android rejected $packageName launch on peer $peer (${mapping.device.serial})")
            }
        }

        val serial = Base64.getUrlEncoder().withoutPadding().encodeToString(mapping.device.serial.toByteArray(Charsets.UTF_8))
        val output = try {
            adb.forDevice(mapping.device, "shell", "am", "broadcast", "--user", user,
                "-n", "$packageName/adbpeerlink.AdbPeerLaunchReceiver",
                "--es", AndroidTestConfig.PEER_ID, peer,
                "--ei", AndroidTestConfig.PORT, mapping.port.toString(),
                "--es", AndroidTestConfig.TOKEN, server.endpoint.token,
                "--es", "adbpeerlink.sample.serial", serial)
        } catch (_: IOException) {
            throw IOException("Could not deliver relay settings to $packageName on peer $peer (${mapping.device.serial})")
        }
        if (activityManagerFailed(output)) {
            throw IOException("Android rejected relay settings for $packageName on peer $peer (${mapping.device.serial})")
        }
    }

    private fun stopTest(launch: Launch) {
        val device = launch.mapping.device
        if (!ownsTransport(launch.mapping)) {
            throw IOException("Could not stop the test endpoint on ${device.serial}: original ADB transport is unavailable")
        }
        val output = adb.forDevice(device, "shell", "am", "startservice", "-n", launch.component,
            "-a", AndroidTestConfig.STOP_ACTION, "--es", AndroidTestConfig.RUN_ID, launch.runId)
        if (activityManagerFailed(output)) throw IOException("Android rejected the test stop on ${device.serial}")
    }

    private fun activityManagerFailed(output: String): Boolean = output.lineSequence().any {
        val line = it.trimStart()
        line.startsWith("Error", ignoreCase = true) ||
            line.startsWith("Exception", ignoreCase = true) ||
            line.startsWith("Security exception", ignoreCase = true)
    }

    private fun ownsTransport(mapping: Mapping): Boolean =
        mapping.device in adb.devices() && adb.identity(mapping.device) == mapping.identity

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        var failure: Exception? = null
        fun release(action: () -> Unit) {
            try {
                action()
            } catch (error: Exception) {
                if (failure == null) failure = error else failure?.addSuppressed(error)
            }
        }
        launched.asReversed().forEach { release { stopTest(it) } }
        val server = relay
        if (server != null) {
            mappings.values.toList().asReversed().forEach { mapping ->
                release { mapping.lock.use { removeMapping(mapping, server.port) } }
            }
            release { server.close() }
        }
        relay = null
        failure?.let { throw it }
    }

    private fun removeMapping(mapping: Mapping, hostPort: Int) {
        val device = mapping.device
        try {
            if (!ownsTransport(mapping)) {
                throw IOException("The original ADB transport is unavailable")
            }
            if (hasReverseTunnel(mapping, hostPort)) {
                adb.forDevice(device, "reverse", "--remove", "tcp:${mapping.port}")
            }
        } catch (error: Exception) {
            throw IOException("Could not clean up tcp:${mapping.port} on ${device.serial}", error)
        }
    }

    private fun verifyReverseTunnel(mapping: Mapping, hostPort: Int) {
        val serial = mapping.device.serial
        val command = reverseListCommand(serial)
        val advice = "After checking the device, rerun the test to recreate its tunnel."
        val present = try {
            ownsTransport(mapping) && hasReverseTunnel(mapping, hostPort)
        } catch (failure: IOException) {
            throw AdbReverseException("Could not verify the ADB reverse tunnel on $serial. $advice Inspect the current mappings with:\n$command", failure)
        }
        if (!present) {
            throw AdbReverseException(
                "Expected ADB reverse tunnel tcp:${mapping.port} -> tcp:$hostPort on $serial. " +
                    "$advice Inspect the current mappings with:\n$command",
            )
        }
    }

    private fun hasReverseTunnel(mapping: Mapping, hostPort: Int): Boolean =
        adb.forDevice(mapping.device, "reverse", "--list").lineSequence().any { line ->
            line.trim().split(Regex("\\s+")).takeLast(2) == listOf("tcp:${mapping.port}", "tcp:$hostPort")
        }

    private fun lockDevice(identity: String, device: AdbDevice): FileChannel {
        val directory = Paths.get(System.getProperty("java.io.tmpdir"), "adbpeerlink-locks")
        Files.createDirectories(directory)
        val key = UUID.nameUUIDFromBytes(identity.toByteArray(Charsets.UTF_8))
        val channel = FileChannel.open(directory.resolve("$key.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
        try {
            val lock = try {
                channel.tryLock()
            } catch (_: OverlappingFileLockException) {
                null
            }
            if (lock == null) throw IOException("An AdbPeerLink run already owns ${device.serial}")
            return channel
        } catch (failure: Exception) {
            channel.close()
            throw failure
        }
    }

    private fun attach(peer: String, device: AdbDevice, identity: String, hostPort: Int) {
        val lock = lockDevice(identity, device)
        try {
            detachedPorts[identity]?.let { ports ->
                // A reverse listener can survive a wireless ADB transport reconnect.
                ports.forEach { port -> removeMapping(Mapping(device, identity, port, lock), hostPort) }
                detachedPorts.remove(identity)
            }
            val output = try {
                adb.forDevice(device, "reverse", "--no-rebind", "tcp:0", "tcp:$hostPort")
            } catch (failure: IOException) {
                throw AdbReverseException(
                    "Could not open an ADB tunnel on ${device.serial}. Inspect the current mappings with:\n${reverseListCommand(device.serial)}",
                    failure,
                )
            }
            val port = output.trim().lineSequence().lastOrNull()?.toIntOrNull()
            if (port == null || port !in 1..65535) {
                throw AdbReverseException("ADB did not report the allocated port on ${device.serial}. Inspect the current mappings with:\n${reverseListCommand(device.serial)}")
            }
            mappings[peer] = Mapping(device, identity, port, lock)
        } catch (failure: Exception) {
            lock.close()
            throw failure
        }
    }

    internal fun attachAndroidApp(device: AdbDevice, identity: String, activity: String): String {
        val server = checkNotNull(relay)
        val peer = UUID.randomUUID().toString()
        val packageName = activity.substringBefore('/')
        val user = installedUser(null, device, packageName, "Install the app in that profile. The watcher will retry.")
        attach(peer, device, identity, server.port)
        try {
            val mapping = mappings.getValue(peer)
            verifyReverseTunnel(mapping, server.port)
            deliverAndroidSettings(peer, mapping, packageName, activity, user, server)
            return peer
        } catch (failure: Exception) {
            try {
                detachAndroidApp(peer, transportAvailable = true)
            } catch (cleanup: Exception) {
                failure.addSuppressed(cleanup)
            }
            throw failure
        }
    }

    internal fun isAndroidAppRegistered(peer: String): Boolean =
        checkNotNull(relay).isPeerRegistered(peer)

    internal fun redeliverAndroidApp(peer: String, packageName: String) {
        val mapping = mappings.getValue(peer)
        val user = installedUser(peer, mapping.device, packageName, "Install the app in that profile. The watcher will retry.")
        deliverAndroidSettings(peer, mapping, packageName, null, user, checkNotNull(relay))
    }

    internal fun hasAndroidAppTunnel(peer: String): Boolean =
        hasReverseTunnel(mappings.getValue(peer), checkNotNull(relay).port)

    internal fun detachAndroidApp(peer: String, transportAvailable: Boolean) {
        val mapping = mappings.remove(peer) ?: return
        val server = checkNotNull(relay)
        mapping.lock.use {
            try {
                server.disconnectPeer(peer)
            } finally {
                if (transportAvailable) {
                    try {
                        removeMapping(mapping, server.port)
                    } catch (failure: IOException) {
                        detachedPorts.getOrPut(mapping.identity, ::mutableSetOf).add(mapping.port)
                        throw failure
                    }
                } else {
                    detachedPorts.getOrPut(mapping.identity, ::mutableSetOf).add(mapping.port)
                }
            }
        }
    }

    private data class Launch(val mapping: Mapping, val component: String, val runId: String)

    private data class Mapping(val device: AdbDevice, val identity: String, val port: Int, val lock: FileChannel)

    companion object {
        private fun reverseListCommand(serial: String) = "adb -s \"$serial\" reverse --list"

        internal fun open(adb: AdbClient, devices: List<AdbDevice>, identities: List<String>): AdbRun {
            val run = AdbRun(adb)
            try {
                val relay = RelayServer()
                run.relay = relay
                devices.zip(identities).forEachIndexed { index, (device, identity) ->
                    run.attach(('A' + index).toString(), device, identity, relay.port)
                }
                return run
            } catch (failure: Exception) {
                try {
                    run.close()
                } catch (cleanup: Exception) {
                    failure.addSuppressed(cleanup)
                }
                throw failure
            }
        }
    }
}
