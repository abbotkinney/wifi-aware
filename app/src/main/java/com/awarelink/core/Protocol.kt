package com.awarelink.core

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Small discovery-control frames used before the Wi-Fi Aware data path exists. */
object Protocol {
    const val SERVICE = "com.awarelink.peer.v1"
    const val VERSION: Byte = 1
    const val HELLO: Byte = 1
    const val PORT: Byte = 2
    const val REJECT: Byte = 3
    private val MAGIC = byteArrayOf(0x41, 0x57, 0x4C, 0x31) // AWL1
    const val MAX_FRAME = 224

    data class Frame(val type: Byte, val payload: ByteArray)

    fun frame(type: Byte, payload: ByteArray = byteArrayOf()): ByteArray {
        require(payload.size <= 220)
        return ByteBuffer.allocate(8 + payload.size).order(ByteOrder.BIG_ENDIAN)
            .put(MAGIC).put(VERSION).put(type).putShort(payload.size.toShort()).put(payload).array()
    }

    fun parse(bytes: ByteArray): Frame? {
        if (bytes.size < 8 || bytes.size > MAX_FRAME) return null
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val magic = ByteArray(4)
        buffer.get(magic)
        if (!magic.contentEquals(MAGIC) || buffer.get() != VERSION) return null
        val type = buffer.get()
        val length = buffer.short.toInt() and 0xffff
        if (length != buffer.remaining()) return null
        val payload = ByteArray(length)
        buffer.get(payload)
        return Frame(type, payload)
    }

    fun peerId(seed: String): String = MessageDigest.getInstance("SHA-256")
        .digest(seed.toByteArray(Charsets.UTF_8))
        .take(16)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    fun deriveAwarePassphrase(secret: String, idA: String, idB: String): String {
        val ids = listOf(idA, idB).sorted().joinToString("|")
        return hmac(secret.toByteArray(), "aware-link-psk|".toByteArray() + ids.toByteArray())
            .take(16).joinToString("") { "%02x".format(it) }
    }

    fun proof(secret: String, label: String, nonce: ByteArray, idA: String, idB: String): ByteArray {
        val ids = listOf(idA, idB).sorted().joinToString("|")
        return hmac(secret.toByteArray(), label.toByteArray() + "|".toByteArray() + ids.toByteArray() +
            "|".toByteArray() + nonce)
    }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }
}
