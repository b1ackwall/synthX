package com.v1per.synthx.data.sxmic

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// The JSON of PROTOCOL.md section 7.15, field for field: the phone's song information, sent only for a `songs`
// request the user accepted.

/**
 * One song of the song information (section 7.15). Exactly these seven fields, in the spec's order, and no defaults,
 * so `album` and `missing_since` are written as null and `artists` as `[]`. Never a path, file name, art or colour.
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
internal data class SongsCompleteAnswer(val state: String = "", val entries: Int = 0, val missing: Int = 0)

/**
 * A `songs` request's limits, read from its `params` (section 7.3). A parameter the PC leaves out takes the spec's
 * value; each is clamped to what the protocol and this phone's HTTP client allow.
 */
data class SxmicSongsLimits(
    val chunkEntries: Int,
    val maxEntries: Int,
    val maxBodyBytes: Int,
    val fillBytes: Int,
    val maxStringBytes: Int,
) {
    companion object {
        const val CHUNK_ENTRIES = 100
        const val MAX_ENTRIES = 100_000
        const val MAX_BODY_BYTES = 16_384
        const val FILL_BYTES = 15_000
        const val MAX_STRING_BYTES = 512

        /** The spec's values, for a request whose params name none. */
        val DEFAULT = of(null, null, null, null, null)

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
    SxmicSongsLimits.of(chunkEntries, maxEntries, maxBodyBytes, fillBytes, maxStringBytes)

/** A finished song information send (section 7.15). Counts only. */
data class SxmicSongsSummary(val entries: Int, val missing: Int)
