# Automatic ADB setup for AdbPeerLink

## Outcome

A developer starts a two-device test from Gradle or an IDE. AdbPeerLink finds eligible devices, starts a private relay on the computer, launches the installed test endpoint on each selected device, waits for the peers, and reports the test result. The developer never has to copy a port or token or run an ADB command. The first time a physical phone connects, its owner still enables debugging and authorizes the computer. Wireless debugging may also require pairing.

AdbPeerLink already has a loopback relay, live peer discovery and bidirectional byte streams. Its current CLI starts the relay and its README describes manual tunnels. The steps below cover the host tooling and Android test integration needed to replace that workflow. Each numbered step can land independently on a short-lived branch targeting develop. Write its failing tests first.

## 1. Select the devices before changing anything

Build a small host-side ADB client. Resolve the SDK platform-tools executable from an explicit override or the configured SDK, with PATH as a fallback. Use the same ADB server for the entire run. Give every command a deadline and capture its exit status and diagnostic output.

For a two-peer test, automatically assign A and B when exactly two distinct, authorized devices are eligible and their roles are interchangeable. Allow an explicit serial for either role when hardware capabilities or direction matter. Show the available devices and request a selection when ambiguous. Keep host device discovery separate from the app's list of registered peers.

**Tests first.** Cover missing tools, zero or one eligible device, two devices, three devices, offline and unauthorized entries, duplicate peer IDs, and a single emulator visible under two serials. An ambiguous selection must finish before any tunnel or app launch. Provide a device-list command that works independently.

## 2. Own the relay and tunnels for one run

Introduce a closeable host run. Generate one token, bind the relay to a free loopback port and request a free port on each selected device with `reverse --no-rebind tcp:0 tcp:<host-port>`. Record the device, transport and actual returned port immediately after each success. Use a host lock across processes for each selected target. Detect known transport aliases during selection. Also have the Android test endpoint reject a competing run atomically so aliases or a second host cannot replace an active test.

Make cleanup idempotent. On startup failure, roll back earlier steps. On normal completion, cancellation or Ctrl+C, release owned resources. Check the current transport and mapping before removal. A hard kill or unplug can prevent cleanup. Report uncertain leftovers and never bulk-remove mappings or restart the shared ADB server. If the transport changes and ownership cannot be established, leave the mapping alone.

**Tests first.** Fail the second tunnel after the first succeeds, run two callers against overlapping targets, and close twice. Simulate a replaced mapping, unplug and ADB restart. Assert unrelated mappings survive. Exercise actual allocation and removal on an emulator before wiring up app launch.

## 3. Deliver the configuration and establish readiness

Define one Android test entry point with a run ID, peer ID, mapped port and generated token. Ship a small Android test helper for parsing and validating these values. The app supplies its test behavior. Keep the host tooling out of the Android runtime dependency graph. Restrict the entry point to a test build and protect external launch appropriately. Keep the token out of Gradle arguments, output, exceptions and reports. Document that the trusted host and its ADB shell can observe launch arguments.

For LapisBt, use the existing background test service pattern and a silent, low-importance progress notification. Validate service launch and foreground-service requirements on the supported Android versions. Default to an already installed test endpoint. Make installation an explicit option. Reject missing components, incompatible versions and duplicate launches with actionable errors.

Mark the run ready only when all expected peer identities are registered concurrently with this run's relay and their test endpoints report ready. Bound startup time and identify the missing peer and its last completed step. If one endpoint fails, ask only endpoints belonging to this run to stop, then close the tunnels and relay. Give the service its own exit path if the host disappears.

**Tests first.** Cover a launch that reports an error despite a zero exit code, a launch that succeeds without registration, rejection of an overlapping run, a peer that disconnects during startup, and cancellation after only A has started. Verify that a stale stop request cannot stop a newer run and the token never appears in captured diagnostics.

## 4. Put Gradle on top of a working host runner

