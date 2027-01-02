package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.db.ImportedPlayRow
import com.v1per.synthx.data.db.ListenHistoryDao
import com.v1per.synthx.data.db.ListenHistoryEntity
import com.v1per.synthx.data.db.ServicePlaysRow
import com.v1per.synthx.data.db.SongDao
import com.v1per.synthx.data.sxmic.LibraryChangeWire
import com.v1per.synthx.data.sxmic.LibraryFingerprintWire
import com.v1per.synthx.data.sxmic.SxmicHistoryLimits
import com.v1per.synthx.data.sxmic.SxmicHistoryRow
import com.v1per.synthx.data.sxmic.SxmicPlayService
import com.v1per.synthx.playback.isSkippedPlay
import kotlinx.serialization.Serializable

/** What a delivery or an undo did to one song, per service by its wire name; a service with none is left out. */
@Serializable
data class SxmicSongPlays(
    val id: String,
    val added: Map<String, Int> = emptyMap(),
    val present: Map<String, Int> = emptyMap(),
    val removed: Map<String, Int> = emptyMap(),
)

/** What the listening history says of a delivery whose write was cut off ([SxmicHistoryWrite.recount]). */
internal class SxmicRecount(
    /** Rows that carry the delivery's ID, or every one of its plays there: the write is all or nothing, so it was done. */
    val written: Boolean,
    /** The result of the write; means nothing unless [written]. */
    val songs: List<SxmicSongPlays>,
)

/** Counts a delivery's plays per song and service, in the order the songs come. */
private class SxmicTally {
    private class Counts {
        val added = IntArray(SxmicPlayService.entries.size)
        val present = IntArray(SxmicPlayService.entries.size)
    }

    private val songs = LinkedHashMap<String, Counts>()

    fun count(row: SxmicHistoryRow, added: Boolean) {
        val counts = songs.getOrPut(row.songId, ::Counts)
        (if (added) counts.added else counts.present)[row.service.ordinal]++
    }

    fun songs(): List<SxmicSongPlays> =
        songs.map { (id, counts) -> SxmicSongPlays(id, counts.added.byService(), counts.present.byService()) }

    private fun IntArray.byService(): Map<String, Int> =
        SxmicPlayService.entries.filter { this[it.ordinal] > 0 }.associate { it.wire to this[it.ordinal] }
}

/**
 * The writes of delivered plays, in the caller's transaction (PROTOCOL.md 7.16 and 7.17). A play that is there is never
 * changed. `skipped` is synthX's own rule, and an imported play has no play source.
 */
internal object SxmicHistoryWrite {
    /** Also how many keys one query asks for: older SQLite takes 999 values. */
    const val BATCH_ROWS = 400

    /**
     * Runs [write] in the caller's transaction and reads the library's fingerprint before and after it. A failed read
     * leaves the change out and never fails the write, so it opens no transaction of its own.
     */
    suspend fun <T> around(songs: SongDao, rest: SxmicLibraryRest?, write: suspend () -> T): SxmicLibraryWritten<T> {
        val before = rest?.let { fingerprint(songs, it) }
        val result = write()
        val after = if (before == null) null else fingerprint(songs, rest)
        return SxmicLibraryWritten(
            result,
            if (before == null || after == null) null else LibraryChangeWire(before, after),
        )
    }

    private suspend fun fingerprint(songs: SongDao, rest: SxmicLibraryRest): LibraryFingerprintWire? = orNullOnFailure {
        SxmicLibraryState.of(songs.readSxmicSongDetails(SxmicHistoryLimits.MAX_DELIVERIES), rest).fingerprint()
    }

