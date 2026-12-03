package com.v1per.synthx.data.sxmic

import java.security.MessageDigest

/** A checked vector message: its song IDs with their rows, exactly as received. */
class SxmicVectorBatch(
    /** The message's name in the acknowledgement: its last 32 bytes as lowercase hex (section 7.10). */
    val checksumHex: String,
    /** The vector version (the message's `method`), stored with every row. */
    val version: String,
    /** Song IDs in the message's (ascending) order. */
    val ids: List<String>,
    /** Row i belongs to ids[i]: dim float32 values, little-endian, the received bytes unchanged. */
    val rows: List<ByteArray>,
) {
    val size: Int get() = ids.size
}

/**
 * Decodes and checks a vector message (PROTOCOL.md section 8) in the spec's exact order; any failure rejects the
 * whole message, nothing of it is kept. Plain JVM, so every check is unit-tested against sXmic's vectors.
 */
object SxmicVectorMessage {
    private const val HEADER_BYTES = 20
    private const val MAX_STRING_BYTES = 255
    private const val CHECKSUM_BYTES = 32

    /** What the PC sends (section 8) and the phone accepts. */
    data class Expected(
        val modelId: String = MODEL_ID,
        val modelRevision: String = MODEL_REVISION,
        val method: String = VECTOR_VERSION,
        val dim: Int = DIM,
    )

    const val VECTOR_VERSION = "mulan-l10-ms-v1"
    const val MODEL_ID = "OpenMuQ/MuQ-MuLan-large"
    const val MODEL_REVISION = "2e01c796b71dca71b45251384c04cd7b237c9020"
    const val DIM = 2048
    const val FLOAT32_BYTES = 4

    /** The bytes of one stored row: 2048 float32 values. */
    const val ROW_BYTES = DIM * FLOAT32_BYTES

    /** The checks, in the order they run. */
    enum class Rejection {
        TOO_SHORT,
        BAD_MAGIC,
        BAD_FORMAT_VERSION,
        BAD_CHECKSUM,
        BAD_LENGTH,
        BAD_ELEMENT_TYPE,
        UNKNOWN_FLAGS,
        IDS_NOT_ASCENDING,
        NOT_FINITE,
        WRONG_MODEL,
    }

    sealed interface Result {
        data class Accepted(val batch: SxmicVectorBatch) : Result

        data class Rejected(val reason: Rejection) : Result
    }

    /** The largest message the phone reads: 16 vectors of 2048 float32 plus the largest header and the checksum. */
    const val MAX_MESSAGE_BYTES: Int =
        HEADER_BYTES + 3 * (2 + MAX_STRING_BYTES) +
            SxmicSyncLimits.VECTORS_PER_MESSAGE * (SxmicSongId.ID_BYTES + ROW_BYTES) + CHECKSUM_BYTES

    fun decode(bytes: ByteArray, expected: Expected = Expected()): Result {
        if (bytes.size < MIN_BYTES) return Result.Rejected(Rejection.TOO_SHORT)
        if (!MAGIC.indices.all { bytes[it] == MAGIC[it] }) return Result.Rejected(Rejection.BAD_MAGIC)
        if (u16(bytes, FORMAT_OFFSET) != FORMAT_VERSION) return Result.Rejected(Rejection.BAD_FORMAT_VERSION)
        val bodyEnd = bytes.size - CHECKSUM_BYTES
        val digest = MessageDigest.getInstance("SHA-256").apply { update(bytes, 0, bodyEnd) }.digest()
        if (!MessageDigest.isEqual(digest, bytes.copyOfRange(bodyEnd, bytes.size))) {
            return Result.Rejected(Rejection.BAD_CHECKSUM)
        }
        val header = readHeader(bytes, bodyEnd) ?: return Result.Rejected(Rejection.BAD_LENGTH)
        // An element type of no known size cannot give an expected length, so it fails here, as the next check would.
        val elementBytes = ELEMENT_SIZES[header.elementType] ?: return Result.Rejected(Rejection.BAD_ELEMENT_TYPE)
        val implied = header.idsOffset.toLong() + header.count * SxmicSongId.ID_BYTES +
            header.count * header.dim * elementBytes + CHECKSUM_BYTES
        if (header.dim < 1 || implied != bytes.size.toLong()) return Result.Rejected(Rejection.BAD_LENGTH)
        if (header.elementType != ELEMENT_FLOAT32) return Result.Rejected(Rejection.BAD_ELEMENT_TYPE)
        if (header.flags and KNOWN_FLAGS.inv() != 0) return Result.Rejected(Rejection.UNKNOWN_FLAGS)
        val count = header.count.toInt()
        val dim = header.dim.toInt()
        if (!idsAscending(bytes, header.idsOffset, count)) return Result.Rejected(Rejection.IDS_NOT_ASCENDING)
        val matrixOffset = header.idsOffset + count * SxmicSongId.ID_BYTES
        if (!allFinite(bytes, matrixOffset, count * dim)) return Result.Rejected(Rejection.NOT_FINITE)
        val sameModel = header.modelId == expected.modelId && header.modelRevision == expected.modelRevision &&
            header.method == expected.method && header.dim == expected.dim.toLong() && header.flags == FLAG_UNIT_LENGTH
        if (!sameModel) return Result.Rejected(Rejection.WRONG_MODEL)
        val rowBytes = dim * FLOAT32_BYTES
        return Result.Accepted(
            SxmicVectorBatch(
                checksumHex = SxmicSongId.toHex(bytes, bodyEnd, CHECKSUM_BYTES),
                version = header.method,
                ids = List(count) {
                    SxmicSongId.toHex(bytes, header.idsOffset + it * SxmicSongId.ID_BYTES, SxmicSongId.ID_BYTES)
                },
                rows = List(count) {
                    bytes.copyOfRange(matrixOffset + it * rowBytes, matrixOffset + (it + 1) * rowBytes)
                },
            ),
        )
    }

