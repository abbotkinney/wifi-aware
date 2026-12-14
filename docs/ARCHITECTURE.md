# AWARE LINK architecture

## Node model

A phone is a **stateful node**. It stores a stable installation identity and maintains volatile radio sessions, authenticated direct links, a bounded peer registry, a route table, message de-duplication state, and timers. There is no central coordination server. Peer and route state is reconstructed from discovery and advertisements after a restart.

The term *stateless* applies only to individual wire envelopes: each message carries its own origin, destination, TTL, path and payload. A receiver does not need a server-side conversation session to parse an envelope.

## Layers

1. **Wi-Fi Aware discovery:** each node publishes and subscribes to the same service name and advertises its stable 128-bit node ID.
2. **Deterministic link negotiation:** the lexicographically lower node ID initiates; the higher ID listens. The pairwise Wi-Fi Aware PSK is derived from the shared pairing secret and sorted peer IDs.
3. **Direct-link authentication:** a fresh 256-bit nonce and HMAC-SHA256 challenge/response authenticate the TCP link.
4. **Peer registry:** bounded in-memory records distinguish discovered peers from authenticated direct neighbors. Capacity is 256; authenticated direct peers are never silently evicted to admit another peer. Stale unauthenticated records expire.
5. **Route table:** path-vector advertisements contain a monotonically increasing per-node sequence and complete bounded paths. Loops containing the receiving node are rejected. Shortest paths win; ties use lexicographically smallest next-hop ID. Route candidates age out.
6. **Mesh forwarding:** unicast uses the selected next hop. Unknown destinations and broadcasts use bounded flooding, with TTL, path exclusion and a 4,096-entry / 3-minute duplicate cache.
7. **Link maintenance:** 10-second heartbeat frames require acknowledgements; a direct link is closed after 40 seconds without an acknowledgement. Route advertisements refresh every 30 seconds, learned routes age out after 75 seconds, and stale peer expiry runs on the heartbeat tick.

## Wire bounds

- Discovery-control frames: AWL1 magic, version, type, 16-bit payload length, payload; maximum 224 bytes.
- Mesh frames: AWM1 magic, version, kind, message ID, origin, optional destination, TTL, path vector and payload.
- Maximum mesh frame: 60 KiB; maximum application payload: 48 KiB.
- Maximum path vector: 16 nodes; default message TTL: 8 hops; route-table maximum advertised routes: 128.

## Mesh semantics

- Broadcast is delivered once per node and forwarded to all eligible authenticated direct neighbors except the ingress and nodes already in the path.
- Unicast is delivered at the destination. If no usable route exists, the message is flooded with the same message ID and bounded TTL.
- Every relay appends itself to the path. Duplicate message IDs are discarded.
- Each direct Wi-Fi Aware data path is independent. Multi-hop forwarding is performed by the app; Wi-Fi Aware itself does not create a native multi-hop mesh.

## Security and limitations

- The current link handshake authenticates each **direct** peer using the shared pairing secret.
- Relayed payloads are not yet end-to-end signed by the origin. An intermediate member of the pairing group can construct or alter a forwarded message. Do not treat the current mesh as end-to-end authenticated against malicious group members.
- The shared pairing secret must be distributed out-of-band and should be high entropy. This prototype does not yet implement key rotation, revocation, per-peer trust onboarding, or persistent route storage.
- Android Wi-Fi Aware availability and simultaneous data-path limits vary by device, chipset, firmware and OS. A successful source build does not prove multi-peer hardware behavior. Test on at least three compatible devices to validate multi-hop routes.
- The app is foreground-only. Background operation, battery policy, reconnection strategy and production-grade backpressure remain future work.
