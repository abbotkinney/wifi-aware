# AWARE LINK

A decentralized Android peer-to-peer network built on Wi-Fi Aware (NAN). Each phone is a stateful node: it discovers nearby peers, authenticates direct links, maintains an ephemeral peer registry and route table, and forwards messages across multiple direct Wi-Fi Aware links.

This repository is the canonical source for the AWARE LINK Android application. See `docs/ARCHITECTURE.md` for the protocol and mesh behavior.

## Status

The first implementation establishes the Android project, Wi-Fi Aware discovery and authenticated TCP link layer, bounded peer registry, deterministic path-vector routing, multi-hop forwarding, flooding fallback, and JVM unit tests. Hardware support and Android runtime behavior must still be verified on multiple compatible devices.
