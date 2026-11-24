# AdbPeerLink

AdbPeerLink is a temporary name for a Kotlin byte relay prototype. A host process pairs a directory of connected clients with addressed binary messages. Phones, emulators, and JVM programs can use the same client API.

## Run it

Use JDK 17 or newer to run Gradle. In PowerShell:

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

## Peer streams

`PeerLink.connectToRelay(RelayEndpoint(devicePort, token), Peer("A", "Emulator A"))` joins the relay. For an in-process relay, `RelayServer()` generates a token and exposes the host, port, and token together as `relay.endpoint`. Collect `link.peers` for the live peer list. If you already know a peer's ID and it has connected to the relay, you can call `connect(peerId)` immediately. Each endpoint uses the same relay token and its own peer ID. Both endpoints of a stream use `PeerLink`.

```kotlin
// Run accept on the receiving endpoint while the initiator connects.
val session = if (initiator) link.connect("emulator-b") else link.accept()
session.use {
    println("Connected to ${it.remotePeer.name}")
    if (initiator) it.write(byteArrayOf(0, 1, -1))
    else println(it.readExactly(3).contentToString())
}
```

Each session uses its own TCP byte stream. Reads can split or combine writes, and TCP flow control slows a writer when its peer stops reading. A connection offer expires after about five seconds. Closing a session lets the peer read queued bytes and reach end of stream. Close `PeerLink` to end discovery and release all its sessions. Addressed `PeerConnection` clients can coexist on the same relay and exchange messages with each other.

`read(buffer)` returns the number of bytes read or `-1` at EOF. Use `readExactly(size)` when the protocol expects a fixed size. The suspend functions run socket I/O internally, support a reader and writer at the same time, and close the session if an in-flight operation is cancelled.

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