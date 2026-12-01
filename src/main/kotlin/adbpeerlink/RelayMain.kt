package adbpeerlink

import adbpeerlink.transport.RelayServer

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    when (args.firstOrNull()) {
        "--devices" -> {
            require(args.size == 1) { "Usage: adbpeerlink --devices" }
            val devices = AdbClient().devices()
            if (devices.isEmpty()) println("No ADB devices found")
            devices.forEach { println("${it.serial}\t${it.state}") }
        }
        "--test-service", "--sample", "--watch" -> {
            try {
                when (args[0]) {
                    "--watch" -> watchAndroidDevices(args)
                    "--sample" -> runSample(args)
                    else -> runAndroidTest(args)
                }
            } catch (failure: Exception) {
                System.err.println(failure.message ?: "ADB run interrupted")
                failure.suppressed.forEach { System.err.println("Cleanup failure: ${it.message}") }
                if (failure is AdbReverseException || failure.cause is AdbReverseException) {
                    System.getProperty("adbpeerlink.gradleRetryCommand")?.let { retryCommand ->
                        System.err.println("Reconnect or authorize the device if needed, then retry from the project directory:")
                        System.err.println(retryCommand)
                    }
                }
                exitProcess(1)
            }
        }
        else -> {
            require(args.size <= 1) { "Usage: adbpeerlink [port] or adbpeerlink --devices" }
            val port = args.firstOrNull()?.toInt() ?: 48720
            val token = requireNotNull(System.getenv("ADB_PEER_LINK_TOKEN")) { "Set ADB_PEER_LINK_TOKEN first" }
            RelayServer(token, port).use { relay ->
                println("AdbPeerLink relay listening on 127.0.0.1:${relay.port}")
                relay.awaitClosed()
            }
        }
    }
}

private fun runAndroidTest(args: Array<String>) {
    require(args.size % 2 == 0) { "Pass a value for each Android test option" }
    val options = args.toList().chunked(2).associate { (option, value) -> option to value }
    val allowed = setOf("--test-service", "--serial-a", "--serial-b", "--adb", "--timeout-ms", "--ready-timeout-ms")
    require(options.size * 2 == args.size && options.keys.all { it in allowed }) {
        "Unsupported or repeated Android test option"
    }
    val component = options.getValue("--test-service")
    val serialA = options["--serial-a"]
    val serialB = options["--serial-b"]
    require((serialA == null) == (serialB == null)) { "Specify both --serial-a and --serial-b" }
    val timeout = options["--timeout-ms"]?.toLong() ?: 60_000L
    val readyTimeout = options["--ready-timeout-ms"]?.toLong() ?: 15_000L
    require(timeout > 0 && readyTimeout > 0) { "Android test timeouts must be positive" }
    require(component.matches(Regex("[A-Za-z0-9_.]+/[A-Za-z0-9_.]+"))) { "Invalid Android service component" }
    val adb = options["--adb"]?.let { AdbClient(it) } ?: AdbClient()
    withAndroidRun(adb, serialA, serialB) { run ->
        run.launchAndroidTests(component, readyTimeout)
        println("Both Android test peers are ready")
        run.awaitAndroidTestResult(timeout)
    }
    println("Android test passed on A and B")
}

private fun runSample(args: Array<String>) {
    require(args.size % 2 == 1) { "Pass a value for each sample option" }
    val options = args.drop(1).chunked(2).associate { (option, value) -> option to value }
    val allowed = setOf("--serial-a", "--serial-b", "--serial-c", "--adb")
    require(options.size * 2 == args.size - 1 && options.keys.all { it in allowed }) { "Unsupported or repeated sample option" }
    val serialA = options["--serial-a"]
    val serialB = options["--serial-b"]
    require((serialA == null) == (serialB == null)) { "Specify both --serial-a and --serial-b" }
    val adb = options["--adb"]?.let { AdbClient(it) } ?: AdbClient()

    val serialC = options["--serial-c"]
    require(serialC == null || serialA != null) { "Specify --serial-a and --serial-b when using --serial-c" }
    withAndroidRun(adb, serialA, serialB, serialC) { run ->
        run.launchSample()
        println("The sample is ready on ${run.endpoints.keys.joinToString(", ")}. Press Enter or Ctrl+C to stop the relay.")
        val stop = CountDownLatch(1)
        Thread({
            if (readlnOrNull() != null) stop.countDown()
        }, "adbpeerlink-sample-input").apply {
            isDaemon = true
            start()
        }
        stop.await()
    }
}

