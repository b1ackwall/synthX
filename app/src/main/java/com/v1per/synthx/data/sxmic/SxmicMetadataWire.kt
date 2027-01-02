package com.v1per.synthx.data.sxmic

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

// The JSON of PROTOCOL.md section 7.5, field for field: the phone's library information, sent only for a `metadata`
// request the user accepted (or chose "Always allow for this PC" for).

/**
 * Every field this phone knows for a song of the library information (section 7.5), in the order of the spec's
 * table, without defaults (null when unknown). What is sent is `id` plus only the fields the request lists
 * ([SxmicMetadataLimits.fields]), written by SxmicMetadataSnapshot.wire in this order. Never a path, a file name or
 * a URI: this class is the whole of what a song can say.
 */
@Serializable
internal data class MetadataEntryWire(
    val id: String,
    val title: String,
    val artists: List<String>,
    val album: String?,
    @SerialName("duration_ms") val durationMs: Long,
    val missing: Boolean,
    @SerialName("missing_since") val missingSince: Long?,
    @SerialName("cover_id") val coverId: String?,
    val size: Long?,
    val ext: String?,
    val vector: String?,
    /** The song's imported Spotify plays this phone holds (listen_history rows); 0 when none. */
    @SerialName("spotify_plays") val spotifyPlays: Int?,
    /** The same of the other services, left out of what is sent when 0 ([LEFT_OUT_WHEN_0]). */
    @SerialName("apple_music_plays") val appleMusicPlays: Int? = 0,
    @SerialName("tidal_plays") val tidalPlays: Int? = 0,
)

/** The fields of [MetadataEntryWire] after `id`, by their wire names, in the spec's order: all this phone knows. */
internal val METADATA_FIELDS = listOf(
    "title",
    "artists",
    "album",
    "duration_ms",
    "missing",
    "missing_since",
    "cover_id",
    "size",
    "ext",
    "vector",
    "spotify_plays",
    "apple_music_plays",
    "tidal_plays",
)

/** The fields of which most songs have none: 0 is not sent, and the PC reads a missing one as 0 (section 7.5). */
internal val LEFT_OUT_WHEN_0 = setOf("apple_music_plays", "tidal_plays")

/**
 * `PUT .../requests/{request}/metadata/{index}` body (section 7.5), fields in the spec's order. Each entry is a JSON
 * object because which fields it holds depends on the request's `fields`: `id` plus the listed ones this phone knows.
 */
@Serializable
internal data class MetadataChunkWire(
    @SerialName("total_chunks") val totalChunks: Int,
    @SerialName("total_entries") val totalEntries: Int,
    val entries: List<JsonObject>,
)

/** [neededCovers]: the chunk's covers the PC does not hold yet; null from an sXmic that does not say (send them all). */
@Serializable
internal data class MetadataChunkAnswer(
    val duplicate: Boolean = false,
    @SerialName("received_chunks") val receivedChunks: Int = 0,
    @SerialName("received_entries") val receivedEntries: Int = 0,
    @SerialName("total_chunks") val totalChunks: Int = 0,
    @SerialName("total_entries") val totalEntries: Int = 0,
    @SerialName("needed_covers") val neededCovers: List<String>? = null,
)

/**
 * `POST .../requests/{request}/metadata/complete` body: the number of songs sent in all, the deliveries held and the
 * fingerprint of the library read for this request (section 7.18). What is null is left out.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
internal data class MetadataCompleteBody(
    val entries: Int,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val deliveries: List<DeliveryCountWire>? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("library_fingerprint")
    val libraryFingerprint: LibraryFingerprintWire? = null,
)

/** The completion answer: the snapshot the PC stored. Counts only. */
@Serializable
internal data class MetadataCompleteAnswer(
    val state: String = "",
    val entries: Int = 0,
    val missing: Int = 0,
    val covers: Int = 0,
    val files: Int = 0,
)

/** `PUT .../requests/{request}/covers/{cover}` answer (section 7.5). Counts only. */
@Serializable
internal data class CoverAnswer(
    val duplicate: Boolean = false,
    @SerialName("received_covers") val receivedCovers: Int = 0,
    @SerialName("referenced_covers") val referencedCovers: Int = 0,
)

/** A finished library information send (section 7.5). Counts only. */
data class SxmicMetadataSummary(val entries: Int, val missing: Int, val covers: Int, val files: Int)

/**
 * A `metadata` request's limits and fields, read from its `params` (section 7.5). A parameter the PC leaves out takes
 * the spec's value; each limit is clamped to what the protocol and this phone's HTTP client allow. [fields] are the
 * fields sent after `id`: those the request lists that this phone knows ([METADATA_FIELDS]), in the spec's order; a
 * listed field this phone does not know is ignored. A request without `fields` gets every field this phone knows.
 */
data class SxmicMetadataLimits(
    val chunkEntries: Int,
    val maxEntries: Int,
    val maxBodyBytes: Int,
    val fillBytes: Int,
    val maxStringBytes: Int,
    val maxCoverBytes: Int,
    val fields: List<String> = METADATA_FIELDS,
) {
    companion object {
        const val CHUNK_ENTRIES = 100
        const val MAX_ENTRIES = 100_000
        const val FILL_BYTES = 15_000
        const val MAX_STRING_BYTES = 512

        /** The spec's values, for a request whose params name none. */
        val DEFAULT = of(null, null, null, null, null, null, null)

        fun of(
            chunkEntries: Int?,
            maxEntries: Int?,
            maxBodyBytes: Int?,
            fillBytes: Int?,
            maxString: Int?,
            maxCoverBytes: Int?,
            fields: List<String>?,
        ): SxmicMetadataLimits {
            // The HTTP client refuses a body over its own limits before sending it.
            val body = (maxBodyBytes ?: SxmicHttpClient.MAX_BODY_BYTES).coerceIn(1, SxmicHttpClient.MAX_BODY_BYTES)
            return SxmicMetadataLimits(
                chunkEntries = (chunkEntries ?: CHUNK_ENTRIES).coerceIn(1, CHUNK_ENTRIES),
                maxEntries = (maxEntries ?: MAX_ENTRIES).coerceIn(1, MAX_ENTRIES),
                maxBodyBytes = body,
                fillBytes = (fillBytes ?: FILL_BYTES).coerceIn(1, body),
                maxStringBytes = (maxString ?: MAX_STRING_BYTES).coerceAtLeast(1),
                maxCoverBytes = (maxCoverBytes ?: SxmicHttpClient.MAX_COVER_BYTES)
                    .coerceIn(1, SxmicHttpClient.MAX_COVER_BYTES),
                fields = fields?.let { listed -> METADATA_FIELDS.filter { it in listed } } ?: METADATA_FIELDS,
            )
        }
    }
}

internal fun RequestParamsWire.toMetadataLimits(): SxmicMetadataLimits =
    SxmicMetadataLimits.of(chunkEntries, maxEntries, maxBodyBytes, fillBytes, maxStringBytes, maxCoverBytes, fields)
