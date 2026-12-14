package com.awarelink.core

import org.junit.Assert.*
import org.junit.Test

class MeshCoreTest {
    private val local = "00000000000000000000000000000000"
    private val peerA = "11111111111111111111111111111111"
    private val peerB = "22222222222222222222222222222222"
    private val peerC = "33333333333333333333333333333333"

    @Test fun stableIdentityAndPairwisePassphraseHaveFixedHexWidths() {
        assertEquals(32, Protocol.peerId("test-seed").length)
        assertEquals(32, Protocol.deriveAwarePassphrase("long-shared-secret", peerA, peerB).length)
        assertEquals(Protocol.deriveAwarePassphrase("long-shared-secret", peerA, peerB),
            Protocol.deriveAwarePassphrase("long-shared-secret", peerB, peerA))
    }

    @Test fun discoveryControlFrameRoundTripsAndRejectsBadMagic() {
        val encoded = Protocol.frame(Protocol.HELLO, peerA.toByteArray())
        assertEquals(peerA, Protocol.parse(encoded)?.payload?.toString(Charsets.UTF_8))
        encoded[0] = 0
        assertNull(Protocol.parse(encoded))
    }

    @Test fun meshEnvelopeAndRouteAdvertisementRoundTrip() {
        val envelope = MeshEnvelope(
            MeshKind.TEXT, "message-1", peerA, peerC, 7,
            listOf(peerA, peerB), "hello".toByteArray()
        )
        val decoded = MeshCodec.decode(MeshCodec.encode(envelope))
        assertNotNull(decoded)
        assertEquals(envelope.kind, decoded?.kind)
        assertEquals(envelope.originId, decoded?.originId)
        assertEquals(envelope.destinationId, decoded?.destinationId)
        assertEquals(envelope.path, decoded?.path)
        assertArrayEquals(envelope.payload, decoded?.payload)

        val adv = RouteAdvertisement(9, listOf(AdvertisedRoute(peerC, listOf(peerA, peerB, peerC))))
        assertEquals(adv, MeshCodec.decodeRoutes(MeshCodec.encodeRoutes(adv)))
    }

    @Test fun meshCodecRejectsDuplicatePathAndTruncatedFrame() {
        val invalid = MeshEnvelope(
            MeshKind.TEXT, "message-2", peerA, peerC, 5,
            listOf(peerA, peerA), byteArrayOf(1)
        )
        assertThrows(IllegalArgumentException::class.java) { MeshCodec.encode(invalid) }
        val valid = MeshCodec.encode(
            MeshEnvelope(MeshKind.TEXT, "message-3", peerA, peerC, 5, listOf(peerA), byteArrayOf(1))
        )
        assertNull(MeshCodec.decode(valid.copyOf(valid.size - 1)))
    }

    @Test fun routeTableChoosesShortestThenLexicographicNextHop() {
        val table = RouteTable(local)
        table.directUp(peerB)
        table.directUp(peerA)
        table.applyAdvertisement(peerB, 1, listOf(AdvertisedRoute(peerC, listOf(peerB, peerC))))
        table.applyAdvertisement(peerA, 1, listOf(AdvertisedRoute(peerC, listOf(peerA, peerC))))
        assertEquals(peerA, table.nextHop(peerC))
        assertEquals(2, table.snapshot().first { it.destinationId == peerC }.hops)
    }

    @Test fun identicalNewerRouteAdvertisementDoesNotTriggerAnotherAdvertisement() {
        var now = 100L
        val table = RouteTable(local, clock = { now })
        table.directUp(peerA)
        val route = listOf(AdvertisedRoute(peerC, listOf(peerA, peerC)))
        assertTrue(table.applyAdvertisement(peerA, 1, route))
        now = 200L
        assertFalse(table.applyAdvertisement(peerA, 2, route))
    }

    @Test fun routeTableRejectsPathsContainingLocalNode() {
        val table = RouteTable(local)
        table.directUp(peerA)
        val changed = table.applyAdvertisement(
            peerA, 1,
            listOf(AdvertisedRoute(peerC, listOf(peerA, local, peerC)))
        )
        assertFalse(changed)
        assertNull(table.nextHop(peerC))
    }

    @Test fun newerAdvertisementWithdrawsOldRoutesFromThatNeighbor() {
        val table = RouteTable(local)
        table.directUp(peerA)
        table.applyAdvertisement(peerA, 1, listOf(AdvertisedRoute(peerC, listOf(peerA, peerC))))
        assertEquals(peerA, table.nextHop(peerC))
        table.applyAdvertisement(peerA, 2, emptyList())
        assertNull(table.nextHop(peerC))
    }

    @Test fun peerRegistryNeverExceedsCapacityOrEvictsAuthenticatedPeer() {
        val registry = PeerRegistry(local, capacity = 1)
        assertTrue(registry.authenticated(peerA))
        assertFalse(registry.authenticated(peerB))
        assertEquals(listOf(peerA), registry.directPeerIds().toList())
        assertEquals(1, registry.snapshot().size)
    }

    @Test fun peerRegistryExpiresOnlyStaleUnauthenticatedEntries() {
        var now = 100L
        val registry = PeerRegistry(local, staleAfterMs = 50L, clock = { now })
        registry.discovered(peerA)
        registry.discovered(peerB)
        registry.authenticated(peerB)
        now = 200L
        assertEquals(listOf(peerA), registry.expire())
        assertEquals(listOf(peerB), registry.directPeerIds().toList())
    }
}
