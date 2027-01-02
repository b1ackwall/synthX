package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.db.ServicePlaysRow
import com.v1per.synthx.data.db.SxmicSongArtistRow
import com.v1per.synthx.data.db.SxmicSongDetailRow
import com.v1per.synthx.data.db.SxmicSongDetails
import com.v1per.synthx.data.sxmic.DeliveryCountWire
import com.v1per.synthx.data.sxmic.MetadataChunkWire
import com.v1per.synthx.data.sxmic.LEFT_OUT_WHEN_0
import com.v1per.synthx.data.sxmic.MetadataEntryWire
import com.v1per.synthx.data.sxmic.SxmicJson
import com.v1per.synthx.data.sxmic.SxmicHistoryLimits
import com.v1per.synthx.data.sxmic.SxmicMetadataLimits
import com.v1per.synthx.data.sxmic.SxmicPlayService
import com.v1per.synthx.data.sxmic.SxmicSongId
import com.v1per.synthx.data.sxmic.encode
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.util.Locale

/**
 * One song of a send: its entry before the file fields and the cover are looked up, and the file to look them up
 * in. [fileUri] stays on the phone (it is null for a missing song); only [entry] is ever sent.
 */
internal class SxmicMetadataSong(val entry: MetadataEntryWire, val fileUri: String?)

/**
 * Builds the library information of a `metadata` request (PROTOCOL.md 7.5): pure, so it is tested with synthetic
 * songs. This is the one file of the sXmic packages that reads a song's title, artists or album
 * (SxmicSourceRulesTest); everything else handles the finished entries or counts.
 *
 * Every song row is sent as stored: missing songs, "Unknown Artist", a duration of 0 and titles taken from file names
 * included. The PC normalises.
 */
internal object SxmicMetadataSnapshot {
    /** The file fields and the cover at their longest (PROTOCOL.md 7.5, "Cutting chunks"). */
    const val RESERVED_SIZE = 9_007_199_254_740_991L
    const val RESERVED_EXT = "xxxxxxxx"
    private val RESERVED_COVER = "0".repeat(COVER_ID_CHARS)

    private const val ID = "id"
    private const val SIZE = "size"
    private const val EXT = "ext"

    /** The field that names a song's cover: without it in `fields`, no cover is read or sent. */
    const val COVER_ID = "cover_id"

    private val NO_PLAYS = JsonPrimitive(0)
    private val EXTENSION = Regex("[a-z0-9]{1,8}")
    private val VECTOR = Regex("[A-Za-z0-9._-]{1,32}")
    private const val REPLACEMENT = '�'
    private const val ONE_BYTE_BELOW = 0x80
    private const val TWO_BYTES_BELOW = 0x800
    private const val THREE_BYTES_BELOW = 0x10000

    /**
     * The deliveries of plays this phone holds, for the library information's completion (PROTOCOL.md 7.5): each
     * once, with its rows, at most `SxmicHistoryLimits.MAX_DELIVERIES`: the most recent, as the read orders and
     * limits them.
     */
    fun deliveries(details: SxmicSongDetails): List<DeliveryCountWire> = details.deliveries
        .filter { SxmicHistoryLimits.isDeliveryId(it.deliveryId) && it.rows > 0 }
        .distinctBy { it.deliveryId }
        .take(SxmicHistoryLimits.MAX_DELIVERIES)
        .map { DeliveryCountWire(it.deliveryId, it.rows) }

    /**
     * Writes everything a send of [details] would hold into [out], for the library fingerprint (PROTOCOL.md 7.18),
     * whatever the order the database read gives: the songs by ID, each with its stored fields, its artists by
     * position, its imported plays of all services and its art's stamp from [art], then the deliveries by ID. The file path stands in
     * for the file's size and extension, so no provider is asked; it goes into the hash only. Strings are whole, not
     * cut to a request's limit. Returns the IDs of the songs written.
     */
    fun digest(details: SxmicSongDetails, art: Map<String, String>, out: SxmicDigest): Set<String> {
        val artists = details.artists.groupBy { it.songId }
        val plays = details.importedPlays.groupBy { it.songId }
        val songs = offered(details.songs).sortedBy { it.id }.toList()
        out.number(songs.size.toLong())
        for (row in songs) {
            out.text(row.id).text(row.title).text(row.albumTitle).number(row.duration).text(row.filePath)
            out.number(if (row.isMissing) 1 else 0).number(row.missingSince)
            val names = artists[row.id].orEmpty().sortedWith(compareBy({ it.position }, { it.name }))
            out.number(names.size.toLong())
            for (name in names) out.text(name.name)
            out.number(plays[row.id].orEmpty().sumOf { it.plays }.toLong()).text(art[row.id])
        }
        for (delivery in deliveries(details).sortedBy { it.id }) out.text(delivery.id).number(delivery.rows.toLong())
        return songs.mapTo(HashSet()) { it.id }
    }