    /** The header fields, for tests and for [decode]; null when the strings run past the body. */
    internal data class Header(
        val elementType: Int,
        val flags: Int,
        val dim: Long,
        val count: Long,
        val modelId: String,
        val modelRevision: String,
        val method: String,
        val idsOffset: Int,
    )

    internal fun readHeader(bytes: ByteArray, bodyEnd: Int = bytes.size - CHECKSUM_BYTES): Header? {
        var offset = HEADER_BYTES
        val strings = ArrayList<String>(3)
        repeat(3) {
            if (offset + 2 > bodyEnd) return null
            val length = u16(bytes, offset)
            if (length !in 1..MAX_STRING_BYTES || offset + 2 + length > bodyEnd) return null
            strings += String(bytes, offset + 2, length, Charsets.UTF_8)
            offset += 2 + length
        }
        return Header(
            elementType = bytes[ELEMENT_OFFSET].toInt() and BYTE_MASK,
            flags = bytes[FLAGS_OFFSET].toInt() and BYTE_MASK,
            dim = u32(bytes, DIM_OFFSET),
            count = u32(bytes, COUNT_OFFSET),
            modelId = strings[0],
            modelRevision = strings[1],
            method = strings[2],
            idsOffset = offset,
        )
    }

    private fun idsAscending(bytes: ByteArray, offset: Int, count: Int): Boolean {
        for (i in 1 until count) {
            val previous = offset + (i - 1) * SxmicSongId.ID_BYTES
            val current = previous + SxmicSongId.ID_BYTES
            if (compareUnsigned(bytes, previous, current) >= 0) return false
        }
        return true
    }

    private fun compareUnsigned(bytes: ByteArray, a: Int, b: Int): Int {
        for (i in 0 until SxmicSongId.ID_BYTES) {
            val difference = (bytes[a + i].toInt() and BYTE_MASK) - (bytes[b + i].toInt() and BYTE_MASK)
            if (difference != 0) return difference
        }
        return 0
    }

    /** NaN and both infinities have every exponent bit set. */
    private fun allFinite(bytes: ByteArray, offset: Int, values: Int): Boolean {
        for (i in 0 until values) {
            if (u32(bytes, offset + i * FLOAT32_BYTES).toInt() and FLOAT32_EXPONENT == FLOAT32_EXPONENT) return false
        }
        return true
    }

    private fun u16(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and BYTE_MASK) or ((bytes[offset + 1].toInt() and BYTE_MASK) shl Byte.SIZE_BITS)

    private fun u32(bytes: ByteArray, offset: Int): Long {
        var value = 0L
        for (i in 3 downTo 0) value = (value shl Byte.SIZE_BITS) or (bytes[offset + i].toLong() and BYTE_MASK.toLong())
        return value
    }

    private val MAGIC = "SXMICVEC".toByteArray(Charsets.US_ASCII)
    private const val FORMAT_OFFSET = 8
    private const val ELEMENT_OFFSET = 10
    private const val FLAGS_OFFSET = 11
    private const val DIM_OFFSET = 12
    private const val COUNT_OFFSET = 16

    /** The fixed header, three one-byte strings and the checksum. */
    private const val MIN_BYTES = 61
    private const val FORMAT_VERSION = 1
    private const val ELEMENT_FLOAT32 = 1
    private const val ELEMENT_FLOAT64 = 2
    private val ELEMENT_SIZES = mapOf(ELEMENT_FLOAT32 to 4, ELEMENT_FLOAT64 to 8)
    private const val FLAG_UNIT_LENGTH = 1
    private const val KNOWN_FLAGS = 0x03
    private const val FLOAT32_EXPONENT = 0x7f800000
    private const val BYTE_MASK = 0xff
}
