package com.awarelink.core

import java.nio.charset.StandardCharsets
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Multi-hop forwarding over authenticated direct Wi-Fi Aware links.
 * Unknown destinations use bounded flooding; known destinations use the route table.
 */
class MeshRouter(
    private val localId: String,
    private val registry: PeerRegistry,
    private val routes: RouteTable,
    private val transport: (peerId: String, bytes: ByteArray) -> Boolean,
    private val onText: (originId: String, text: String) -> Unit,
    private val log: (String) -> Unit = {},
    private val onPeerTimeout: (peerId: String) -> Unit = {},
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private val seen = LinkedHashMap<String, Long>(512, 0.75f, true)
    private val lastHeartbeatAck = ConcurrentHashMap<String, Long>()
    private val sequence = AtomicLong(0)
    private val maxSeen = 4096
    private val seenLifetimeMs = 180_000L
    private val defaultTtl = 8
    private val heartbeatTimeoutMs = 40_000L
    private val routeRefreshMs = 30_000L
    @Volatile private var lastRouteAdvertisementAt = 0L

    @Synchronized
    fun peerConnected(peerId: String) {
        registry.authenticated(peerId, setOf("mesh-v1"))
        routes.directUp(peerId)
        lastHeartbeatAck[peerId] = clock()
        advertiseRoutes()
        log("Mesh link up: " + peerId.take(8))
    }

    @Synchronized
    fun peerDisconnected(peerId: String) {
        registry.disconnected(peerId)
        routes.directDown(peerId)
        lastHeartbeatAck.remove(peerId)
        advertiseRoutes()
        log("Mesh link down: " + peerId.take(8))
    }

    fun sendText(destinationId: String?, text: String): Boolean {
        val payload = text.toByteArray(StandardCharsets.UTF_8)
        if (payload.isEmpty() || payload.size > MeshCodec.MAX_PAYLOAD_BYTES) return false
        if (destinationId != null && !validId(destinationId)) return false
        if (destinationId == localId) {
            onText(localId, text)
            return true
        }
        val envelope = MeshEnvelope(
            MeshKind.TEXT, MeshCodec.newMessageId(), localId, destinationId,
            defaultTtl, listOf(localId), payload
        )
        remember(envelope.messageId)
        onText(localId, text)
        return forward(envelope, incomingPeer = null)
    }

    fun receive(fromPeer: String, bytes: ByteArray) {
        val envelope = MeshCodec.decode(bytes) ?: run {
            log("Dropped malformed mesh frame from " + fromPeer.take(8))
            return
        }
        if (envelope.path.lastOrNull() != fromPeer || localId in envelope.path) return
        if (!remember(envelope.messageId)) return
        registry.touch(fromPeer)

        when (envelope.kind) {
            MeshKind.ROUTE_ADVERTISEMENT -> {
                val advertisement = MeshCodec.decodeRoutes(envelope.payload) ?: return
                if (routes.applyAdvertisement(fromPeer, advertisement.sequence, advertisement.routes)) {
                    log("Route table updated via " + fromPeer.take(8))
                    advertiseRoutes()
                }
            }
            MeshKind.HEARTBEAT -> sendHeartbeatAck(fromPeer, envelope.messageId)
            MeshKind.HEARTBEAT_ACK -> lastHeartbeatAck[fromPeer] = clock()
            MeshKind.TEXT -> {
                val text = String(envelope.payload, StandardCharsets.UTF_8)
                if (envelope.destinationId == null) {
                    onText(envelope.originId, text)
                    forward(envelope, fromPeer)
                } else if (envelope.destinationId == localId) {
                    onText(envelope.originId, text)
                } else {
                    forward(envelope, fromPeer)
                }
            }
        }
    }

    @Synchronized
    fun heartbeat() {
        val now = clock()
        registry.directPeerIds().forEach { peer ->
            val lastAck = lastHeartbeatAck[peer] ?: now.also { lastHeartbeatAck[peer] = it }
            if (now - lastAck > heartbeatTimeoutMs) {
                log("Peer heartbeat timed out: " + peer.take(8))
                onPeerTimeout(peer)
                return@forEach
            }
            val envelope = MeshEnvelope(
                MeshKind.HEARTBEAT, MeshCodec.newMessageId(), localId, peer,
                1, listOf(localId), byteArrayOf()
            )
            transport(peer, MeshCodec.encode(envelope))
        }
        if (routes.expire() || now - lastRouteAdvertisementAt >= routeRefreshMs) advertiseRoutes()
        registry.expire()
        pruneSeen()
    }

    private fun sendHeartbeatAck(peer: String, acknowledgedId: String) {
        val envelope = MeshEnvelope(
            MeshKind.HEARTBEAT_ACK, MeshCodec.newMessageId(), localId, peer,
            1, listOf(localId), acknowledgedId.toByteArray(StandardCharsets.UTF_8)
        )
        transport(peer, MeshCodec.encode(envelope))
    }

    @Synchronized
    private fun advertiseRoutes() {
        lastRouteAdvertisementAt = clock()
        val next = sequence.incrementAndGet()
        registry.directPeerIds().forEach { peer ->
            val payload = MeshCodec.encodeRoutes(RouteAdvertisement(next, routes.exportFor(peer)))
            val envelope = MeshEnvelope(
                MeshKind.ROUTE_ADVERTISEMENT, MeshCodec.newMessageId(), localId, peer,
                1, listOf(localId), payload
            )
            transport(peer, MeshCodec.encode(envelope))
        }
    }

    private fun forward(envelope: MeshEnvelope, incomingPeer: String?): Boolean {
        if (envelope.ttl <= 0 || (incomingPeer != null && envelope.ttl <= 1)) return false
        val nextPath = if (envelope.path.lastOrNull() == localId) {
            envelope.path
        } else {
            if (envelope.path.size >= MeshCodec.MAX_PATH_NODES) return false
            envelope.path + localId
        }
        val nextTtl = if (incomingPeer == null) envelope.ttl else envelope.ttl - 1
        val nextEnvelope = envelope.copy(ttl = nextTtl, path = nextPath)
        val encoded = MeshCodec.encode(nextEnvelope)
        val destination = envelope.destinationId
        var attemptedNextHop: String? = null
        if (destination != null) {
            val nextHop = routes.nextHop(destination)
            if (nextHop != null && nextHop != incomingPeer && nextHop !in nextPath) {
                attemptedNextHop = nextHop
                if (transport(nextHop, encoded)) return true
            }
            // Unknown or temporarily unusable route: bounded flooding fallback.
        }
        var sent = false
        registry.directPeerIds().asSequence()
            .filter { it != incomingPeer && it != attemptedNextHop && it !in nextPath }
            .forEach { peer -> if (transport(peer, encoded)) sent = true }
        return sent
    }

    @Synchronized
    fun reset() {
        seen.clear()
        lastHeartbeatAck.clear()
        sequence.set(0)
        lastRouteAdvertisementAt = 0L
    }

    @Synchronized
    private fun remember(messageId: String): Boolean {
        pruneSeen()
        if (seen.containsKey(messageId)) return false
        seen[messageId] = clock()
        while (seen.size > maxSeen) {
            val eldest = seen.entries.iterator()
            if (eldest.hasNext()) { eldest.next(); eldest.remove() } else break
        }
        return true
    }

    private fun pruneSeen() {
        val cutoff = clock() - seenLifetimeMs
        val iterator = seen.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value < cutoff) iterator.remove() else break
        }
    }

    private fun validId(value: String): Boolean = value.matches(Regex("[0-9a-f]{32}"))
}
