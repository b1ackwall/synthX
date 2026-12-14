package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.db.SxmicSongArtistRow
import com.v1per.synthx.data.db.SxmicSongDetailRow
import com.v1per.synthx.data.db.SxmicSongDetails
import com.v1per.synthx.data.sxmic.SongsChunkWire
import com.v1per.synthx.data.sxmic.SongsEntryWire
import com.v1per.synthx.data.sxmic.SxmicSongId
import com.v1per.synthx.data.sxmic.SxmicSongsLimits
import com.v1per.synthx.data.sxmic.encode

/**
 * Builds the song information of a `songs` request (PROTOCOL.md 7.15): pure, so it is tested with synthetic songs.
 * This is the one file of the sXmic packages that reads a song's title, artists or album (SxmicSourceRulesTest);
 * everything else handles the finished chunks or counts.
 *
 * Every song is sent as stored: missing songs, "Unknown Artist", a duration of 0 and titles taken from file names
 * included. The PC normalises.
 */
internal object SxmicSongsSnapshot {
    private const val REPLACEMENT = '�'
    private const val ONE_BYTE_BELOW = 0x80
    private const val TWO_BYTES_BELOW = 0x800
    private const val THREE_BYTES_BELOW = 0x10000

    /** How many songs [entries] would send: the same filter, so the prompt's count is the count sent. */
    fun count(songs: List<SxmicSongDetailRow>, limits: SxmicSongsLimits): Int =
        offered(songs).count().coerceAtMost(limits.maxEntries)

    /** The IDs of the songs [entries] would send, in its order: what the covers are made for. */
    fun songIds(details: SxmicSongDetails, limits: SxmicSongsLimits): List<String> =
        sent(details.songs, limits).map { it.id }.toList()

    /**
     * One entry per song with a valid song ID, ascending by ID (so the same library gives the same chunks), at most
     * `max_entries`. Strings are cut to `max_string_bytes`; a song's artists are in its stored position order. Its
     * `cover_id` comes from [coverIds] (song ID to cover ID), null for a song without one.
     */
    fun entries(
        details: SxmicSongDetails,
        limits: SxmicSongsLimits,
        coverIds: Map<String, String> = emptyMap(),
    ): List<SongsEntryWire> {
        val artists = details.artists.groupBy { it.songId }
        return sent(details.songs, limits)
            .map { entry(it, artists[it.id].orEmpty(), limits.maxStringBytes, coverIds[it.id]) }
            .toList()
    }

    private fun sent(songs: List<SxmicSongDetailRow>, limits: SxmicSongsLimits): Sequence<SxmicSongDetailRow> =
        offered(songs).sortedBy { it.id }.take(limits.maxEntries)

    /**
     * The chunk bodies, index 0 first, filled as sXmic's `reference.py` `songs_chunks` does: a chunk takes songs until
     * it holds `chunk_entries`, or until the next song would make its body larger than `fill_bytes`, measured with
     * both totals at their largest (the number of songs). A song alone always starts a chunk. Null when one song
     * cannot fit `max_body_bytes` even without its artists.
     */
    fun chunks(entries: List<SongsEntryWire>, limits: SxmicSongsLimits): List<SongsChunkWire>? {
        val total = entries.size
        val overhead = bodyBytes(SongsChunkWire(total, total, emptyList()))
        val fitted = entries.map { fit(it, overhead, limits.maxBodyBytes) ?: return null }
        val parts = mutableListOf<MutableList<SongsEntryWire>>()
        var partBytes = 0
        for ((entry, size) in fitted) {
            val part = parts.lastOrNull()
            // The body of [part] plus this entry: one comma between entries.
            val grown = partBytes + 1 + size
            if (part != null && part.size < limits.chunkEntries && grown <= limits.fillBytes) {
                part += entry
                partBytes = grown
            } else {
                parts += mutableListOf(entry)
                partBytes = overhead + size
            }
        }
        return parts.map { SongsChunkWire(totalChunks = parts.size, totalEntries = total, entries = it) }
    }

    /** The entry and its encoded size, with trailing artists dropped until a chunk of it alone fits [maxBody]. */
    private fun fit(entry: SongsEntryWire, overhead: Int, maxBody: Int): Pair<SongsEntryWire, Int>? {
        var current = entry
        while (true) {
            val size = entryBytes(current)
            if (overhead + size <= maxBody) return current to size
            if (current.artists.isEmpty()) return null
            current = current.copy(artists = current.artists.dropLast(1))
        }
    }

    /** The longest start of [text] that is at most [maxBytes] of UTF-8, cut at a code point; lone surrogates become U+FFFD. */
    fun truncate(text: String, maxBytes: Int): String {
        val out = StringBuilder(minOf(text.length, maxBytes))
        var bytes = 0
        var index = 0
        while (index < text.length) {
            val codePoint = text.codePointAt(index)
            val chars = Character.charCount(codePoint)
            val valid = codePoint !in Character.MIN_SURROGATE.code..Character.MAX_SURROGATE.code
            val size = if (valid) utf8Bytes(codePoint) else utf8Bytes(REPLACEMENT.code)
            if (bytes + size > maxBytes) break
            if (valid) out.appendCodePoint(codePoint) else out.append(REPLACEMENT)
            bytes += size
            index += chars
        }
        return out.toString()
    }

    /** A body's size as it is sent: compact UTF-8 JSON. */
    fun bodyBytes(chunk: SongsChunkWire): Int = encode(SongsChunkWire.serializer(), chunk).size

    private fun entryBytes(entry: SongsEntryWire): Int = encode(SongsEntryWire.serializer(), entry).size

    private fun utf8Bytes(codePoint: Int): Int = when {
        codePoint < ONE_BYTE_BELOW -> 1
        codePoint < TWO_BYTES_BELOW -> 2
        codePoint < THREE_BYTES_BELOW -> 3
        else -> 4
    }

    private fun offered(songs: List<SxmicSongDetailRow>): Sequence<SxmicSongDetailRow> = songs.asSequence()
        .filter { SxmicSongId.isSongId(it.id) }
        .distinctBy { it.id }

    private fun entry(
        row: SxmicSongDetailRow,
        artists: List<SxmicSongArtistRow>,
        maxString: Int,
        coverId: String?,
    ): SongsEntryWire {
        val missing = row.isMissing || row.filePath.startsWith(STALE_PREFIX)
        return SongsEntryWire(
            id = row.id,
            title = truncate(row.title, maxString),
            artists = artists.sortedBy { it.position }.map { truncate(it.name, maxString) },
            album = row.albumTitle?.let { truncate(it, maxString) },
            durationMs = row.duration.coerceAtLeast(0),
            missing = missing,
            missingSince = if (missing) row.missingSince else null,
            coverId = coverId,
        )
    }
}