private fun watchAndroidDevices(args: Array<String>) {
    require(args.size % 2 == 1) { "Pass a value for each watcher option" }
    val options = args.drop(1).chunked(2).associate { (option, value) -> option to value }
    require(options.size * 2 == args.size - 1 && options.keys.all { it in setOf("--activity", "--adb") }) {
        "Unsupported or repeated watcher option"
    }
    val activity = options["--activity"] ?: "adbpeerlink.sample/.MainActivity"
    require(activity.matches(Regex("[A-Za-z0-9_.]+/[A-Za-z0-9_.]+"))) { "Invalid Android activity component" }
    val adb = options["--adb"]?.let(::AdbClient) ?: AdbClient()
    withAndroidRun(open = { AdbRun.open(adb, emptyList(), emptyList()) }) { run ->
        val watcher = AdbDeviceWatcher(adb, run, activity, report = ::println)
        println("Watching authorized ADB devices. Press Enter to stop and release the tunnels.")
        val stop = CountDownLatch(1)
        Thread({
            if (readlnOrNull() != null) stop.countDown()
        }, "adbpeerlink-watch-input").apply {
            isDaemon = true
            start()
        }
        var lastFailure: String? = null
        while (!Thread.currentThread().isInterrupted) {
            try {
                watcher.refresh()
                lastFailure = null
            } catch (failure: IOException) {
                val message = failure.message ?: "Could not list ADB devices"
                if (lastFailure != message) System.err.println(message)
                lastFailure = message
            }
            if (stop.await(2, TimeUnit.SECONDS)) break
        }
    }
}

private fun withAndroidRun(
    adb: AdbClient,
    serialA: String?,
    serialB: String?,
    serialC: String? = null,
    action: (AdbRun) -> Unit,
) {
    withAndroidRun(open = {
            when {
                serialC != null -> adb.startSampleRun(requireNotNull(serialA), requireNotNull(serialB), serialC)
                serialA != null -> adb.startRun(serialA, requireNotNull(serialB))
                else -> adb.startRun()
            }
    }, action = action)
}

private fun withAndroidRun(open: () -> AdbRun, action: (AdbRun) -> Unit) {
    val runner = Thread.currentThread()
    val finished = CountDownLatch(1)
    val shutdown = Thread({
        runner.interrupt()
        finished.await(30, TimeUnit.SECONDS)
    }, "adbpeerlink-test-shutdown")
    val runtime = Runtime.getRuntime()
    runtime.addShutdownHook(shutdown)
    try {
        val run = try {
            open()
        } catch (failure: IOException) {
            throw IOException("ADB setup failed: ${failure.message}", failure).apply {
                failure.suppressed.forEach(::addSuppressed)
            }
        }

        var resultFailure: Exception? = null
        try {
            action(run)
        } catch (failure: Exception) {
            resultFailure = failure
            throw failure
        } finally {
            // Allow ADB teardown after an interrupt during execution or the readiness wait.
            Thread.interrupted()
            try {
                run.close()
            } catch (failure: Exception) {
                val primary = resultFailure
                if (primary == null) throw IOException("Cleanup failure: ${failure.message}", failure)
                primary.addSuppressed(failure)
            }
        }
    } finally {
        finished.countDown()
        try {
            runtime.removeShutdownHook(shutdown)
        } catch (_: IllegalStateException) {
            // The hook is already running during JVM shutdown.
        }
    }
}
