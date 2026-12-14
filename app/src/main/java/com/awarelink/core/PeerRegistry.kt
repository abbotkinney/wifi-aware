package com.awarelink.core

/**
 * Bounded, in-memory view of peers. Identity is stable across app launches; reachability,
 * authentication and last-seen data are deliberately ephemeral.
 */
class PeerRegistry(
    private val localId: String,
    private val capacity: Int = 256,
    private val staleAfterMs: Long = 90_000L,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    data class Peer(
        val id: String,
        val discovered: Boolean,
        val authenticated: Boolean,
        val lastSeenMs: Long,
        val capabilities: Set<String>
    )

    private val peers = LinkedHashMap<String, Peer>()

    @Synchronized
    fun discovered(id: String, capabilities: Set<String> = emptySet()) {
        if (!valid(id) || id == localId) return
        val old = peers[id]
        peers[id] = Peer(
            id = id,
            discovered = true,
            authenticated = old?.authenticated ?: false,
            lastSeenMs = clock(),
            capabilities = old?.capabilities.orEmpty() + capabilities
        )
        trim()
    }

    @Synchronized
    fun authenticated(id: String, capabilities: Set<String> = emptySet()) {
        if (!valid(id) || id == localId) return
        val old = peers[id]
        peers[id] = Peer(
            id = id,
            discovered = old?.discovered ?: false,
            authenticated = true,
            lastSeenMs = clock(),
            capabilities = old?.capabilities.orEmpty() + capabilities
        )
        trim()
    }

    @Synchronized
    fun touch(id: String) {
        val old = peers[id] ?: return
        peers[id] = old.copy(lastSeenMs = clock())
    }

    @Synchronized
    fun disconnected(id: String) {
        val old = peers[id] ?: return
        peers[id] = old.copy(authenticated = false, lastSeenMs = clock())
    }

    @Synchronized
    fun expire(): List<String> {
        val now = clock()
        val expired = peers.values
            .filter { !it.authenticated && now - it.lastSeenMs > staleAfterMs }
            .map { it.id }
        expired.forEach(peers::remove)
        return expired
    }

    @Synchronized
    fun snapshot(): List<Peer> = peers.values.sortedBy { it.id }

    @Synchronized
    fun directPeerIds(): Set<String> = peers.values
        .filter { it.authenticated }
        .mapTo(sortedSetOf()) { it.id }

    @Synchronized
    fun clear() {
        peers.clear()
    }

    private fun trim() {
        while (peers.size > capacity) {
            val victim = peers.values
                .filterNot { it.authenticated }
                .minByOrNull { it.lastSeenMs }?.id ?: break
            peers.remove(victim)
        }
    }

    private fun valid(id: String): Boolean = id.matches(Regex("[0-9a-f]{32}"))
}
