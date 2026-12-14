package com.awarelink.core

import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.aware.*
import android.os.Handler
import android.os.Looper
import java.io.*
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Wi-Fi Aware provides direct links; MeshRouter composes them into a multi-hop overlay. */
class AwareEngine(private val context: Context, private val emit: (String) -> Unit) {
    private val manager = context.getSystemService(Context.WIFI_AWARE_SERVICE) as? WifiAwareManager
    private val connectivity = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val executor = Executors.newCachedThreadPool()
    @Volatile private var scheduler = Executors.newSingleThreadScheduledExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val prefs = context.getSharedPreferences("aware-link", Context.MODE_PRIVATE)

    private val localId: String by lazy {
        val seed = prefs.getString("node_seed", null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString("node_seed", it).apply()
        }
        Protocol.peerId(seed)
    }

    @Volatile var status: String = "Checking device capability"
        private set
    @Volatile private var pairingSecret: String = ""
    @Volatile private var awareSession: WifiAwareSession? = null
    @Volatile private var pubSession: PublishDiscoverySession? = null
    @Volatile private var subSession: SubscribeDiscoverySession? = null
    @Volatile private var running = false

    private data class PeerRecord(val id: String, val handle: PeerHandle, val session: DiscoverySession)

    private class PeerLink(val socket: Socket) {
        private val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
        @Synchronized fun send(bytes: ByteArray) {
            require(bytes.size in 1..MeshCodec.MAX_FRAME_BYTES)
            output.writeInt(bytes.size)
            output.write(bytes)
            output.flush()
        }
        fun close() { try { socket.close() } catch (_: Exception) {} }
    }

    private val discovered = ConcurrentHashMap<String, PeerRecord>()
    private val listenersStarted = ConcurrentHashMap.newKeySet<String>()
    private val dialersStarted = ConcurrentHashMap.newKeySet<String>()
    private val connected = ConcurrentHashMap.newKeySet<String>()
    private val activeLinks = ConcurrentHashMap<String, PeerLink>()
    private val activeServers = ConcurrentHashMap<String, ServerSocket>()
    private val activeCallbacks = ConcurrentHashMap<String, ConnectivityManager.NetworkCallback>()

    private val registry by lazy { PeerRegistry(localId) }
    private val routeTable by lazy { RouteTable(localId) }
    private val mesh by lazy {
        MeshRouter(
            localId,
            registry,
            routeTable,
            ::sendToPeer,
            { origin, text -> log("MESSAGE from " + origin.take(8) + ": " + text) },
            ::log,
            ::closePeer
        )
    }

