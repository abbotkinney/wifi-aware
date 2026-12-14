package com.awarelink.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MeshRouterTest {
    @Test fun threeNodeChainForwardsUnicastAcrossTwoDirectLinks() {
        val a = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        val b = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        val c = "cccccccccccccccccccccccccccccccc"

        val registryA = PeerRegistry(a)
        val registryB = PeerRegistry(b)
        val registryC = PeerRegistry(c)
        val routesA = RouteTable(a)
        val routesB = RouteTable(b)
        val routesC = RouteTable(c)

        lateinit var routerA: MeshRouter
        lateinit var routerB: MeshRouter
        lateinit var routerC: MeshRouter
        val delivered = mutableListOf<Pair<String, String>>()

        routerA = MeshRouter(
            a, registryA, routesA,
            { peer, bytes ->
                if (peer == b) { routerB.receive(a, bytes); true } else false
            },
            { origin, text -> delivered += origin to text }
        )
        routerB = MeshRouter(
            b, registryB, routesB,
            { peer, bytes ->
                when (peer) {
                    a -> { routerA.receive(b, bytes); true }
                    c -> { routerC.receive(b, bytes); true }
                    else -> false
                }
            },
            { origin, text -> delivered += origin to text }
        )
        routerC = MeshRouter(
            c, registryC, routesC,
            { peer, bytes ->
                if (peer == b) { routerB.receive(c, bytes); true } else false
            },
            { origin, text -> delivered += origin to text }
        )

        registryA.authenticated(b)
        registryB.authenticated(a)
        registryB.authenticated(c)
        registryC.authenticated(b)
        routerA.peerConnected(b)
        routerB.peerConnected(a)
        routerB.peerConnected(c)
        routerC.peerConnected(b)

        assertEquals(b, routesA.nextHop(c))
        assertTrue(routerA.sendText(c, "hello over the mesh"))
        assertTrue(delivered.contains(a to "hello over the mesh"))
        assertTrue(delivered.contains(a to "hello over the mesh"))
    }
}
