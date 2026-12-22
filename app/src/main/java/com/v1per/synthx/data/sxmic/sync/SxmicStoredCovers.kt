package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.sxmic.SxmicSongId
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** One cover as it leaves the phone: the SHA-256 of [jpeg] as [id], and the stored art's exact bytes. */
internal class SxmicCover(val id: String, val jpeg: ByteArray)

/** Reads a song's stored art. Faked in the sender tests. */
internal fun interface SxmicCoverReader {
    /** The song's cover, or null when its art is absent, unreadable, larger than [maxBytes] or not a JPEG. */
    fun read(songId: String, maxBytes: Int): SxmicCover?
}

/**
 * [SxmicCoverReader] over synthX's stored art: `art_<song ID>.jpg` in [artDir], found by the song ID alone and sent
 * as it is (PROTOCOL.md 7.5, "Covers"): never decoded, scaled or re-encoded. Only these bytes and their hash leave
 * the phone: never a path, a file name or a URI.
 */
internal class SxmicStoredCovers(private val artDir: File) :
    SxmicCoverReader,
    SxmicArtStamps {
    /** Each song's stored art with its size and modification time: one folder listing, no file opened. */
    override fun stamps(): Map<String, String> {
        val stamps = HashMap<String, String>()
        for (file in artDir.listFiles().orEmpty()) {
            val name = file.name
            if (!name.startsWith(ART_PREFIX) || !name.endsWith(ART_SUFFIX)) continue
            val songId = name.substring(ART_PREFIX.length, name.length - ART_SUFFIX.length)
            if (SxmicSongId.isSongId(songId)) stamps[songId] = "${file.length()}:${file.lastModified()}"
        }
        return stamps
    }

    override fun read(songId: String, maxBytes: Int): SxmicCover? {
        if (!SxmicSongId.isSongId(songId)) return null
        val file = File(artDir, "$ART_PREFIX$songId$ART_SUFFIX")
        val bytes = try {
            if (file.isFile && file.length() in 1..maxBytes) file.readBytes() else null
        } catch (_: IOException) {
            null
        }
        return coverOf(bytes, maxBytes)
    }

    companion object {
        /** synthX's art folder in the app's files, holding `art_<song ID>.jpg` (FolderScanner). */
        const val ART_DIR = "art"
        const val ART_PREFIX = "art_"
        const val ART_SUFFIX = ".jpg"

        /** The PC's only check of a cover (PROTOCOL.md 7.5): at least 125 bytes, FF D8 FF first, FF D9 last. */
        const val MIN_COVER_BYTES = 125
        private const val HEX_DIGITS = "0123456789abcdef"
        private const val BYTE_MASK = 0xFF
        private const val NIBBLE_BITS = 4
        private const val NIBBLE_MASK = 0x0F

        /**
         * The phone's rule (`test-vectors.json`, `covers`, `phone_rule`): the art as it is, or null when there is
         * none, it is larger than [maxBytes], or it would fail the PC's check. The size is checked again after the
         * read, since the file may have changed in between.
         */
        fun coverOf(art: ByteArray?, maxBytes: Int): SxmicCover? =
            art?.takeIf { it.size <= maxBytes && isJpeg(it) }?.let { SxmicCover(sha256Hex(it), it) }

        fun isJpeg(bytes: ByteArray): Boolean = bytes.size >= MIN_COVER_BYTES &&
            bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte() &&
            bytes[bytes.size - 2] == 0xFF.toByte() && bytes[bytes.size - 1] == 0xD9.toByte()

        /** A cover's ID: the SHA-256 of its bytes, lowercase hex. */
        fun sha256Hex(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))

        fun hex(bytes: ByteArray): String {
            val out = StringBuilder(bytes.size * 2)
            for (byte in bytes) {
                val value = byte.toInt() and BYTE_MASK
                out.append(HEX_DIGITS[value shr NIBBLE_BITS]).append(HEX_DIGITS[value and NIBBLE_MASK])
            }
            return out.toString()
        }
    }
}
