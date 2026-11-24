package adbpeerlink

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AdbRunTest {
    @Test
    fun `A and B are selected when they are the only eligible devices`() {
        val adb = FakeAdb()
        adb.devices += listOf("C offline transport_id:3", "D unauthorized transport_id:4")

        adb.client.startRun().use { run ->
            assertEquals(listOf("A", "B"), run.endpoints.keys.toList())
            assertEquals(41001, run.endpoints.getValue("A").port)
            assertEquals(41002, run.endpoints.getValue("B").port)
            assertEquals(run.endpoints.getValue("A").token, run.endpoints.getValue("B").token)
        }
        assertTrue(adb.mappings.isEmpty())
    }

    @Test
    fun `automatic selection needs exactly two devices`() {
        for (devices in listOf(emptyList(), listOf("A device transport_id:1"),
            listOf("A device transport_id:1", "B device transport_id:2", "C device transport_id:3"))) {
            val adb = FakeAdb()
            adb.devices.clear()
            adb.devices.addAll(devices)

            assertThrows(IOException::class.java) { adb.client.startRun() }
            assertTrue(adb.mappings.isEmpty())
        }
    }

    @Test
    fun `two serials for the same local emulator cannot fill A and B`() {
        val adb = FakeAdb()
        adb.devices.clear()
        adb.devices += listOf("emulator-5554 device transport_id:1", "127.0.0.1:5555 device transport_id:2")

        assertThrows(IOException::class.java) { adb.client.startRun() }
        assertThrows(IOException::class.java) {
            adb.client.startRun("emulator-5554", "127.0.0.1:5555")
        }
        assertTrue(adb.mappings.isEmpty())
    }

    @Test
    fun `explicit selection assigns A and B when C is also connected`() {
        val adb = FakeAdb()
        adb.devices += "C device transport_id:3"

        adb.client.startRun("C", "B").use { run ->
            assertEquals(setOf("3" to run.endpoints.getValue("A").port, "2" to run.endpoints.getValue("B").port),
                adb.mappings.keys)
        }
    }

    @Test
    fun `an unauthorized device cannot be selected explicitly`() {
        val adb = FakeAdb()
        adb.devices[1] = "B unauthorized transport_id:2"

        val failure = assertThrows(IOException::class.java) { adb.client.startRun("A", "B") }
        assertTrue(failure.message.orEmpty().contains("unauthorized"))
        assertTrue(adb.mappings.isEmpty())
    }

    @Test
    fun `when B fails to open its tunnel A is released and can run again`() {
        val adb = FakeAdb()
        adb.mappings["1" to 9090] = 9000
        adb.failSecondTunnel = true

        assertThrows(IOException::class.java) { adb.client.startRun() }
        assertEquals(mapOf(("1" to 9090) to 9000), adb.mappings)

        adb.failSecondTunnel = false
        adb.client.startRun().close()
        assertEquals(mapOf(("1" to 9090) to 9000), adb.mappings)
    }

    @Test
    fun `another run cannot take A and closing twice leaves a replaced mapping alone`() {
        val adb = FakeAdb()
        val run = adb.client.startRun()
        try {
            assertThrows(IOException::class.java) { adb.client.startRun() }
            adb.mappings["1" to 41001] = 9999

            run.close()
            run.close()
            assertEquals(mapOf(("1" to 41001) to 9999), adb.mappings)
        } finally {
            run.close()
        }
    }

    @Test
    fun `a replaced transport is reported and its mapping is left alone`() {
        val adb = FakeAdb()
        val run = adb.client.startRun()
        adb.devices[0] = "A device transport_id:3"

        val failure = assertThrows(IOException::class.java) { run.close() }

        assertTrue(failure.message.orEmpty().contains("41001"))
        assertEquals(setOf("1" to 41001), adb.mappings.keys)
    }

    @Test
    fun `older emulators with the same hardware serial are distinct on different ports`() {
        val adb = FakeAdb()
        adb.devices.clear()
        adb.devices += listOf("127.0.0.1:5555 device transport_id:1", "127.0.0.1:5557 device transport_id:2")
        adb.olderEmulators = true

        adb.client.startRun().use { run ->
            assertEquals(setOf("A", "B"), run.endpoints.keys)
        }
    }

    private class FakeAdb {
        val devices = mutableListOf("A device transport_id:1", "B device transport_id:2")
        val mappings = mutableMapOf<Pair<String, Int>, Int>()
        var failSecondTunnel = false
        var olderEmulators = false
        private var nextPort = 41001
        val client = AdbClient { args ->
            if (args == listOf("devices", "-l")) {
                "List of devices attached\n" + devices.joinToString("\n")
            } else {
                val transport = args[1]
                when (args.drop(2).take(2)) {
                    listOf("shell", "getprop") ->
                        when (args.last()) {
                            "ro.boot.qemu" -> if (olderEmulators) "" else "1"
                            "ro.kernel.qemu" -> if (olderEmulators) "1" else ""
                            else -> if (olderEmulators) "shared-emulator-serial" else "hardware-$transport"
                        }
                    listOf("reverse", "--no-rebind") -> {
                        if (transport == "2" && failSecondTunnel) throw IOException("B disconnected")
                        val port = nextPort++
                        mappings[transport to port] = args.last().substringAfter(":").toInt()
                        port.toString()
                    }
                    listOf("reverse", "--list") -> mappings.entries
                        .filter { it.key.first == transport }
                        .joinToString("\n") { "UsbFfs tcp:${it.key.second} tcp:${it.value}" }
                    listOf("reverse", "--remove") -> {
                        mappings.remove(transport to args.last().substringAfter(":").toInt())
                        ""
                    }
                    else -> error("Unexpected ADB arguments: $args")
                }
            }
        }
    }
}
