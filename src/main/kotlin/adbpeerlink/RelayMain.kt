package adbpeerlink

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
        "--test-service" -> {
            try {
                runAndroidTest(args)
            } catch (failure: Exception) {
                System.err.println(failure.message ?: "Android test run interrupted")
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
            if (serialA == null) adb.startRun() else adb.startRun(serialA, requireNotNull(serialB))
        } catch (failure: IOException) {
            throw IOException("ADB setup failed: ${failure.message}", failure).apply {
                failure.suppressed.forEach(::addSuppressed)
            }
        }

        var resultFailure: Exception? = null
        try {
            run.launchAndroidTests(component, readyTimeout)
            println("Both Android test peers are ready")
            run.awaitAndroidTestResult(timeout)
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
        println("Android test passed on A and B")
    } finally {
        finished.countDown()
        try {
            runtime.removeShutdownHook(shutdown)
        } catch (_: IllegalStateException) {
            // The hook is already running during JVM shutdown.
        }
    }
}