    /** How many songs [songs] would send: the same filter, so the prompt's count is the count sent. */
    fun count(details: SxmicSongDetails, limits: SxmicMetadataLimits): Int =
        offered(details.songs).count().coerceAtMost(limits.maxEntries)

    /**
     * One song per row with a valid song ID, in the order the database read gives them (the protocol names none), at
     * most `max_entries`. Strings are cut to `max_string_bytes`; a song's artists are in their stored position order.
     * [versions] gives the vector version the phone holds per song ID, and each song carries its imported plays of each
     * service (counted here, so never reserved). `size`, `ext` and `cover_id` are left null: the sender
     * looks them up chunk by chunk.
     */
    fun songs(
        details: SxmicSongDetails,
        versions: Map<String, String>,
        limits: SxmicMetadataLimits,
    ): List<SxmicMetadataSong> {
        val artists = details.artists.groupBy { it.songId }
        val plays = details.importedPlays.groupBy { it.songId }
        return offered(details.songs)
            .take(limits.maxEntries)
            .map { song(it, artists[it.id].orEmpty(), versions[it.id], plays[it.id].orEmpty(), limits.maxStringBytes) }
            .toList()
    }

    /**
     * The songs cut into chunks before any file or cover is looked at, as sXmic's `reference.py` `metadata_split`
     * does: a chunk takes songs until it holds `chunk_entries`, or until the next song would make its body larger
     * than `fill_bytes`, measured with both totals at their largest (the number of songs) and every song as it is
     * sent ([wire], the listed fields only) with `size`, `ext` and `cover_id` at their longest ([reserved]). So no
     * real body is larger than the counted one. A song alone always starts a chunk. A song whose reserved body would
     * pass `max_body_bytes` loses trailing artists until it fits; null when it cannot fit even without them.
     */
    fun plan(songs: List<SxmicMetadataSong>, limits: SxmicMetadataLimits): List<List<SxmicMetadataSong>>? {
        val total = songs.size
        val overhead = bodyBytes(MetadataChunkWire(total, total, emptyList()))
        val parts = mutableListOf<MutableList<SxmicMetadataSong>>()
        var partBytes = 0
        for (original in songs) {
            val (song, size) = fit(original, overhead, limits) ?: return null
            val part = parts.lastOrNull()
            // The body of [part] plus this entry: one comma between entries.
            val grown = partBytes + 1 + size
            if (part != null && part.size < limits.chunkEntries && grown <= limits.fillBytes) {
                part += song
                partBytes = grown
            } else {
                parts += mutableListOf(song)
                partBytes = overhead + size
            }
        }
        return parts
    }

    /**
     * The entry as it is counted when chunks are cut: `size`, `ext` and `cover_id` at their longest. [wire] then
     * keeps only those the request lists, so an unlisted one is not counted.
     */
    fun reserved(entry: MetadataEntryWire): MetadataEntryWire =
        entry.copy(size = RESERVED_SIZE, ext = RESERVED_EXT, coverId = RESERVED_COVER)

    /**
     * The entry as it goes on the wire: `id` plus only [fields] (the request's listed fields this phone knows), in
     * the spec's order; every other field is left out, which the PC reads as null, and so is a [LEFT_OUT_WHEN_0] of 0.
     */
    fun wire(entry: MetadataEntryWire, fields: List<String>): JsonObject {
        val all = SxmicJson.encodeToJsonElement(MetadataEntryWire.serializer(), entry).jsonObject
        val sent = LinkedHashMap<String, JsonElement>()
        sent[ID] = all.getValue(ID)
        for (name in fields) {
            all[name]?.takeUnless { name in LEFT_OUT_WHEN_0 && it == NO_PLAYS }?.let { sent[name] = it }
        }
        return JsonObject(sent)
    }

