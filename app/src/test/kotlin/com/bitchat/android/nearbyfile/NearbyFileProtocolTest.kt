package com.bitchat.android.nearbyfile

import com.bitchat.android.nearbyfile.NearbyFileProtocol as Wire
import com.bitchat.android.nearbyfile.NearbyFileProtocol.Control
import com.bitchat.android.nearbyfile.NearbyFileProtocol.Kind
import com.bitchat.android.nearbyfile.NearbyFileProtocol.Offer
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.UUID

class NearbyFileProtocolTest {
    private val id = UUID.fromString("11223344-5566-7788-99aa-bbccddeeff00")

    @Test
    fun controlsMatchAppleWireFormat() {
        val accepted = "0102112233445566778899aabbccddeeff00".chunked(2)
            .map { it.toInt(16).toByte() }.toByteArray()
        assertArrayEquals(accepted, Control(Kind.ACCEPTED, id).encode())
        assertEquals(id, Wire.decode(accepted)?.id)
        assertNull(Wire.decode(accepted + 0.toByte()))

        val offer = Offer("ab".repeat(32), "cd".repeat(32), ByteArray(32), 42, "résumé.pdf")
        val data = Control(Kind.OFFER, id, offer).encode()
        val decoded = requireNotNull(Wire.decode(data)?.offer)
        assertEquals(offer.swarm, decoded.swarm)
        assertEquals(offer.secret, decoded.secret)
        assertArrayEquals(offer.key, decoded.key)
        assertEquals(offer.bytes, decoded.bytes)
        assertEquals(offer.name, decoded.name)
        for (n in data.indices) assertNull(Wire.decode(data.copyOf(n)))
        assertNull(Wire.decode(data + 0.toByte()))
        assertNull(Wire.decode(data.copyOf().apply { this[lastIndex] = 0xff.toByte() }))
    }

    @Test
    fun envelopeAuthenticatesEmptyAndMultipleRecords() {
        val key = Wire.randomKey()
        for (size in listOf(0, 256 * 1024, 256 * 1024 + 13)) {
            val plain = ByteArray(size) { it.toByte() }
            val encoded = ByteArrayOutputStream()
            Wire.transform(plain.inputStream(), encoded, key, size.toLong(), true)
            val envelope = encoded.toByteArray()
            assertEquals(Wire.encryptedSize(size.toLong()), envelope.size.toLong())
            val output = ByteArrayOutputStream()
            Wire.transform(envelope.inputStream(), output, key, size.toLong(), false)
            assertArrayEquals(plain, output.toByteArray())
            envelope[envelope.lastIndex] = (envelope.last().toInt() xor 1).toByte()
            assertThrows(javax.crypto.AEADBadTagException::class.java) {
                Wire.transform(envelope.inputStream(), ByteArrayOutputStream(), key, size.toLong(), false)
            }
        }
    }

    @Test
    fun rejectsUnsafeSaveNames() {
        for (name in listOf("../file", ".hidden", "full／width", "x\u202E.txt", "x\uFE0F", "file.", " a")) {
            assertFalse(name, Wire.safeName(name))
        }
        assertTrue(Wire.safeName("résumé 2026.pdf"))
    }
}
