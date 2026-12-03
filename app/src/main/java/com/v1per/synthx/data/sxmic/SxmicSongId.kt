package com.v1per.synthx.data.sxmic

import java.security.MessageDigest

/**
 * The song ID (PROTOCOL.md Appendix A), the same value synthX's scanner stores (HashUtils.computeSongId): with S
 * the file size and C = 64 KiB, SHA-256 over the first min(C, S) bytes, then the last C bytes only if S > 2C,
 * then S as an 8-byte big-endian integer; written as 64 lowercase hex characters. S = 0 has no ID.
 *
 * This object is also the one place where an ID's text form and its 32 raw bytes (as a vector message carries
 * them) are converted.
 */
object SxmicSongId {
    const val CHUNK_BYTES = 65_536
    const val ID_BYTES = 32
    const val HEX_CHARS = ID_BYTES * 2
    private const val HEX_DIGITS = "0123456789abcdef"
    private const val SIZE_BYTES = 8

    /** The ID of [bytes], or null when it is empty. */
    fun of(bytes: ByteArray): String? = SxmicSongIdBuilder(bytes.size.toLong()).apply { update(bytes) }.finish()

    /** True for 64 lowercase hex characters. */
    fun isSongId(text: String): Boolean = text.length == HEX_CHARS && text.all { it in HEX_DIGITS }

    /** Lowercase hex of [bytes]. */
    fun toHex(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): String {
        val chars = CharArray(length * 2)
        for (i in 0 until length) {
            val value = bytes[offset + i].toInt() and BYTE_MASK
            chars[i * 2] = HEX_DIGITS[value ushr NIBBLE_BITS]
            chars[i * 2 + 1] = HEX_DIGITS[value and NIBBLE_MASK]
        }
        return String(chars)
    }

    /** The 32 bytes of a song ID's text form, or null when [text] is not one. */
    fun toBytes(text: String): ByteArray? {
        if (!isSongId(text)) return null
        return ByteArray(ID_BYTES) { i ->
            ((HEX_DIGITS.indexOf(text[i * 2]) shl NIBBLE_BITS) or HEX_DIGITS.indexOf(text[i * 2 + 1])).toByte()
        }
    }

    internal fun sizeBytes(size: Long): ByteArray =
        ByteArray(SIZE_BYTES) { i -> (size ushr ((SIZE_BYTES - 1 - i) * Byte.SIZE_BITS)).toByte() }

    private const val BYTE_MASK = 0xff
    private const val NIBBLE_MASK = 0x0f
    private const val NIBBLE_BITS = 4
}

/**
 * Computes a song ID while the file streams past once (the upload reads each file a single time): it keeps the
 * first 64 KiB and a ring buffer of the last 64 KiB, and counts the bytes. [finish] gives the ID only when exactly
 * [size] bytes arrived.
 */
class SxmicSongIdBuilder(private val size: Long) {
    private val head = ByteArray(minOf(SxmicSongId.CHUNK_BYTES.toLong(), maxOf(size, 0L)).toInt())
    private val ring: ByteArray? = if (size > 2L * SxmicSongId.CHUNK_BYTES) ByteArray(SxmicSongId.CHUNK_BYTES) else null
    private var ringPosition = 0

    /** Bytes seen so far. */
    var count: Long = 0
        private set

    fun update(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset) {
        if (length <= 0) return
        if (count < head.size) {
            val take = minOf(length.toLong(), head.size - count).toInt()
            System.arraycopy(bytes, offset, head, count.toInt(), take)
        }
        ring?.let { appendToRing(it, bytes, offset, length) }
        count += length
    }

    private fun appendToRing(ring: ByteArray, bytes: ByteArray, offset: Int, length: Int) {
        // Only the last ring.size bytes of this block can survive in the ring.
        val skip = maxOf(0, length - ring.size)
        var from = offset + skip
        var left = length - skip
        while (left > 0) {
            val take = minOf(left, ring.size - ringPosition)
            System.arraycopy(bytes, from, ring, ringPosition, take)
            ringPosition = (ringPosition + take) % ring.size
            from += take
            left -= take
        }
    }

    /** The ID, or null when the size is 0 or the byte count differs from the expected size. */
    fun finish(): String? {
        if (size <= 0 || count != size) return null
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(head)
        ring?.let {
            // Oldest byte first: the ring's write position is where the oldest byte sits.
            digest.update(it, ringPosition, it.size - ringPosition)
            digest.update(it, 0, ringPosition)
        }
        digest.update(SxmicSongId.sizeBytes(size))
        return SxmicSongId.toHex(digest.digest())
    }
}
