package com.v1per.synthx.data.sxmic

import java.security.MessageDigest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** One delivered play after its checks (PROTOCOL.md 7.16): the only fields a delivery can set. */
data class SxmicHistoryRow(
    val songId: String,
    val endedAt: Long,
    val msPlayed: Long,
    val reasonStart: String,
    val reasonEnd: String,
    val shuffle: Boolean,
    /** The play's key ([SxmicPlayKeys]), whatever its service: the column and the field are older than the others. */
    val spotifyTrackUri: String,
) {
    /** Call only for a checked row. */
    val service: SxmicPlayService get() = checkNotNull(SxmicPlayKeys.serviceOf(spotifyTrackUri))
}

/** The SHA-256 of a set of rows, taken row by row, so that the set is never in memory. */
internal class SxmicHistoryDigest {
    private val digest = MessageDigest.getInstance("SHA-256")
    var rows = 0
        private set

    fun add(row: JsonObject) {
        digest.update(SxmicHistoryRows.line(row))
        rows++
    }

    /** Lowercase hex; ends this digest. */
    fun hex(): String = digest.digest().joinToString("") { "%02x".format(it) }
}

/**
 * The checks of a delivery of plays (PROTOCOL.md 7.16), pure so the protocol's vectors test them: the canonical line
 * and the SHA-256s, a chunk's own checks, and each row's checks in the table's field order. Rows stay JSON objects
 * until they pass, so a quoted number, a fraction or `0` for a boolean is refused rather than coerced.
 */
internal object SxmicHistoryRows {
    /** The row's fields in the table's order: the order of the canonical line. */
    val FIELDS = listOf(
        "song_id",
        "ended_at",
        "ms_played",
        "reason_start",
        "reason_end",
        "shuffle",
        "spotify_track_uri",
    )

    /** synthX's reasons (ListenReason's stored values). */
    val REASONS = setOf(
        "trackdone",
        "clickrow",
        "fwdbtn",
        "backbtn",
        "playbtn",
        "appload",
        "endplay",
        "logout",
        "trackerror",
        "unknown",
    )

    /** 2008-01-01T00:00:00Z in Unix milliseconds: no play ended earlier. */
    const val EARLIEST_ENDED_AT = 1_199_145_600_000L
    const val DAY_MS = 86_400_000L
    private val WHOLE_NUMBER = Regex("-?(0|[1-9][0-9]*)")

    /** The canonical line: the row's fields as compact JSON in the table's order, then `\n`. */
    fun line(row: JsonObject): ByteArray {
        val ordered = LinkedHashMap<String, JsonElement>()
        for (name in FIELDS) row[name]?.let { ordered[name] = it }
        return (JsonObject(ordered).toString() + "\n").toByteArray(Charsets.UTF_8)
    }

    /** The SHA-256 of every row's line in order, lowercase hex. */
    fun sha256(rows: List<JsonObject>): String = SxmicHistoryDigest().apply { rows.forEach(::add) }.hex()

    /**
     * A chunk's rows when the chunk passes its own checks: [index] as asked, a list of row objects, at most
     * [maxRows], and its `sha256` that of its rows. Null otherwise.
     */
    fun chunkRows(chunk: JsonObject, index: Int, maxRows: Int): List<JsonObject>? {
        if (wholeNumber(chunk["index"]) != index.toLong()) return null
        val rows = (chunk["rows"] as? JsonArray)?.map { it as? JsonObject ?: return null } ?: return null
        if (rows.size > maxRows) return null
        val hash = (chunk["sha256"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        return rows.takeIf { sha256(it) == hash }
    }

    /**
     * The first field of [row] that fails its check, by name in the table's order, or null when every field passes.
     * [songs] are the song IDs this phone holds, missing songs included; [nowMs] is the phone's clock.
     */
    fun problem(row: JsonObject, songs: Set<String>, nowMs: Long): String? {
        val checks: List<Pair<String, (JsonElement?) -> Boolean>> = listOf(
            "song_id" to { value -> string(value)?.let { it in songs } == true },
            "ended_at" to { value -> wholeNumber(value)?.let { it in EARLIEST_ENDED_AT..nowMs + DAY_MS } == true },
            "ms_played" to { value -> wholeNumber(value)?.let { it in 1..DAY_MS } == true },
            "reason_start" to { value -> string(value) in REASONS },
            "reason_end" to { value -> string(value) in REASONS },
            "shuffle" to { value -> boolean(value) != null },
            "spotify_track_uri" to { value ->
                string(value)?.let { SxmicPlayKeys.isValid(it, wholeNumber(row["ended_at"])) } == true
            },
        )
        return checks.firstOrNull { (name, passes) -> !passes(row[name]) }?.first
    }

    /** The row's values; call only after [problem] returned null for it. */
    fun parse(row: JsonObject): SxmicHistoryRow = SxmicHistoryRow(
        songId = checkNotNull(string(row["song_id"])),
        endedAt = checkNotNull(wholeNumber(row["ended_at"])),
        msPlayed = checkNotNull(wholeNumber(row["ms_played"])),
        reasonStart = checkNotNull(string(row["reason_start"])),
        reasonEnd = checkNotNull(string(row["reason_end"])),
        shuffle = checkNotNull(boolean(row["shuffle"])),
        spotifyTrackUri = checkNotNull(string(row["spotify_track_uri"])),
    )

    /** A receipt the PC accepts: what was added and what was already there are every play sent. */
    fun receiptAddsUp(plays: Int, added: Int, present: Int): Boolean = added >= 0 && present >= 0 &&
        added + present == plays

    private fun string(value: JsonElement?): String? = (value as? JsonPrimitive)?.takeIf { it.isString }?.content

    /** A JSON number without a fraction or exponent; never a quoted number or a boolean. */
    private fun wholeNumber(value: JsonElement?): Long? = (value as? JsonPrimitive)
        ?.takeIf { !it.isString && WHOLE_NUMBER.matches(it.content) }
        ?.content
        ?.toLongOrNull()

    private fun boolean(value: JsonElement?): Boolean? = (value as? JsonPrimitive)
        ?.takeIf { !it.isString }
        ?.content
        ?.let {
            when (it) {
                "true" -> true
                "false" -> false
                else -> null
            }
        }
}