    /** The song with trailing artists dropped until a chunk of it alone fits `max_body_bytes`, and its reserved size. */
    private fun fit(
        song: SxmicMetadataSong,
        overhead: Int,
        limits: SxmicMetadataLimits,
    ): Pair<SxmicMetadataSong, Int>? {
        var current = song
        while (true) {
            val size = entryBytes(wire(reserved(current.entry), limits.fields))
            if (overhead + size <= limits.maxBodyBytes) return current to size
            val entry = current.entry
            if (entry.artists.isEmpty()) return null
            current = SxmicMetadataSong(entry.copy(artists = entry.artists.dropLast(1)), current.fileUri)
        }
    }

    /**
     * The entry as it is sent: with its file's `size` and `ext` from [info] (both null for a missing song, or when
     * the provider has no answer) and [coverId]. The file is asked about here, chunk by chunk, and only when [fields]
     * list `size` or `ext`; its URI and name never leave this function.
     */
    fun filled(
        song: SxmicMetadataSong,
        info: (String) -> SxmicFileInfo?,
        coverId: String?,
        fields: List<String>,
    ): MetadataEntryWire {
        val file = song.fileUri?.takeIf { SIZE in fields || EXT in fields }?.let(info)
        return song.entry.copy(size = sizeOf(file), ext = extensionOf(file?.displayName), coverId = coverId)
    }

    /** `size` as sent: 1 to 2^53 − 1 bytes, else null (unknown). */
    fun sizeOf(info: SxmicFileInfo?): Long? = info?.size?.takeIf { it in 1..RESERVED_SIZE }

    /** The lowercase extension of [name] without the dot, or null when it has none of the allowed form. */
    fun extensionOf(name: String?): String? {
        val dot = name?.lastIndexOf('.') ?: return null
        if (dot < 0) return null
        return name.substring(dot + 1).lowercase(Locale.ROOT).takeIf { EXTENSION.matches(it) }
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
    fun bodyBytes(chunk: MetadataChunkWire): Int = encode(MetadataChunkWire.serializer(), chunk).size

    private fun entryBytes(entry: JsonObject): Int = encode(JsonObject.serializer(), entry).size

    private fun utf8Bytes(codePoint: Int): Int = when {
        codePoint < ONE_BYTE_BELOW -> 1
        codePoint < TWO_BYTES_BELOW -> 2
        codePoint < THREE_BYTES_BELOW -> 3
        else -> 4
    }

    private fun List<ServicePlaysRow>.of(service: SxmicPlayService): Int =
        firstOrNull { it.service == service.wire }?.plays ?: 0

    private fun offered(songs: List<SxmicSongDetailRow>): Sequence<SxmicSongDetailRow> = songs.asSequence()
        .filter { SxmicSongId.isSongId(it.id) }
        .distinctBy { it.id }

    private fun song(
        row: SxmicSongDetailRow,
        artists: List<SxmicSongArtistRow>,
        version: String?,
        plays: List<ServicePlaysRow>,
        maxString: Int,
    ): SxmicMetadataSong {
        val missing = row.isMissing || row.filePath.startsWith(STALE_PREFIX)
        val entry = MetadataEntryWire(
            id = row.id,
            title = truncate(row.title, maxString),
            artists = artists.sortedBy { it.position }.map { truncate(it.name, maxString) },
            album = row.albumTitle?.let { truncate(it, maxString) },
            durationMs = row.duration.coerceAtLeast(0),
            missing = missing,
            missingSince = if (missing) row.missingSince else null,
            coverId = null,
            size = null,
            ext = null,
            vector = version?.takeIf { VECTOR.matches(it) },
            spotifyPlays = plays.of(SxmicPlayService.SPOTIFY),
            appleMusicPlays = plays.of(SxmicPlayService.APPLE_MUSIC),
            tidalPlays = plays.of(SxmicPlayService.TIDAL),
        )
        return SxmicMetadataSong(entry, if (missing) null else row.filePath)
    }
}

/** A cover ID's length: a SHA-256 in lowercase hex. */
internal const val COVER_ID_CHARS = 64
