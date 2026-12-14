# AWARE LINK

A decentralized Android peer-to-peer network built on Wi-Fi Aware (NAN). Every phone is a stateful node: it discovers nearby peers, authenticates direct links, maintains an ephemeral peer registry and route table, and forwards messages across multiple independent Wi-Fi Aware links.

This repository is the canonical source for the AWARE LINK Android application.

## What is implemented

- Native Kotlin Android application (min SDK 29).
- Simultaneous Wi-Fi Aware publish and subscribe discovery.
- Stable 128-bit installation identity.
- Deterministic connection roles: lower node ID dials; higher node ID listens.
- Pairwise PSK derivation and nonce-based HMAC-SHA256 authentication for direct links.
- Bounded peer registry (256 known peers) with stale discovery expiry.
- Deterministic path-vector routing: shortest hop count, then lexicographic next-hop tie-break.
- Route advertisements with sequence numbers, split-horizon path checks, periodic refresh and route expiry.
- Multi-hop unicast, broadcast flooding fallback, TTL and path loop prevention.
- Duplicate suppression (bounded 4,096-message cache).
- Heartbeat acknowledgements and stale-link teardown.
- Peer IDs and selected routes visible in the app status panel.
- JVM unit tests for codecs, registry capacity, route selection, loop rejection and a three-node chain.
- GitHub Actions workflow builds the debug APK and runs unit tests; the APK is published as a workflow artifact when the build passes.

## Build

Open the repository in Android Studio, or use Gradle 8.9 with JDK 17 and Android SDK platform 35:

```bash
gradle testDebugUnitTest assembleDebug
```

The debug APK is produced at:

```
app/build/outputs/apk/debug/app-debug.apk
```

The GitHub Actions workflow uploads that APK as the artifact named `aware-link-debug-apk` after a successful build.

## Two-device and mesh test

1. Install the debug APK on at least two Wi-Fi Aware-capable Android phones (Android 10+).
2. Enable Wi-Fi and grant Nearby devices permission (or Location permission on older Android versions).
3. Enter the same high-entropy pairing secret on each participating phone. It must be at least 8 characters.
4. Start discovery on each phone. Compare the full node IDs in the event log.
5. Leave the destination field blank to broadcast, or enter a full 32-character node ID for unicast.

For a multi-hop test, use three compatible phones in a chain: A can reach B, B can reach C, and A cannot directly reach C. Start all three, wait for route advertisements, then send from A to C using C's node ID. The app status panel displays known peers and selected routes.

## Stateless vs stateful

The network node is **stateful**. It keeps identity, radio sessions, direct links, peer records, routes, timers and a duplicate cache. The individual wire envelope is self-contained (origin, destination, TTL, path and payload), so a relay does not need a central session server to parse or forward it. There is no central server dependency.

## Important limitations

- Wi-Fi Aware support and simultaneous data-path limits depend on each phone's chipset, firmware and Android build. The three-node test must be run on actual hardware.
- Direct peers authenticate with the shared pairing secret. Relayed messages are not yet end-to-end signed by the origin; an intermediate member of the pairing group could alter a forwarded payload.
- Key rotation, revocation, per-peer trust onboarding, persistent routes, background operation and production-grade congestion/backpressure are not implemented.
- A successful CI build does not establish that the radio links work on every device.
