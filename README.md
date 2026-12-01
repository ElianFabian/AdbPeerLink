# AdbPeerLink

AdbPeerLink is a Kotlin library for discovering peers and exchanging bytes through a relay. The `:adbpeerlink` module provides the Android client for phones and emulators. The root JVM project runs the host tooling. Both use the wire protocol and socket implementation in `:transport`. Start with the [interactive Android sample](#interactive-android-sample) to try it on devices, or run the [peer streams example](#peer-streams) in one JVM.

## Quick start on Android

Install the sample APK once on two authorized ADB devices in the Android profile you want to use. From the project directory run:

```text
./gradlew adbSample
```

On Windows use `.\gradlew.bat adbSample`. Tap **Listen** on one device, then **Scan** and **Connect** on the other. You can now send messages both ways. The runner starts the relay, chooses ports, sets up the tunnels, and delivers the credentials to each sample app. See the [interactive sample](#interactive-android-sample) to select devices explicitly or use three at once.

## Watch connected devices

Open one terminal and leave the watcher running:

| Host | Command |
| --- | --- |
| Linux or macOS | `./gradlew adbWatch` |
| Windows | `.\gradlew.bat adbWatch` |

Install Android SDK platform-tools, authorize the devices for ADB, and install the sample APK in the active Android profile on each device. The watcher can start with no devices connected. It checks the ADB device list about every two seconds, then creates a device-side reverse tunnel, opens the installed app, and broadcasts its settings for each newly authorized device. One relay stays open while devices come and go, so other peers keep their sessions. The relay accepts up to 16 peers.

You can use the same command with your own app by passing `-PadbAppActivity=com.example.app/.MainActivity`. The app must include the AdbPeerLink Android dependency. Pass `-PadbExecutable=<path>` to select a particular ADB executable. Press Enter to stop the relay and release its tunnels on reachable devices.

## Use the launcher from your Android app

Add the `:adbpeerlink` module to the Android variant you use with ADB. Use `debugImplementation` if you only use the launcher in debug builds. Gradle merges the library's `INTERNET` permission and its ADB receiver into that variant's manifest. Sending a broadcast to the receiver requires `android.permission.DUMP`.

Use a coroutine owned by your ViewModel or service to observe the settings and hold the link:

```kotlin
AdbPeerLink.withLinks { link ->
    // Use this link to discover peers and open sessions.
    link.awaitDisconnected()
}
```

The Android manufacturer and model form the default display name, such as Google Pixel 8 Pro. To show the serial reported by `adb devices`, pass a `localPeerName` function that receives the device name and serial. Supply `onConnectionError` to display connection failures. The library keeps the most recent host configuration in the process and closes the link when the block ends or the host sends new settings. The watcher can resend settings over an existing tunnel without opening the Activity again.

With your app installed on the selected devices, launch it from the host and keep the run open while you use the link:

```kotlin
AdbClient().startRun().use { run ->
    run.launchAndroidApp("com.example.app/.MainActivity")
    readln()
}
```

Use `run.configureAndroidApp("com.example.app")` when a running app or service can join without opening an Activity. Both methods send the settings by broadcast and wait for the selected devices to join. Closing the run releases its tunnels.

## Peer streams

Use `PeerLink` when two peers need a bidirectional byte stream. A link joins the relay and keeps track of other peers. Android apps use the `:adbpeerlink` module. Its `Peer()` uses the manufacturer and model as the default name. Each connection between two peers has its own `PeerSession`. You can keep several sessions open on the same link.

### Join and discover peers

```kotlin
val link = PeerLink.connectToRelay(endpoint)
println(link.localPeer.id)
```

- `endpoint` contains the address, port, and token for the current relay. On Android with ADB reverse, use the port mapped on that device. The sample and Android test launcher supply these settings automatically.
- `localPeer` is optional. `Peer()` generates a UUID. The Android client uses the manufacturer and model when available and a short label such as `Peer 7f3a2c` otherwise.
- Pass `Peer(name = "Pixel")` to choose a display name. Names can repeat.
- Pass `Peer(id = savedId)` to reuse an identity when reconnecting. Only one active link can use a given ID on the same relay.
- Pass `Peer(metadata = "…")` to advertise a short app-defined value (1–256 characters) alongside the name. `AdbPeerLink.withLinks` offers the same option through `localPeerMetadata`. Metadata-aware links need an updated relay and exchange metadata only with other metadata-aware links.
- `link.localPeer` is the identity assigned to this link. `link.peers` is a `StateFlow<List<Peer>>` of the other registered peers. Collect it to update a peer list. Use a selected peer's ID to connect.

Joining makes the device visible to the other peers. It can start listening with `accept()` or initiate a session with `connect(peerId)`. The receiving app should be accepting by the time the sender connects. Offers expire after about five seconds.

### Exchange bytes on one session

This example runs both endpoints in one JVM using `:transport`. On separate Android devices, each app creates its own link with the endpoint supplied for that device and runs its side of the exchange.

```kotlin
import adbpeerlink.transport.Peer
import adbpeerlink.transport.PeerLink
import adbpeerlink.transport.RelayServer
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking

fun main() = runBlocking {
    RelayServer().use { relay ->
        PeerLink.connectToRelay(relay.endpoint, Peer(name = "Phone A")).use { phoneA ->
            PeerLink.connectToRelay(relay.endpoint, Peer(name = "Phone B")).use { phoneB ->
                val inbound = async { phoneB.accept() }
                phoneA.connect(phoneB.localPeer.id).use { sessionA ->
                    inbound.await().use { sessionB ->
                        sessionA.write("Hello".encodeToByteArray())
                        check(sessionB.readExactly(5).decodeToString() == "Hello")
                        sessionB.write("Hi".encodeToByteArray())
                        check(sessionA.readExactly(2).decodeToString() == "Hi")
                    }
                }
            }
        }
    }
}
```

In separate processes, choose the remote ID from `link.peers` or use a preconfigured ID. The ID selects the peer and the relay token authorizes joining.

- `read(buffer)` returns the number of bytes read, or `-1` at EOF. `readExactly(size)` throws if the stream ends before the expected bytes arrive.
- Reads can split or combine writes. The example knows each message's size in advance. For variable-length messages, define framing in your app, such as the four-byte length prefix used by the sample.
- A session supports a reader and a writer at the same time. Cancelling an in-flight socket read or write closes that session.
- Closing a session leaves its peer link and other sessions active. Closing the link releases its sessions and removes its registration. Use `awaitDisconnected()` to observe the end of the link.

## Manual setup and addressed messages

Use JDK 17 or newer to run Gradle. Use the following commands to start a relay manually in PowerShell.

```powershell
$env:ADB_PEER_LINK_TOKEN = [guid]::NewGuid().ToString('N')
.\gradlew.bat run --args=48720
```

On the same host, list devices and map a free device-side port for each selected Android endpoint. Record each port printed by `adb reverse`.

```text
adb devices -l
adb -s <serial> reverse --no-rebind tcp:0 tcp:48720
adb -s <serial> reverse --list
adb -s <serial> reverse --remove tcp:<device-port>
```

On a background thread in the test app, connect to the mapped port using the same token. An Android app needs the `INTERNET` manifest permission. Assign a separate ID to each endpoint and reuse it across reconnects.

```kotlin
PeerConnection.connect(devicePort, token, Peer("phone-a", "Phone A")).use { link ->
    when (val event = link.receive()) {
        is PeerEvent.PeersChanged -> println(event.peers)
        is PeerEvent.Data -> println("Received ${event.bytes.size} bytes from ${event.from}")
        is PeerEvent.DeliveryFailed -> println(event.message)
    }
    link.send("phone-b", byteArrayOf(0, 1, -1))
}
```

Keep reading events while connected. Discovery represents live relay clients, and `adb devices -l` shows the devices available for setup. A successful `send` writes a frame to the relay connection. Add an application acknowledgement when delivery confirmation matters. The relay binds to host loopback and limits each message to 256 KiB.

## Verification

Run `./gradlew test` for discovery, peer selection, addressed messages, concurrent streams, bidirectional byte transfer, cancellation, EOF, reconnect, and registration checks. An ADB smoke test between two emulators also verified a 1 MiB stream, a reply in the opposite direction, and EOF after the sender closed. The LapisBt test adapter and direct Wi-Fi discovery are follow-up work.

### ADB relay feasibility

An on-device TCP probe transferred an exact 2 MiB in each direction and timed 40 small request/reply exchanges. The Android endpoints timed the exchanges over the relay. These are short test runs on one host.

| Endpoints | Throughput in the two directions | p95 round trip |
| --- | --- | --- |
| Two emulators | 3.75 / 68.51 MiB/s | 2.94 ms |
| Emulator and USB phone | 3.62 / 26.49 MiB/s | 9.49 ms |
| USB phone and wireless-ADB phone | 1.75 / 4.05 MiB/s | 19.67 ms |

The Kotlin relay and client also ran with two emulators and a physical phone. One emulator discovered both peers, sent a different payload to each, and verified the responses. The Android smoke test used temporary shell clients. The JVM suite exercises disconnect and re-registration with the same peer ID.

ADB reverse mappings belong to the current ADB connection. If the ADB server restarts, recreate the mappings and reconnect the clients. [ADB reverse commands](https://android.googlesource.com/platform/packages/modules/adb/+/refs/heads/main/docs/user/adb.1.md)

## Host-side ADB setup

Run `./gradlew run --args=--devices` to list ADB devices and their authorization state. Host JVM code can own the relay and reverse tunnels with `AdbClient().startRun().use { run -> … }`. It selects two authorized devices when there are exactly two distinct devices. Use `startRun(serialA, serialB)` to choose devices explicitly.

`run.endpoints` contains the device-side relay endpoints for roles A and B. Closing the run releases the relay, its device locks and its reverse mappings. The [automation plan](ADB-AUTOMATION-PLAN.md) tracks the remaining work.

## Launch an installed Android test service

```kotlin
AdbClient().startRun().use { run ->
    run.launchAndroidTests("com.example.test/.PeerTestService")
    run.awaitAndroidTestResult()
}
```

Declare the service in a test-only manifest, set `android:exported="true"`, and protect it with `android:permission="android.permission.DUMP"` for ADB shell entry. The host uses `am start-foreground-service` on Android 8 and later. The service must promptly enter the foreground with a silent, low-importance notification. Declare `INTERNET`, foreground-service permissions and a foreground-service type appropriate to the test and Android version.

Keep one `AndroidTestEndpoint` in the service process. In `onStartCommand`, dispatch based on the intent action:

- For `AndroidTestConfig.START_ACTION`, read the string extras `RUN_ID`, `PEER_ID` and `TOKEN`, and the integer extra `PORT`, using the constants on `AndroidTestConfig`. Construct `AndroidTestConfig` from them and call `endpoint.run(config, prepare = { /* set up the test */ }) { link -> /* exercise the test */ }` in a service-owned coroutine. The helper reports readiness after preparation and holds the link until stopped, the relay disconnects, or the configured lifetime expires. A competing start returns false.
- For `AndroidTestConfig.STOP_ACTION`, pass the `RUN_ID` extra to `endpoint.stop(runId)`. A stale stop leaves a newer run active. Stop the service when the endpoint is idle. Cancel its coroutine scope in `onDestroy`, and return `START_NOT_STICKY` from `onStartCommand`.

The readiness timeout measures the wait after Android receives both launch requests. Readiness indicates that test preparation completed. The result deadline begins after both endpoints are ready. The ADB shell is trusted and can observe the launch arguments, including the per-run token.

## Run the Android test from Gradle

With the test APK installed on two authorized devices:

```powershell
.\gradlew.bat adbTest "-PadbTestComponent=com.example.test/.PeerTestService"
```

For more than two eligible devices, or to assign roles explicitly, pass both `-PadbSerialA` and `-PadbSerialB`. Use `-PadbTestTimeoutMs` to change the result deadline (60 seconds by default) and `-PadbReadyTimeoutMs` to change the readiness deadline (15 seconds by default). Use `-PadbExecutable` to override the SDK platform-tools path. Ordinary builds and JVM tests do not invoke ADB.

The task passes when both test callbacks return normally. A failed check or assertion fails the task and identifies the peer. Use the endpoint's `onFailure` callback for device-side diagnostics. An endpoint that disconnects or misses a deadline also fails the task. The runner attempts to stop both services and release its tunnels on every outcome. If cleanup also fails, the runner preserves the original test error. Shutdown cleanup is best effort if the Gradle worker or ADB server is forcibly terminated.
## Interactive Android sample

Build the APK with `./gradlew :sample:assembleDebug` and install it on the two or three devices in your chosen Android profile. Use the profile that is active when you start the sample. Connect and authorize the devices, then run the launcher from the project directory.

```powershell
.\gradlew.bat adbSample
```

The task checks for the existing installation, opens the app on the selected devices, and keeps the host relay running. Supply `-PadbSerialA` and `-PadbSerialB` to select a pair explicitly. Add `-PadbSerialC` to include a third device.

1. On the receiving device, tap **Listen** to accept an incoming session.
2. On the sending device, tap **Scan**, then **Connect** beside the receiving device.
3. To add the third device, tap **Listen** there, then connect to it from the sending device. That device can keep both connections open. In the bottom panel, select a device or **All connected devices**, type a message, and tap **Send**. Tap a received message to select its connected sender. If the selected device disconnects, choose another recipient to send your draft. Incoming messages identify their sender.
4. Tap **Disconnect** to close the session and try the opposite direction. Press Enter in the Gradle terminal to stop the relay and release the tunnels. The installed sample can be opened again, and a new host run supplies fresh relay settings.

The sample frames UTF‑8 messages with a four-byte length so separate messages remain readable over the byte stream. The **Scan** button starts updating the discovered peers from the relay. **Stop scan** keeps the last results visible, and **Scan** refreshes them. Each peer is shown by Android manufacturer, model, and ADB serial.

The host opens the Compose Activity and separately sends the serial and relay settings to the protected library receiver. The ViewModel observes those settings and joins the relay. If a new run sends different settings while the app is open, the ViewModel closes the old link before joining the new relay.
