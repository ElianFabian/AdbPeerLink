package adbpeerlink

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Paths
import java.util.concurrent.TimeUnit

class AdbClient internal constructor(internal val command: (List<String>) -> String) {
    constructor(adbExecutable: String = findAdb()) : this({ arguments ->
        runAdb(adbExecutable, arguments)
    })

    fun devices(): List<AdbDevice> = command(listOf("devices", "-l")).lineSequence()
        .map(String::trim)
        .dropWhile { it != "List of devices attached" }
        .drop(1)
        .filter(String::isNotEmpty)
        .map { line ->
            val fields = line.split(Regex("\\s+"))
            AdbDevice(
                fields[0],
                fields.getOrElse(1) { "unknown" },
                fields.firstOrNull { it.startsWith("transport_id:") }
                    ?.substringAfter(':')?.toLongOrNull(),
            )
        }
        .toList()

    fun startRun(): AdbRun {
        val eligible = devices().filter { it.state == "device" }
            .map { it to identity(it) }
            .distinctBy { (_, identity) -> identity }
        if (eligible.size != 2) {
            throw IOException("Expected two authorized ADB devices, found ${eligible.size}. Select A and B explicitly.")
        }
        return AdbRun.open(this, eligible.map { it.first }, eligible.map { it.second })
    }

    fun startRun(serialA: String, serialB: String): AdbRun = startSelectedRun(listOf(serialA, serialB))

    internal fun startSampleRun(serialA: String, serialB: String, serialC: String): AdbRun =
        startSelectedRun(listOf(serialA, serialB, serialC))

    private fun startSelectedRun(serials: List<String>): AdbRun {
        val available = devices().groupBy(AdbDevice::serial)
        val selected = serials.map { serial ->
            val device = available[serial]?.singleOrNull()
                ?: throw IOException("ADB device $serial is missing or ambiguous")
            if (device.state != "device") throw IOException("ADB device $serial is ${device.state}")
            device
        }
        return startRun(selected)
    }

    private fun startRun(selected: List<AdbDevice>): AdbRun {
        val identities = selected.map(::identity)
        if (identities.distinct().size != identities.size) {
            throw IOException("Choose a different device for each peer")
        }
        return AdbRun.open(this, selected, identities)
    }

    internal fun forDevice(device: AdbDevice, vararg args: String): String {
        val id = device.transportId ?: throw IOException("ADB device ${device.serial} has no transport ID")
        return command(listOf("-t", id.toString()) + args)
    }

    internal fun identity(device: AdbDevice): String {
        val consolePort = EMULATOR_SERIAL.matchEntire(device.serial)?.groupValues?.get(1)?.toInt()
        val adbPort = LOCAL_TCP_SERIAL.matchEntire(device.serial)?.groupValues?.get(1)?.toIntOrNull()
        if (consolePort != null) return "emulator-$consolePort"
        val possibleConsolePort = adbPort?.minus(1)?.takeIf { it >= 5554 && it % 2 == 0 }
        if (possibleConsolePort != null) {
            val emulator = forDevice(device, "shell", "getprop", "ro.boot.qemu").trim() == "1" ||
                forDevice(device, "shell", "getprop", "ro.kernel.qemu").trim() == "1"
            if (emulator) return "emulator-$possibleConsolePort"
        }

        val hardwareSerial = forDevice(device, "shell", "getprop", "ro.serialno").trim()
        return hardwareSerial.takeIf { it.isNotEmpty() && it != "unknown" } ?: device.serial
    }

    private companion object {
        val EMULATOR_SERIAL = Regex("emulator-(\\d+)")
        val LOCAL_TCP_SERIAL = Regex("(?:127\\.0\\.0\\.1|localhost):(\\d+)")

        fun findAdb(): String {
            val executable = if (System.getProperty("os.name").startsWith("Windows")) "adb.exe" else "adb"
            return sequenceOf("ANDROID_HOME", "ANDROID_SDK_ROOT")
                .mapNotNull(System::getenv)
                .map { Paths.get(it, "platform-tools", executable) }
                .firstOrNull(Files::isRegularFile)?.toString() ?: executable
        }

        fun runAdb(executable: String, args: List<String>): String {
            val output = Files.createTempFile("adbpeerlink-", ".log")
            try {
                val process = try {
                    ProcessBuilder(listOf(executable) + args)
                        .redirectErrorStream(true)
                        .redirectOutput(output.toFile())
                        .start()
                } catch (failure: IOException) {
                    throw IOException("Could not start ADB at $executable. Check Android SDK platform-tools.", failure)
                }
                try {
                    if (!process.waitFor(15, TimeUnit.SECONDS)) {
                        throw IOException("ADB timed out running ${args.joinToString(" ")}")
                    }
                    val result = Files.readAllBytes(output).toString(Charsets.UTF_8)
                    if (process.exitValue() != 0) throw IOException("ADB failed: ${result.trim()}")
                    return result
                } finally {
                    if (process.isAlive) {
                        process.destroyForcibly()
                        if (!Thread.currentThread().isInterrupted) process.waitFor(2, TimeUnit.SECONDS)
                    }
                }
            } finally {
                output.toFile().delete()
            }
        }
    }
}

data class AdbDevice(val serial: String, val state: String, val transportId: Long?)
