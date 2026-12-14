package com.awarelink.core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.UUID

enum class MeshKind(val wire: Int) {
    TEXT(1), ROUTE_ADVERTISEMENT(2), HEARTBEAT(3), HEARTBEAT_ACK(4);
    companion object {
        fun fromWire(value: Int): MeshKind? = values().firstOrNull { it.wire == value }
    }
}

data class MeshEnvelope(
    val kind: MeshKind,
    val messageId: String,
    val originId: String,
    val destinationId: String?,
    val ttl: Int,
    val path: List<String>,
    val payload: ByteArray
)

data class AdvertisedRoute(val destinationId: String, val path: List<String>)
data class RouteAdvertisement(val sequence: Long, val routes: List<AdvertisedRoute>)

/** Strict, bounded binary encoding. Every frame is self-contained and versioned. */
object MeshCodec {
    const val VERSION = 1
    const val MAX_FRAME_BYTES = 60 * 1024
    const val MAX_PAYLOAD_BYTES = 48 * 1024
    const val MAX_PATH_NODES = 16
    const val MAX_ROUTES = 128
    private const val MAGIC = 0x41574D31 // AWM1

    fun encode(envelope: MeshEnvelope): ByteArray {
        require(envelope.messageId.length in 1..64)
        require(validId(envelope.originId))
        require(envelope.destinationId == null || validId(envelope.destinationId))
        require(envelope.ttl in 0..MAX_PATH_NODES)
        require(envelope.path.size in 1..MAX_PATH_NODES)
        require(envelope.path.all(::validId))
        require(envelope.path.first() == envelope.originId)
        require(envelope.path.distinct().size == envelope.path.size)
        require(envelope.payload.size <= MAX_PAYLOAD_BYTES)
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeInt(MAGIC)
            out.writeByte(VERSION)
            out.writeByte(envelope.kind.wire)
            out.writeUTF(envelope.messageId)
            out.writeUTF(envelope.originId)
            out.writeBoolean(envelope.destinationId != null)
            envelope.destinationId?.let(out::writeUTF)
            out.writeByte(envelope.ttl)
            out.writeByte(envelope.path.size)
            envelope.path.forEach(out::writeUTF)
            out.writeInt(envelope.payload.size)
            out.write(envelope.payload)
        }
        return bytes.toByteArray().also { require(it.size <= MAX_FRAME_BYTES) }
    }

    fun decode(bytes: ByteArray): MeshEnvelope? {
        return try {
            if (bytes.isEmpty() || bytes.size > MAX_FRAME_BYTES) return null
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                if (input.readInt() != MAGIC || input.readUnsignedByte() != VERSION) return null
                val kind = MeshKind.fromWire(input.readUnsignedByte()) ?: return null
                val messageId = input.readUTF()
                val origin = input.readUTF()
                if (!validId(origin) || messageId.length !in 1..64) return null
                val destination = if (input.readBoolean()) input.readUTF() else null
                if (destination != null && !validId(destination)) return null
                val ttl = input.readUnsignedByte()
                val pathCount = input.readUnsignedByte()
                if (ttl > MAX_PATH_NODES || pathCount !in 1..MAX_PATH_NODES) return null
                val path = List(pathCount) { input.readUTF() }
                if (path.any { !validId(it) } || path.first() != origin || path.distinct().size != path.size) return null
                val length = input.readInt()
                if (length !in 0..MAX_PAYLOAD_BYTES || length > input.available()) return null
                val payload = ByteArray(length)
                input.readFully(payload)
                if (input.available() != 0) return null
                MeshEnvelope(kind, messageId, origin, destination, ttl, path, payload)
            }
        } catch (_: Exception) {
            null
        }
    }

    fun encodeRoutes(advertisement: RouteAdvertisement): ByteArray {
        require(advertisement.sequence >= 0)
        require(advertisement.routes.size <= MAX_ROUTES)
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeLong(advertisement.sequence)
            out.writeShort(advertisement.routes.size)
            advertisement.routes.forEach { route ->
                require(validId(route.destinationId))
                require(route.path.size in 1..MAX_PATH_NODES)
                require(route.path.all(::validId))
                require(route.path.distinct().size == route.path.size)
                out.writeUTF(route.destinationId)
                out.writeByte(route.path.size)
                route.path.forEach(out::writeUTF)
            }
        }
        return bytes.toByteArray().also { require(it.size <= MAX_PAYLOAD_BYTES) }
    }

    fun decodeRoutes(bytes: ByteArray): RouteAdvertisement? {
        return try {
            if (bytes.size > MAX_PAYLOAD_BYTES) return null
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                val sequence = input.readLong()
                val count = input.readUnsignedShort()
                if (sequence < 0 || count > MAX_ROUTES) return null
                val routes = ArrayList<AdvertisedRoute>(count)
                repeat(count) {
                    val destination = input.readUTF()
                    val pathCount = input.readUnsignedByte()
                    if (!validId(destination) || pathCount !in 1..MAX_PATH_NODES) return null
                    val path = List(pathCount) { input.readUTF() }
                    if (path.any { !validId(it) } || path.distinct().size != path.size) return null
                    routes += AdvertisedRoute(destination, path)
                }
                if (input.available() != 0) return null
                RouteAdvertisement(sequence, routes)
            }
        } catch (_: Exception) {
            null
        }
    }

    fun newMessageId(): String = UUID.randomUUID().toString()
    private fun validId(value: String): Boolean = value.matches(Regex("[0-9a-f]{32}"))
}
