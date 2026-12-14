package com.awarelink.core

/**
 * Deterministic path-vector route table. Shortest hop count wins; ties are broken by
 * lexicographically smallest next-hop ID. Advertised paths are checked for loops.
 */
class RouteTable(
    private val localId: String,
    private val maxHops: Int = 8,
    private val routeLifetimeMs: Long = 75_000L,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    data class Route(
        val destinationId: String,
        val nextHopId: String,
        val hops: Int,
        val path: List<String>,
        val direct: Boolean,
        val updatedAtMs: Long
    )

    private data class Candidate(
        val nextHop: String,
        val path: List<String>,
        val learnedFrom: String,
        val direct: Boolean,
        val updatedAt: Long
    )

    private val candidates = HashMap<String, MutableMap<String, Candidate>>()
    private val lastSequenceByPeer = HashMap<String, Long>()
    private val selected = HashMap<String, Route>()
    private data class Fingerprint(val nextHop: String, val path: List<String>, val direct: Boolean)

    @Synchronized
    fun directUp(peerId: String): Boolean {
        if (!valid(peerId) || peerId == localId) return false
        val before = fingerprint()
        candidates.getOrPut(peerId) { HashMap() }[peerId] =
            Candidate(peerId, listOf(localId, peerId), peerId, true, clock())
        recompute()
        return before != fingerprint()
    }

    @Synchronized
    fun directDown(peerId: String): Boolean {
        val before = fingerprint()
        candidates.values.forEach { byHop ->
            byHop.entries.removeAll { (_, candidate) ->
                candidate.nextHop == peerId || candidate.learnedFrom == peerId
            }
        }
        candidates.entries.removeAll { it.value.isEmpty() }
        lastSequenceByPeer.remove(peerId)
        recompute()
        return before != fingerprint()
    }

    @Synchronized
    fun applyAdvertisement(fromPeer: String, sequence: Long, routes: List<AdvertisedRoute>): Boolean {
        if (!valid(fromPeer) || sequence < 0) return false
        if (sequence <= (lastSequenceByPeer[fromPeer] ?: -1L)) return false
        val before = fingerprint()
        lastSequenceByPeer[fromPeer] = sequence

        candidates.values.forEach { byHop ->
            byHop.entries.removeAll { (_, candidate) -> !candidate.direct && candidate.learnedFrom == fromPeer }
        }
        candidates.entries.removeAll { it.value.isEmpty() }

        val now = clock()
        routes.take(MeshCodec.MAX_ROUTES).forEach { advertised ->
            val path = advertised.path
            if (advertised.destinationId == localId ||
                path.firstOrNull() != fromPeer ||
                path.lastOrNull() != advertised.destinationId ||
                localId in path ||
                path.size > maxHops + 1 ||
                path.distinct().size != path.size
            ) return@forEach

            val fullPath = listOf(localId) + path
            val candidate = Candidate(fromPeer, fullPath, fromPeer, false, now)
            candidates.getOrPut(advertised.destinationId) { HashMap() }[fromPeer] = candidate
        }
        recompute()
        return before != fingerprint()
    }

    @Synchronized
    fun nextHop(destinationId: String): String? = selected[destinationId]?.nextHopId

    @Synchronized
    fun snapshot(): List<Route> = selected.values.sortedBy { it.destinationId }

    @Synchronized
    fun exportFor(recipientId: String): List<AdvertisedRoute> = selected.values
        .filter { it.destinationId != recipientId && recipientId !in it.path && it.path.size <= maxHops + 1 }
        .sortedBy { it.destinationId }
        .map { AdvertisedRoute(it.destinationId, it.path) }
        .take(MeshCodec.MAX_ROUTES)

    @Synchronized
    fun expire(): Boolean {
        val before = fingerprint()
        val now = clock()
        candidates.values.forEach { byHop ->
            byHop.entries.removeAll { (_, candidate) ->
                !candidate.direct && now - candidate.updatedAt > routeLifetimeMs
            }
        }
        candidates.entries.removeAll { it.value.isEmpty() }
        recompute()
        return before != fingerprint()
    }

    @Synchronized
    fun clear() {
        candidates.clear()
        lastSequenceByPeer.clear()
        selected.clear()
    }

    private fun fingerprint(): Map<String, Fingerprint> = selected.mapValues { (_, route) ->
        Fingerprint(route.nextHopId, route.path, route.direct)
    }

    private fun recompute() {
        selected.clear()
        candidates.forEach { (destination, byHop) ->
            val best = byHop.values.minWithOrNull(
                compareBy<Candidate> { it.path.size }
                    .thenBy { it.nextHop }
            ) ?: return@forEach
            selected[destination] = Route(
                destinationId = destination,
                nextHopId = best.nextHop,
                hops = best.path.size - 1,
                path = best.path,
                direct = best.direct,
                updatedAtMs = best.updatedAt
            )
        }
    }

    private fun valid(id: String): Boolean = id.matches(Regex("[0-9a-f]{32}"))
}
