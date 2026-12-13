package com.bitchat.android.nearbyfile

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.text.Normalizer
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** BitChat's private file protocol v1. All integers and UUID fields use network byte order. */
internal object NearbyFileProtocol {
    const val LABEL = "Nearby file"
    const val PAYLOAD = "payload.bin"
    const val MAX_BYTES = 4L shl 30
    private const val RECORD = 256 * 1024
    private val magic = byteArrayOf(0x42, 0x43, 0x4e, 0x46, 1)
    private val rng = SecureRandom()
    private val hex64 = Regex("[a-f0-9]{64}")
    private val domain = "bitchat.nearby-file.envelope.v1".toByteArray()

    fun randomKey() = ByteArray(32).also(rng::nextBytes)
    fun newSecret() = randomKey().joinToString("") { "%02x".format(it) }

    fun encryptedSize(bytes: Long): Long {
        require(bytes in 0..MAX_BYTES)
        return 45 + bytes + 16 * maxOf(1, (bytes + RECORD - 1) / RECORD)
    }

    fun safeName(name: String): Boolean {
        val n = Normalizer.normalize(name, Normalizer.Form.NFKC)
        return name.toByteArray().size in 1..255 && n.isNotEmpty() &&
            !n.startsWith('.') && !n.endsWith('.') && n.trim() == n &&
            n.none { it in "/\\:⁄∕∖⧵⧸" } &&
            name.codePoints().noneMatch { cp ->
                Character.isIdentifierIgnorable(cp) || Character.isISOControl(cp) ||
                    Character.getType(cp) in listOf(Character.FORMAT.toInt(), Character.LINE_SEPARATOR.toInt(), Character.PARAGRAPH_SEPARATOR.toInt()) ||
                    cp in 0xfe00..0xfe0f || cp in 0xe0000..0xe0fff || cp in 0x115f..0x1160 ||
                    cp in 0x17b4..0x17b5 || cp in 0x180b..0x180f || cp == 0x034f ||
                    cp == 0x3164 || cp == 0xffa0 || cp in 0xfff0..0xfff8
            }
    }

    enum class Kind(val code: Int) { OFFER(1), ACCEPTED(2), CANCEL(3), RECEIVED(4) }

    class Offer(val swarm: String, val secret: String, val key: ByteArray, val bytes: Long, val name: String) {
        init {
            require(hex64.matches(swarm) && hex64.matches(secret) && key.size == 32)
            require(bytes in 0..MAX_BYTES && safeName(name))
        }
    }

    class Control(val kind: Kind, val id: UUID, val offer: Offer? = null) {
        fun encode(): ByteArray {
            require((kind == Kind.OFFER) == (offer != null))
            val name = offer?.name?.toByteArray() ?: byteArrayOf()
            val b = ByteBuffer.allocate(18 + if (offer == null) 0 else 169 + name.size)
            b.put(1).put(kind.code.toByte()).putLong(id.mostSignificantBits).putLong(id.leastSignificantBits)
            offer?.let { b.put(it.swarm.toByteArray()).put(it.secret.toByteArray()).put(it.key).putLong(it.bytes).put(name.size.toByte()).put(name) }
            return b.array()
        }
    }

    fun decode(data: ByteArray): Control? {
        if (data.size !in 18..442 || data[0].toInt() != 1) return null
        val kind = Kind.entries.find { it.code == data[1].toInt() } ?: return null
        val b = ByteBuffer.wrap(data).apply { position(2) }
        val id = UUID(b.long, b.long)
        if (kind != Kind.OFFER) return if (!b.hasRemaining()) Control(kind, id) else null
        if (b.remaining() <= 169) return null
        fun take(count: Int) = ByteArray(count).also { b.get(it) }
        val swarm = take(64).decodeToString()
        val secret = take(64).decodeToString()
        val key = take(32)
        val bytes = b.long
        if ((b.get().toInt() and 255) != b.remaining()) return null
        return try {
            val name = take(b.remaining()).decodeToString(throwOnInvalidSequence = true)
            Control(kind, id, Offer(swarm, secret, key, bytes, name))
        } catch (_: IllegalArgumentException) { null }
          catch (_: java.nio.charset.CharacterCodingException) { null }
    }

    /** Stream to a private staging file. The caller exposes output only after all tags and EOF verify. */
    fun transform(input: InputStream, output: OutputStream, key: ByteArray, bytes: Long, encrypt: Boolean,
                  checkActive: () -> Unit = {}) {
        require(key.size == 32)
        encryptedSize(bytes)
        val source = DataInputStream(input)
        val dest = DataOutputStream(output)
        val header = ByteBuffer.allocate(45)
        if (encrypt) {
            header.put(magic).putLong(bytes).put(randomKey())
            dest.write(header.array())
        } else {
            source.readFully(header.array())
            require(magic.all { header.get() == it } && header.long == bytes)
        }
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(header.array(), "HmacSHA256"))
        val prk = mac.doFinal(key)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        mac.update(domain)
        val recordKey = SecretKeySpec(mac.doFinal(byteArrayOf(1)), "AES")
        var remaining = bytes
        var index = 0
        do {
            checkActive()
            val n = minOf(RECORD.toLong(), remaining).toInt()
            val record = ByteArray(if (encrypt) n else n + 16)
            source.readFully(record)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            val nonce = ByteBuffer.allocate(12).putLong(0).putInt(index++).array()
            cipher.init(if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE, recordKey, GCMParameterSpec(128, nonce))
            dest.write(cipher.doFinal(record))
            remaining -= n
        } while (remaining > 0)
        require(source.read() == -1)
        dest.flush()
    }
}
