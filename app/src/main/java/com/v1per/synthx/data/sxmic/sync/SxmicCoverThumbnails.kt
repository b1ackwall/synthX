package com.v1per.synthx.data.sxmic.sync

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.core.graphics.scale
import com.v1per.synthx.data.sxmic.SxmicSongId
import com.v1per.synthx.data.sxmic.SxmicSongsLimits
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * The covers of one song information send (PROTOCOL.md 7.15, "Covers"): each song's cover ID, and each distinct
 * cover's JPEG bytes in the order the songs first name it. Only these bytes and IDs leave the phone: never a path,
 * a URI or the full-size art.
 */
internal class SxmicCoverSet(val coverIds: Map<String, String>, val covers: Map<String, ByteArray>) {
    companion object {
        val NONE = SxmicCoverSet(emptyMap(), emptyMap())
    }
}

/** Makes the covers of a send. [NONE] when the PC takes no covers, and in tests that do not need them. */
internal fun interface SxmicCoverSource {
    fun covers(songIds: List<String>, limits: SxmicSongsLimits): SxmicCoverSet

    companion object {
        val NONE = SxmicCoverSource { _, _ -> SxmicCoverSet.NONE }
    }
}

/** A decoded image already scaled to the cover size; [jpeg] encodes it, null when encoding fails. */
internal interface SxmicScaledImage : AutoCloseable {
    fun jpeg(quality: Int): ByteArray?
}

/** Decodes and scales an image so its longest edge is at most `maxEdge`; null when it cannot be read. */
internal fun interface SxmicThumbnailCodec {
    fun decode(source: ByteArray, maxEdge: Int): SxmicScaledImage?
}

/**
 * [SxmicCoverSource] over synthX's stored art: `art_<song ID>.jpg` in [artDir], found by the song ID alone. Each
 * thumbnail is scaled to `cover_px` and encoded at quality 80, or 60 when that is over `max_cover_bytes`; a song
 * whose art is missing, unreadable or still too large gets no cover. Identical art is decoded once per send.
 */
internal class SxmicCoverThumbnails(
    private val artDir: File,
    private val codec: SxmicThumbnailCodec = BitmapSxmicThumbnailCodec,
) : SxmicCoverSource {
    override fun covers(songIds: List<String>, limits: SxmicSongsLimits): SxmicCoverSet {
        val maxBytes = limits.maxCoverBytes ?: return SxmicCoverSet.NONE
        val bySource = HashMap<String, String?>()
        val covers = LinkedHashMap<String, ByteArray>()
        val coverIds = HashMap<String, String>()
        for (songId in songIds.filter(SxmicSongId::isSongId)) {
            val source = readArt(File(artDir, "$ART_PREFIX$songId$ART_SUFFIX")) ?: continue
            val key = sha256Hex(source)
            // A failed thumbnail is remembered too (as null), so identical art is never decoded twice.
            val coverId = if (key in bySource) {
                bySource[key]
            } else {
                thumbnail(source, limits.coverPx, maxBytes)
                    ?.let { jpeg -> sha256Hex(jpeg).also { covers.putIfAbsent(it, jpeg) } }
                    .also { bySource[key] = it }
            } ?: continue
            coverIds[songId] = coverId
        }
        return SxmicCoverSet(coverIds, covers)
    }

    /** The first quality whose JPEG fits [maxBytes] and passes the PC's check; null when none does. */
    private fun thumbnail(source: ByteArray, coverPx: Int, maxBytes: Int): ByteArray? =
        codec.decode(source, coverPx)?.use { image ->
            QUALITIES.asSequence()
                .mapNotNull { image.jpeg(it) }
                .firstOrNull { it.size <= maxBytes && isJpeg(it) }
        }

    private fun readArt(file: File): ByteArray? = try {
        if (file.isFile && file.length() in 1..MAX_ART_BYTES) file.readBytes() else null
    } catch (_: IOException) {
        null
    }

    companion object {
        /** synthX's art folder in the app's files, holding `art_<song ID>.jpg` (FolderScanner). */
        const val ART_DIR = "art"
        const val ART_PREFIX = "art_"
        const val ART_SUFFIX = ".jpg"
        val QUALITIES = listOf(80, 60)

        /** synthX's stored art is at most 1000 px at quality 90; anything far larger is not its art. */
        const val MAX_ART_BYTES = 8L * 1024 * 1024

        /** The PC's only check of a cover (PROTOCOL.md 7.15): at least 125 bytes, FF D8 FF first, FF D9 last. */
        const val MIN_COVER_BYTES = 125
        private const val HEX_DIGITS = "0123456789abcdef"
        private const val BYTE_MASK = 0xFF
        private const val NIBBLE_BITS = 4
        private const val NIBBLE_MASK = 0x0F

        fun isJpeg(bytes: ByteArray): Boolean = bytes.size >= MIN_COVER_BYTES &&
            bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte() &&
            bytes[bytes.size - 2] == 0xFF.toByte() && bytes[bytes.size - 1] == 0xD9.toByte()

        /** A cover's ID: the SHA-256 of its bytes, lowercase hex. */
        fun sha256Hex(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val out = StringBuilder(digest.size * 2)
            for (byte in digest) {
                val value = byte.toInt() and BYTE_MASK
                out.append(HEX_DIGITS[value shr NIBBLE_BITS]).append(HEX_DIGITS[value and NIBBLE_MASK])
            }
            return out.toString()
        }

        /** The largest power of two that keeps the longest edge at least [maxEdge] (BitmapFactory's inSampleSize). */
        fun sampleSize(width: Int, height: Int, maxEdge: Int): Int {
            val longest = maxOf(width, height)
            var sample = 1
            while (longest / (sample * 2) >= maxEdge) sample *= 2
            return sample
        }

        /** [width] by [height] scaled so the longest edge is at most [maxEdge], keeping the aspect ratio. */
        fun scaledSize(width: Int, height: Int, maxEdge: Int): Pair<Int, Int> {
            val longest = maxOf(width, height)
            if (longest <= maxEdge) return width to height
            fun scale(edge: Int) = maxOf(1, Math.round(edge.toDouble() * maxEdge / longest).toInt())
            return scale(width) to scale(height)
        }
    }
}

/** [SxmicThumbnailCodec] with Android's BitmapFactory: decode subsampled, scale, then JPEG (no metadata is written). */
internal object BitmapSxmicThumbnailCodec : SxmicThumbnailCodec {
    override fun decode(source: ByteArray, maxEdge: Int): SxmicScaledImage? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(source, 0, source.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = SxmicCoverThumbnails.sampleSize(bounds.outWidth, bounds.outHeight, maxEdge)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeByteArray(source, 0, source.size, options) ?: return null
        val (width, height) = SxmicCoverThumbnails.scaledSize(decoded.width, decoded.height, maxEdge)
        if (width == decoded.width && height == decoded.height) return BitmapImage(decoded)
        val scaled = decoded.scale(width, height)
        if (scaled !== decoded) decoded.recycle()
        return BitmapImage(scaled)
    }

    private class BitmapImage(private val bitmap: Bitmap) : SxmicScaledImage {
        override fun jpeg(quality: Int): ByteArray? {
            val out = ByteArrayOutputStream()
            return if (bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)) out.toByteArray() else null
        }

        override fun close() = bitmap.recycle()
    }
}