Expose the same host runner through a JVM API and a CLI. First ship a Gradle verification task that invokes the CLI and owns the full test lifetime. Keep relay-only CLI usage compatible. Make device tests explicit and always execute them when requested. Ordinary builds and JVM tests should work without phones. Package a reusable Gradle plugin only if consumer projects would otherwise duplicate task wiring.

The normal task should finish on a test result, with a bounded execution timeout and a failure exit code if either endpoint fails or disappears. Report setup failure, assertion failure, timeout and cleanup failure distinctly. Preserve the original failure when cleanup also fails. Keep interactive runs as an explicit mode. In the first version, a device disconnect fails that run. A fresh invocation creates a new relay and configures the devices again.

**Tests first.** Run the task from a small consumer build using a fake ADB executable. Verify success and failure exit codes, cancellation cleanup, repeated execution and no device access during ordinary builds. Then run the same task against installed test endpoints without shell preparation.

## 5. Prove the user workflow on hardware

Run the same suite with two emulators, one emulator and one physical phone, then two physical phones. Include wireless ADB on one leg. Confirm the user can keep another app open on both phones and notifications stay quiet. Run twice consecutively and verify that each run cleans up the ports it created.

- A discovers B. With C present, A sends text to B and C receives nothing. B replies on the same session.
- Transfer a larger deterministic payload in each direction, verify byte counts and contents, then verify EOF. Exercise simultaneous reads and writes and a slow reader.
- Record sustained throughput in each direction and p95 request/reply latency, alongside device and transport details. Repeat measurements before setting a regression threshold. The README's short probe results are a starting point.
- Cancel during setup and during transfer, unplug a device, and run again after reconnection. Check host resources, test services, notifications and unrelated ADB mappings.

**Release gate.** From an authorized pair with the test APK installed, one Gradle invocation discovers the devices, runs the exchange, reports its result and cleans up. A competing run on either device fails without interrupting the first.

## 6. Integrate LapisBt, then evaluate direct Wi-Fi

Add a test-only LapisBt transport adapter once the hardware gate passes. Map a connected PeerSession to LapisBt's session abstraction. Cover ordinary byte sessions and explicitly attached RPC in separate tests. Retain real Bluetooth tests for discovery, pairing, permissions, profiles and Android radio behavior that this byte stream cannot reproduce.

Wireless ADB already fits the host-run design. Direct Wi-Fi between devices without an ADB host is a separate transport with its own discovery, authentication and network-permission decisions. Evaluate it after the ADB workflow meets the device matrix and speed requirements.

## Interactive watcher follow-up

The December 1, 2026 Windows run used the Compose sample on two emulators, a Realme over USB, and a Pixel 8 Pro over wireless ADB. Each pair type (emulator and emulator, emulator and phone, phone and phone) discovered, connected, and received distinct text in both directions. The watcher detected a second emulator added after startup. One emulator kept sessions to another emulator and the Pixel. A message addressed to the Pixel did not appear on the other emulator. After restarting the app on that emulator, the watcher resent the configuration and the app rejoined using the same reverse mapping. The session with the Pixel remained usable.

- [x] **Verify wireless tunnel cleanup on hardware.** Disconnecting and reconnecting wireless ADB on the Pixel replaced its mapping and removed the old one. The Realme kept its mapping. Stopping the watcher with Enter left no test mappings on any of the four devices.
- [x] **Verify emulator startup and relay registration.** The watcher reported relay registration for both emulators, including the emulator added after startup. Both completed a bidirectional exchange.
- [ ] **Run the watcher on Linux and macOS.** Start with no devices, add and remove an authorized device, and press Enter to confirm cleanup. Check that unrelated reverse mappings survive.

## References

[ADB command reference](https://android.googlesource.com/platform/packages/modules/adb/+/refs/heads/main/docs/user/adb.1.md) · [Android foreground service launch restrictions](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start) · [Gradle Application Plugin](https://docs.gradle.org/current/userguide/application_plugin.html)