    @Synchronized
    fun start(secret: String) {
        if (secret.length < 8) { setStatus("Pairing secret must be at least 8 characters"); return }
        if (running) { log("Discovery already running"); return }
        if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_AWARE)) {
            setStatus("This phone does not advertise Wi-Fi Aware hardware"); return
        }
        val wifiAware = manager
        if (wifiAware == null) { setStatus("WifiAwareManager unavailable"); return }
        if (!wifiAware.isAvailable) {
            setStatus("Wi-Fi Aware unavailable. Enable Wi-Fi and check device support."); return
        }
        if (scheduler.isShutdown) scheduler = Executors.newSingleThreadScheduledExecutor()
        pairingSecret = secret
        running = true
        setStatus("Attaching to Wi-Fi Aware")
        wifiAware.attach(object : AttachCallback() {
            override fun onAttached(session: WifiAwareSession) {
                if (!running) { session.close(); return }
                awareSession = session
                log("Attached. Local node ID: " + localId)
                beginDiscovery(session)
                scheduler.scheduleAtFixedRate({ if (running) mesh.heartbeat() }, 10, 10, TimeUnit.SECONDS)
            }
            override fun onAttachFailed() {
                running = false
                setStatus("Wi-Fi Aware attach failed")
            }
        }, main)
    }

    private fun beginDiscovery(session: WifiAwareSession) {
        val publishConfig = PublishConfig.Builder()
            .setServiceName(Protocol.SERVICE)
            .setServiceSpecificInfo(localId.toByteArray(Charsets.US_ASCII))
            .build()
        val subscribeConfig = SubscribeConfig.Builder().setServiceName(Protocol.SERVICE).build()

        session.publish(publishConfig, object : DiscoverySessionCallback() {
            override fun onPublishStarted(session: PublishDiscoverySession) {
                pubSession = session
                log("Publisher active")
                updateRunningStatus()
            }
            override fun onMessageReceived(peerHandle: PeerHandle, message: ByteArray) {
                val activeSession = pubSession ?: return
                handleControl(peerHandle, activeSession, message)
            }
            override fun onSessionConfigFailed() { log("Publish configuration failed") }
            override fun onSessionTerminated() {
                pubSession = null
                log("Publish session terminated")
            }
        }, main)

        session.subscribe(subscribeConfig, object : DiscoverySessionCallback() {
            override fun onSubscribeStarted(session: SubscribeDiscoverySession) {
                subSession = session
                log("Subscriber active")
                updateRunningStatus()
            }
            override fun onServiceDiscovered(
                peerHandle: PeerHandle,
                serviceSpecificInfo: ByteArray,
                matchFilter: List<ByteArray>
            ) {
                val remoteId = serviceSpecificInfo.toString(Charsets.US_ASCII)
                if (!validPeerId(remoteId) || remoteId == localId) return
                val activeSession = subSession ?: return
                if (!rememberDiscovered(PeerRecord(remoteId, peerHandle, activeSession))) return
                log("Discovered peer " + remoteId.take(8))
                if (localId < remoteId) {
                    activeSession.sendMessage(peerHandle, 1, Protocol.frame(Protocol.HELLO, localId.toByteArray()))
                    log("Dialer role selected for " + remoteId.take(8) + "; HELLO sent")
                }
            }
            override fun onMessageReceived(peerHandle: PeerHandle, message: ByteArray) {
                val activeSession = subSession ?: return
                handleControl(peerHandle, activeSession, message)
            }
            override fun onServiceLost(peerHandle: PeerHandle, reason: Int) {
                discovered.entries.removeIf { it.value.handle == peerHandle }
                log("Peer advertisement lost (reason " + reason + "); existing data links are left intact")
            }
            override fun onSessionConfigFailed() { log("Subscribe configuration failed") }
            override fun onSessionTerminated() {
                subSession = null
                log("Subscribe session terminated")
            }
        }, main)
    }

    private fun handleControl(handle: PeerHandle, session: DiscoverySession, bytes: ByteArray) {
        val frame = Protocol.parse(bytes) ?: return
        when (frame.type) {
            Protocol.HELLO -> {
                val remoteId = frame.payload.toString(Charsets.US_ASCII)
                if (!validPeerId(remoteId) || remoteId >= localId) return
                val peer = PeerRecord(remoteId, handle, session)
                if (!rememberDiscovered(peer)) return
                if (listenersStarted.add(remoteId)) {
                    log("Listener role selected for " + remoteId.take(8))
                    startListener(peer)
                }
            }
            Protocol.PORT -> {
                val peer = discovered.values.firstOrNull { it.handle == handle } ?: return
                if (localId >= peer.id || frame.payload.size != 2) return
                val port = ((frame.payload[0].toInt() and 0xff) shl 8) or
                    (frame.payload[1].toInt() and 0xff)
                if (port !in 1..65535 || !dialersStarted.add(peer.id)) return
                startDialer(peer, port)
            }
            Protocol.REJECT -> log("Peer rejected link negotiation")
        }
    }

    private fun rememberDiscovered(peer: PeerRecord): Boolean {
        if (!registry.discovered(peer.id, setOf("aware-v1"))) return false
        val knownIds = registry.snapshot().mapTo(HashSet()) { it.id }
        discovered.keys.removeIf { it !in knownIds }
        discovered[peer.id] = peer
        return true
    }

    private fun startListener(peer: PeerRecord) {
        executor.execute {
            var server: ServerSocket? = null
            try {
                server = ServerSocket(0)
                server.soTimeout = 30_000
                activeServers[peer.id] = server
                val port = server.localPort
                val passphrase = Protocol.deriveAwarePassphrase(pairingSecret, localId, peer.id)
                val specifier = WifiAwareNetworkSpecifier.Builder(peer.session, peer.handle)
                    .setPskPassphrase(passphrase).setPort(port).build()
                val request = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI_AWARE)
                    .setNetworkSpecifier(specifier).build()
                val callback = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        log("Aware listener network ready for " + peer.id.take(8))
                    }
                    override fun onUnavailable() {
                        log("Aware listener network unavailable")
                        closePeer(peer.id)
                    }
                    override fun onLost(network: Network) {
                        log("Aware listener network lost")
                        closePeer(peer.id)
                    }
                }
                activeCallbacks[peer.id] = callback
                connectivity.requestNetwork(request, callback, 30_000)
                val portBytes = byteArrayOf((port ushr 8).toByte(), port.toByte())
                peer.session.sendMessage(peer.handle, 2, Protocol.frame(Protocol.PORT, portBytes))
                log("Listener awaiting TCP on negotiated port " + port)
                val socket = server.accept()
                socket.soTimeout = 15_000
                authenticate(socket, peer.id, isDialer = false)
                socket.soTimeout = 0
                activateLink(socket, peer.id)
            } catch (error: Exception) {
                if (running) log("Listener failed for " + peer.id.take(8) + ": " + error.message)
                closePeer(peer.id)
            } finally {
                activeServers.remove(peer.id)?.let { try { it.close() } catch (_: Exception) {} }
                unregisterCallback(peer.id)
                listenersStarted.remove(peer.id)
            }
        }
    }

    private fun startDialer(peer: PeerRecord, port: Int) {
        executor.execute {
            try {
                val passphrase = Protocol.deriveAwarePassphrase(pairingSecret, localId, peer.id)
                val specifier = WifiAwareNetworkSpecifier.Builder(peer.session, peer.handle)
                    .setPskPassphrase(passphrase).build()
                val request = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI_AWARE)
                    .setNetworkSpecifier(specifier).build()
                val networkReady = CountDownLatch(1)
                val infoReady = CountDownLatch(1)
                val awareNetwork = AtomicReference<Network?>()
                val peerAddress = AtomicReference<java.net.Inet6Address?>()
                val remotePort = AtomicInteger(port)

                val callback = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        awareNetwork.set(network)
                        networkReady.countDown()
                    }
                    override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                        val info = caps.transportInfo as? WifiAwareNetworkInfo ?: return
                        peerAddress.set(info.peerIpv6Addr)
                        if (info.port in 1..65535) remotePort.set(info.port)
                        infoReady.countDown()
                    }
                    override fun onUnavailable() {
                        networkReady.countDown()
                        infoReady.countDown()
                    }
                    override fun onLost(network: Network) {
                        log("Aware dialer network lost for " + peer.id.take(8))
                        closePeer(peer.id)
                    }
                }
                activeCallbacks[peer.id] = callback
                connectivity.requestNetwork(request, callback, 30_000)
                if (!networkReady.await(30, TimeUnit.SECONDS)) error("Wi-Fi Aware network timeout")
                if (!infoReady.await(30, TimeUnit.SECONDS)) error("Wi-Fi Aware peer address timeout")
                val network = awareNetwork.get() ?: error("No Wi-Fi Aware network")
                val address = peerAddress.get() ?: error("Peer IPv6 address unavailable")
                val socket = network.socketFactory.createSocket(address, remotePort.get())
                socket.soTimeout = 15_000
                authenticate(socket, peer.id, isDialer = true)
                socket.soTimeout = 0
                activateLink(socket, peer.id)
            } catch (error: Exception) {
                if (running) log("Dialer failed for " + peer.id.take(8) + ": " + error.message)
                closePeer(peer.id)
            } finally {
                unregisterCallback(peer.id)
                dialersStarted.remove(peer.id)
            }
        }
    }

    private fun authenticate(socket: Socket, remoteId: String, isDialer: Boolean) {
        val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
        val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
        if (!isDialer) {
            val nonce = ByteArray(32).also { SecureRandom().nextBytes(it) }
            output.writeInt(nonce.size)
            output.write(nonce)
            output.flush()
            val proof = ByteArray(32)
            input.readFully(proof)
            val expected = Protocol.proof(pairingSecret, "client", nonce, localId, remoteId)
            require(MessageDigest.isEqual(proof, expected)) { "Pairing authentication failed" }
            output.write(Protocol.proof(pairingSecret, "server", nonce, localId, remoteId))
            output.flush()
        } else {
            val length = input.readInt()
            require(length == 32) { "Invalid server nonce length" }
            val nonce = ByteArray(length)
            input.readFully(nonce)
            output.write(Protocol.proof(pairingSecret, "client", nonce, localId, remoteId))
            output.flush()
            val proof = ByteArray(32)
            input.readFully(proof)
            val expected = Protocol.proof(pairingSecret, "server", nonce, localId, remoteId)
            require(MessageDigest.isEqual(proof, expected)) { "Server authentication failed" }
        }
    }

    private fun activateLink(socket: Socket, peerId: String) {
        if (!registry.authenticated(peerId, setOf("aware-v1", "mesh-v1"))) {
            socket.close()
            log("Peer registry capacity reached; rejected " + peerId.take(8))
            return
        }
        if (!connected.add(peerId)) { socket.close(); return }
        activeLinks[peerId] = PeerLink(socket)
        mesh.peerConnected(peerId)
        log("AUTHENTICATED DIRECT LINK: " + peerId.take(8))
        readLoop(socket, peerId)
    }

    private fun readLoop(socket: Socket, peerId: String) {
        try {
            val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
            while (running && !socket.isClosed) {
                val length = try { input.readInt() } catch (_: EOFException) { break }
                if (length !in 1..MeshCodec.MAX_FRAME_BYTES) error("Invalid mesh frame length")
                val frame = ByteArray(length)
                input.readFully(frame)
                mesh.receive(peerId, frame)
            }
        } catch (error: Exception) {
            if (running) log("Link read ended for " + peerId.take(8) + ": " + error.message)
        } finally {
            try { socket.close() } catch (_: Exception) {}
            activeLinks.remove(peerId)?.close()
            connected.remove(peerId)
            mesh.peerDisconnected(peerId)
            unregisterCallback(peerId)
        }
    }

    private fun sendToPeer(peerId: String, bytes: ByteArray): Boolean {
        val link = activeLinks[peerId] ?: return false
        return try {
            link.send(bytes)
            true
        } catch (error: Exception) {
            log("Send failed to " + peerId.take(8) + ": " + error.message)
            closePeer(peerId)
            false
        }
    }

    /** destinationId=null broadcasts; a 32-hex ID requests unicast. */
    fun sendText(destinationId: String?, text: String): Boolean {
        if (!running) { log("Cannot send: discovery is stopped"); return false }
        val sent = mesh.sendText(destinationId, text)
        if (!sent) log("No route or direct peers available for message")
        return sent
    }

    fun broadcastText(text: String): Boolean = sendText(null, text)

    fun peerSummary(): String {
        val peers = registry.snapshot()
        val routes = routeTable.snapshot()
        val peerLines = peers.joinToString("\\n") {
            it.id + if (it.authenticated) " · DIRECT / AUTHENTICATED" else " · DISCOVERED"
        }
        val routeLines = routes.joinToString("\\n") {
            it.destinationId + " via " + it.nextHopId + " (" + it.hops + " hops)"
        }
        return buildString {
            append("Peers: ").append(peers.count { it.authenticated })
                .append(" direct / ").append(peers.size).append(" known · Routes: ")
                .append(routes.size)
            if (peerLines.isNotEmpty()) append("\\n").append(peerLines)
            if (routeLines.isNotEmpty()) append("\\nROUTES\\n").append(routeLines)
        }
    }

    private fun closePeer(peerId: String) {
        activeServers.remove(peerId)?.let { try { it.close() } catch (_: Exception) {} }
        activeLinks.remove(peerId)?.close()
        connected.remove(peerId)
        unregisterCallback(peerId)
    }

    private fun unregisterCallback(peerId: String) {
        activeCallbacks.remove(peerId)?.let {
            try { connectivity.unregisterNetworkCallback(it) } catch (_: Exception) {}
        }
    }

    @Synchronized
    fun stop() {
        running = false
        scheduler.shutdownNow()
        activeServers.values.forEach { try { it.close() } catch (_: Exception) {} }
        activeServers.clear()
        activeLinks.values.forEach { it.close() }
        activeLinks.clear()
        connected.clear()
        activeCallbacks.keys.toList().forEach(::unregisterCallback)
        try { pubSession?.close() } catch (_: Exception) {}
        try { subSession?.close() } catch (_: Exception) {}
        try { awareSession?.close() } catch (_: Exception) {}
        pubSession = null
        subSession = null
        awareSession = null
        discovered.clear()
        listenersStarted.clear()
        dialersStarted.clear()
        mesh.reset()
        registry.clear()
        routeTable.clear()
        setStatus("Stopped · radio resources released")
        log("Discovery stopped")
    }

    private fun validPeerId(id: String): Boolean = id.matches(Regex("[0-9a-f]{32}"))

    private fun updateRunningStatus() {
        setStatus("Discovering · node " + localId.take(8) + " · " + peerSummary())
    }

    private fun setStatus(value: String) {
        status = value
        main.post { emit("STATUS: " + value) }
    }

    private fun log(value: String) {
        main.post { emit(value) }
    }
}
