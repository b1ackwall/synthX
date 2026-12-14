package com.v1per.synthx.data.sxmic

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// The JSON of PROTOCOL.md section 7.15, field for field: the phone's song information, sent only for a `songs`
// request the user accepted.

/**
 * One song of the song information (section 7.15). Exactly these eight fields, in the spec's order, and no defaults,
 * so `album`, `missing_since` and `cover_id` are written as null and `artists` as `[]`. Of the art only [coverId]
 * goes in an entry: the SHA-256 of the song's thumbnail, sent once per distinct cover after the chunks. Never a
 * path, file name, URI, the full-size art or a colour.
 */
@Serializable
internal data class SongsEntryWire(
    val id: String,
    val title: String,
    val artists: List<String>,
    val album: String?,
    @SerialName("duration_ms") val durationMs: Long,
    val missing: Boolean,
    @SerialName("missing_since") val missingSince: Long?,
    @SerialName("cover_id") val coverId: String?,
)

/** `PUT .../requests/{request}/songs/{index}` body (section 7.15), fields in the spec's order. */
@Serializable
internal data class SongsChunkWire(
    @SerialName("total_chunks") val totalChunks: Int,
    @SerialName("total_entries") val totalEntries: Int,
    val entries: List<SongsEntryWire>,
)

@Serializable
internal data class SongsChunkAnswer(
    val duplicate: Boolean = false,
    @SerialName("received_chunks") val receivedChunks: Int = 0,
    @SerialName("received_entries") val receivedEntries: Int = 0,
    @SerialName("total_chunks") val totalChunks: Int = 0,
    @SerialName("total_entries") val totalEntries: Int = 0,
)

/** `POST .../requests/{request}/songs/complete` body: the number of songs sent in all. */
@Serializable
internal data class SongsCompleteBody(val entries: Int)

/** The completion answer: the snapshot the PC stored. Counts only. */
@Serializable
internal data class SongsCompleteAnswer(
    val state: String = "",
    val entries: Int = 0,
    val missing: Int = 0,
    val covers: Int = 0,
)

/** `PUT .../requests/{request}/covers/{cover}` answer (section 7.15). Counts only. */
@Serializable
internal data class SongsCoverAnswer(
    val duplicate: Boolean = false,
    @SerialName("received_covers") val receivedCovers: Int = 0,
    @SerialName("referenced_covers") val referencedCovers: Int = 0,
)

/**
 * A `songs` request's limits, read from its `params` (section 7.3). A parameter the PC leaves out takes the spec's
 * value; each is clamped to what the protocol and this phone's HTTP client allow. [maxCoverBytes] is the exception:
 * a PC that names none takes no covers, so it stays null and every `cover_id` is null.
 */
data class SxmicSongsLimits(
    val chunkEntries: Int,
    val maxEntries: Int,
    val maxBodyBytes: Int,
    val fillBytes: Int,
    val maxStringBytes: Int,
    val maxCoverBytes: Int? = null,
    val coverPx: Int = COVER_PX,
) {
    companion object {
        const val CHUNK_ENTRIES = 100
        const val MAX_ENTRIES = 100_000
        const val MAX_BODY_BYTES = 16_384
        const val FILL_BYTES = 15_000
        const val MAX_STRING_BYTES = 512
        const val COVER_PX = 160

        /** synthX's stored art is at most 1000 px, so a larger `cover_px` gains nothing. */
        const val MAX_COVER_PX = 1_000

        /** The spec's values, for a request whose params name none. */
        val DEFAULT = of(null, null, null, null, null)

        /** [of] plus the covers: a null [maxCoverBytes] means no covers. */
        fun of(
            chunkEntries: Int?,
            maxEntries: Int?,
            maxBodyBytes: Int?,
            fillBytes: Int?,
            maxString: Int?,
            maxCoverBytes: Int?,
            coverPx: Int?,
        ): SxmicSongsLimits = of(chunkEntries, maxEntries, maxBodyBytes, fillBytes, maxString).copy(
            // The HTTP client refuses a body over its own limit before sending it.
            maxCoverBytes = maxCoverBytes?.coerceIn(1, SxmicHttpClient.MAX_BODY_BYTES),
            coverPx = (coverPx ?: COVER_PX).coerceIn(1, MAX_COVER_PX),
        )

        fun of(
            chunkEntries: Int?,
            maxEntries: Int?,
            maxBodyBytes: Int?,
            fillBytes: Int?,
            maxString: Int?,
        ): SxmicSongsLimits {
            // The HTTP client refuses a body over its own limit before sending it.
            val body = (maxBodyBytes ?: MAX_BODY_BYTES).coerceIn(
                1,
                minOf(MAX_BODY_BYTES, SxmicHttpClient.MAX_BODY_BYTES),
            )
            return SxmicSongsLimits(
                chunkEntries = (chunkEntries ?: CHUNK_ENTRIES).coerceIn(1, CHUNK_ENTRIES),
                maxEntries = (maxEntries ?: MAX_ENTRIES).coerceIn(1, MAX_ENTRIES),
                maxBodyBytes = body,
                fillBytes = (fillBytes ?: FILL_BYTES).coerceIn(1, body),
                maxStringBytes = (maxString ?: MAX_STRING_BYTES).coerceAtLeast(1),
            )
        }
    }
}

internal fun RequestParamsWire.toSongsLimits(): SxmicSongsLimits =
    SxmicSongsLimits.of(chunkEntries, maxEntries, maxBodyBytes, fillBytes, maxStringBytes, maxCoverBytes, coverPx)

/** A finished song information send (section 7.15). Counts only. */
data class SxmicSongsSummary(val entries: Int, val missing: Int, val covers: Int = 0)
