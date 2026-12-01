# AdbPeerLink and LapisBt integration plan

## Recommendation

Make the sample and the LapisBt test adapter feel familiar. Keep AdbPeerLink as a general-purpose peer and byte-stream library. Expose LapisBt behavior through a test-only adapter that uses AdbPeerLink underneath. Build that adapter around explicit sessions and service selection.

There are three useful levels of similarity. The sample can match the LapisBt sample's scan, listen, connect, disconnect and messaging workflow now. The libraries can share observable state and session semantics where they mean the same thing. Hardware behavior stays with Android Bluetooth and the existing in-process simulator.

## What each project provides today

| Concern | LapisBt | AdbPeerLink | Direction |
| --- | --- | --- | --- |
| Availability | Adapter state, support checks, scan mode and Android permissions | Relay availability plus host-side ADB authorization and transport state | Distinguish radio availability from relay availability. Report each using its real state. |
| Discovery | Start and stop operations with scanned, paired and connected device flows | A live StateFlow of peers registered with one relay | The adapter can start and stop observing the directory and retain scan results. Treat expired entries as snapshots. |
| Identity | MAC-shaped Bluetooth address, name, alias and hardware metadata | Run-scoped peer ID and display name. The sample also shows an ADB serial. | Assign a deterministic simulated address per configured peer inside the adapter. Treat serials as display and host-selection data. |
| Listening and connecting | RFCOMM service UUIDs, two pairing modes and a per-call accept operation | Connect by peer ID, accept an offer, and open a dedicated stream socket. A link can hold several sessions. | Add a generic service identifier to ADB offers when the adapter needs listener-level routing. Map RFCOMM UUIDs at the boundary. |
| Data and lifetime | Address-based send and receive callbacks over blocking streams. Connected-device and event flows reflect LapisBt-managed sockets. | A closeable PeerSession with suspend read and write, per-session sockets and a relay directory | Share session ownership, EOF, cancellation and connection isolation. Preserve address-based calls through LapisBt compatibility rules. |

The existing `SimulatedBluetoothEnvironment` already injects fake adapter, device, server socket, client socket and event abstractions into `LapisBtImpl`. It also models pairing, permissions and other Bluetooth-specific behavior. Keep using it for deterministic tests. An ADB implementation of every adapter method would duplicate that simulator and force ADB to emulate hardware state. The narrower cross-process session adapter covers the missing transport and Android process boundary.

The current LapisBt roadmap already calls for first-class sessions in item 6. The transport adapter should build on that item. This plan covers the core LapisBt API and raw byte sessions. The sample can use AdbPeerLink directly while the adapter is in development.

## 1. Finish sample parity independently

Keep the Compose screen, immutable screen state from the ViewModel and UI actions. Run a real scan job over the relay directory while scanning. Stop the job and retain its last results. Show connected peers independently, keep listening available while connected, and select one connected peer or all peers for sending. Use model and ADB serial for display, and a peer ID for routing.

Do not move sample-specific behavior into the general-purpose transport. Message framing, recipient selection, broadcast and saved UI state belong in the sample or a consumer. Keep the existing two-device verification task and the separate interactive sample task.

**Tests first.** Check that stopping a scan retains results and restarting refreshes them. With A connected to B and C, send separately, send to both, receive from both and disconnect only B. Verify duplicate model names are distinguished by serial.

## 2. Agree on session semantics in LapisBt

Implement roadmap item 6 on its own branch. Give every successful connect or accept a specific remote identity, service UUID, byte streams and close operation. Select and document the address-based compatibility rule. Keep the real RFCOMM and in-process simulation entry points.

Define the smallest contract needed by the test adapter. Start with session bytes, identity, service selection and lifecycle. Avoid publishing a broad transport interface until both RFCOMM and ADB use it. Decide how blocking InputStream and OutputStream consumers are supported without nesting runBlocking around each suspend operation. Verify ownership with tests before introducing the adapter.

**Tests first.** Cover cancelling connect or accept, one reader and one writer, byte ordering, EOF, repeated reconnect, and a late failure on an old session while a replacement session stays usable.

## 3. Route ADB sessions to a service

First exercise a single service over the existing PeerLink API in a test harness. Then add optional generic service identifiers if the adapter needs remote UUID selection or more than one listener. Register listeners and route offers in the relay control plane. Preserve existing connect and accept callers through a default service or an explicit versioned path. Keep accepted streams byte-transparent.

Stops and expiration should apply to one listener or offer. A relay disconnect ends the affected link and its sessions. A local disconnect ends only the indicated session. The adapter should match LapisBt's service-availability behavior where possible and expose a clear error when the relay or requested service is absent.

**Tests first.** Open two services on B, route each to its own listener, reject an unknown service, close one listener without touching the other, and verify existing default-service callers.

## 4. Build a test-only adapter

Place the adapter in a separate LapisBt test or integration module. Use the existing ADB runner to supply endpoints to the core test harness. The Android side receives the endpoint and registers with the relay. Keep ADB commands in AdbPeerLink's host runner and avoid adding an ADB dependency to LapisBt production builds.

Map one logical peer to one configured simulated address. Document the mapping lifetime and reject collisions before connecting. Preserve separation between discovered peers and connected sessions. Emulate a specific hardware feature only if a cross-process test demonstrates that it needs it. Use the existing in-process simulator and physical Bluetooth tests for pairing dialogs, radio and permission behavior, service discovery on real devices, profiles and interoperability.

**Tests first.** Use one shared byte-session contract for real and simulated implementations where applicable. Run cross-process tests for a raw session, two simultaneous sessions, targeted disconnect and relay loss.

## 5. Verify the core API across devices

**Release gate.** Use the core LapisBt API on A to open raw sessions to B and C at the same time. Exchange different data with each peer and verify that it reaches only the selected session. Disconnect B and keep C usable, then reconnect B and verify that the old session cannot read, write, or disconnect the replacement. Repeat the relevant tests across emulator and phone pairings. Preserve the existing real Bluetooth and in-process test suites.

## Branch order

1. Finish the AdbPeerLink sample on `codex/adb-sample`.
2. Implement LapisBt session ownership and tests on a LapisBt feature branch from `develop`.
3. Add service routing on a separate AdbPeerLink branch if the single-service experiment confirms the need.
4. Add the LapisBt ADB test adapter once the first two integration contracts are stable.
5. Verify simultaneous core sessions and targeted cleanup across the device matrix.