    /**
     * Inserts every row of [batches] with the delivery's ID, except one that is already there: a Spotify play with the
     * same song, track and end time, an Apple Music or Tidal play with the same song and key, whatever its end time, also
     * when it is there through an earlier row of this delivery. A delivery whose ID the history already holds was written
     * before: nothing is inserted and its result is counted again.
     */
    suspend fun write(
        dao: ListenHistoryDao,
        deliveryId: String,
        batches: Sequence<List<SxmicHistoryRow>>,
    ): List<SxmicSongPlays> {
        if (dao.countDelivery(deliveryId) > 0) return recount(dao, deliveryId, batches).songs
        val tally = SxmicTally()
        for (rows in batches.flatMap { it.chunked(BATCH_ROWS) }) {
            val held = HashSet<Pair<String, String>>()
            rows.filter { it.service != SxmicPlayService.SPOTIFY }.groupBy { it.songId }.forEach { (song, plays) ->
                dao.importedPlays(song, plays.map { it.spotifyTrackUri }.distinct()).forEach { held += song to it.key }
            }
            // A key that is held, also by an earlier row of this delivery, is there already.
            val new = rows.map { it.service == SxmicPlayService.SPOTIFY || held.add(it.songId to it.spotifyTrackUri) }
            val ids = dao.insertImported(rows.filterIndexed { index, _ -> new[index] }.map { entity(it, deliveryId) })
                .iterator()
            rows.forEachIndexed { index, row -> tally.count(row, added = new[index] && ids.next() != NOT_INSERTED) }
        }
        return tally.songs()
    }

    /** Deletes the rows that carry the delivery's ID, and no other; returns what they were. */
    suspend fun undo(dao: ListenHistoryDao, deliveryId: String): List<SxmicSongPlays> {
        val removed = held(dao, deliveryId)
        val rows = dao.deleteDelivery(deliveryId)
        check(rows == removed.sumOf { it.removed.values.sum() }) { "the undo is not what was counted" }
        return removed
    }

    /** What an undo of the delivery would remove now. */
    suspend fun held(dao: ListenHistoryDao, deliveryId: String): List<SxmicSongPlays> =
        dao.deliverySongs(deliveryId).groupBy { it.songId }.map { (id, rows) ->
            SxmicSongPlays(id, removed = rows.sortedBy(::order).associate { it.service to it.plays })
        }

    private fun order(row: ServicePlaysRow): Int = SxmicPlayService.fromWire(row.service)?.ordinal ?: Int.MAX_VALUE

    /** Compares the kept rows of a delivery with the listening history, changing nothing. */
    suspend fun recount(
        dao: ListenHistoryDao,
        deliveryId: String,
        batches: Sequence<List<SxmicHistoryRow>>,
    ): SxmicRecount {
        val carried = dao.countDelivery(deliveryId)
        val tally = SxmicTally()
        val claimed = HashSet<Pair<String, String>>()
        val lost = mutableListOf<SxmicHistoryRow>()
        var added = 0
        for (rows in batches.flatMap { it.chunked(BATCH_ROWS) }) {
            val there = rows.groupBy { it.songId }.mapValues { (song, plays) ->
                dao.importedPlays(song, plays.map { it.spotifyTrackUri }.distinct()).groupBy { it.key }
            }
            for (row in rows) {
                val found = there.getValue(row.songId)[row.spotifyTrackUri]?.firstOrNull { it.isPlay(row) }
                if (found == null) {
                    lost += row
                    continue
                }
                // Each row of the history is one play: a second row of the delivery that means it was present.
                val own = found.deliveryId == deliveryId && claimed.add(row.songId to "${found.key} ${found.endedAt}")
                if (own) added++
                tally.count(row, added = own)
            }
        }
        // Replace Song may have moved rows to another song since: they still carry the ID.
        for (row in lost) tally.count(row, added = added < carried).also { added++ }
        return SxmicRecount(written = carried > 0 || lost.isEmpty(), songs = tally.songs())
    }

    private fun ImportedPlayRow.isPlay(row: SxmicHistoryRow): Boolean =
        row.service != SxmicPlayService.SPOTIFY || endedAt == row.endedAt

    fun entity(row: SxmicHistoryRow, deliveryId: String) = ListenHistoryEntity(
        songId = row.songId,
        endedAt = row.endedAt,
        msPlayed = row.msPlayed,
        reasonStart = row.reasonStart,
        reasonEnd = row.reasonEnd,
        shuffle = row.shuffle,
        skipped = isSkippedPlay(row.msPlayed),
        spotifyTrackUri = row.spotifyTrackUri,
        playSource = null,
        sourceId = null,
        deliveryId = deliveryId,
    )

    /** The row id Room returns for a row INSERT OR IGNORE skipped. */
    private const val NOT_INSERTED = -1L
}
