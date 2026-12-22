package com.v1per.synthx.data.sxmic.sync

import android.content.Context
import androidx.room.withTransaction
import com.v1per.synthx.data.backup.DatabaseStartupGate
import com.v1per.synthx.data.db.ListenHistoryDao
import com.v1per.synthx.data.db.ListenHistoryEntity
import com.v1per.synthx.data.db.SongDao
import com.v1per.synthx.data.db.SynthXDatabase
import com.v1per.synthx.data.repository.RepositoryDbOperation
import com.v1per.synthx.data.sxmic.LibraryChangeWire
import com.v1per.synthx.data.sxmic.LibraryFingerprintWire
import com.v1per.synthx.data.sxmic.SxmicHistoryLimits
import com.v1per.synthx.data.sxmic.SxmicHistoryReceipt
import com.v1per.synthx.data.sxmic.SxmicHistoryRow
import com.v1per.synthx.playback.isSkippedPlay
import java.io.File
import java.io.IOException

/**
 * What a write did, with the library's fingerprints from just before and just after it (PROTOCOL.md 7.18), or a null
 * [change] when they could not be read.
 */
internal class SxmicLibraryWritten<T>(val result: T, val change: LibraryChangeWire?)

/** What a delivery of plays reads and writes in synthX's database (faked in the receiver's tests). */
internal interface SxmicHistoryStore {
    /** Every song ID the phone holds, missing songs included. */
    suspend fun songIds(): Set<String>

    /** Writes one delivery in one transaction (PROTOCOL.md 7.16, step 3) and returns its receipt. */
    suspend fun write(deliveryId: String, rows: List<SxmicHistoryRow>): SxmicLibraryWritten<SxmicHistoryReceipt>

    /** Deletes one delivery's rows in one transaction (PROTOCOL.md 7.17); returns how many. */
    suspend fun undo(deliveryId: String): SxmicLibraryWritten<Int>
}

/**
 * [SxmicHistoryStore] over synthX's database. Every access is admitted by [RepositoryDbOperation] after the startup
 * gate, and each write or undo is one transaction, so a restore never meets half a delivery. The fingerprints of
 * before and after are read inside it, so they differ by that write alone; [rest] is what no such write touches.
 */
internal class AndroidSxmicHistoryStore(
    private val database: () -> SynthXDatabase,
    private val rest: suspend () -> SxmicLibraryRest?,
) : SxmicHistoryStore {
    override suspend fun songIds(): Set<String> {
        DatabaseStartupGate.awaitReady()
        return RepositoryDbOperation.run { database().songDao().getSxmicSongIds().toSet() }
    }

    override suspend fun write(
        deliveryId: String,
        rows: List<SxmicHistoryRow>,
    ): SxmicLibraryWritten<SxmicHistoryReceipt> {
        DatabaseStartupGate.awaitReady()
        val around = rest()
        return RepositoryDbOperation.run {
            val db = database()
            db.withTransaction {
                SxmicHistoryWrite.around(db.songDao(), around) {
                    SxmicHistoryWrite.write(db.listenHistoryDao(), deliveryId, rows)
                }
            }
        }
    }

    override suspend fun undo(deliveryId: String): SxmicLibraryWritten<Int> {
        DatabaseStartupGate.awaitReady()
        val around = rest()
        return RepositoryDbOperation.run {
            val db = database()
            db.withTransaction {
                SxmicHistoryWrite.around(db.songDao(), around) { db.listenHistoryDao().deleteDelivery(deliveryId) }
            }
        }
    }
}

/**
 * The write of one delivery, in the caller's transaction. A delivery whose ID the history already holds was written
 * before: its receipt is answered again and nothing is inserted. Otherwise every row is inserted with the delivery's
 * ID, in batches, a row whose (song, Spotify track, end time) is already there being skipped; no existing row is
 * changed. `skipped` is synthX's own rule, and an imported play has no play source.
 */
internal object SxmicHistoryWrite {
    const val BATCH_ROWS = 500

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

    suspend fun write(dao: ListenHistoryDao, deliveryId: String, rows: List<SxmicHistoryRow>): SxmicHistoryReceipt {
        val held = dao.countDelivery(deliveryId)
        if (held > 0) return receipt(rows.size, held)
        var added = 0
        for (batch in rows.chunked(BATCH_ROWS)) {
            added += dao.insertImported(batch.map { entity(it, deliveryId) }).count { it != NOT_INSERTED }
        }
        return receipt(rows.size, added)
    }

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

    private fun receipt(plays: Int, added: Int) = SxmicHistoryReceipt(added, (plays - added).coerceAtLeast(0))

    /** The row id Room returns for a row INSERT OR IGNORE skipped. */
    private const val NOT_INSERTED = -1L
}

/**
 * A delivery's chunks while they arrive (PROTOCOL.md 7.16, step 1): one file per checked chunk in a private folder
 * under noBackupFilesDir, so they never reach a backup or a device transfer. Emptied before and after each delivery;
 * leftovers of a process that died are deleted at the next start.
 */
internal class SxmicHistoryStaging(private val dir: File) {
    fun clear() {
        dir.listFiles()?.forEach { it.delete() }
    }

    /** Stores one chunk as received; the file appears whole or not at all. */
    fun write(index: Int, bytes: ByteArray) {
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("staging folder unavailable")
        val part = File(dir, "$index$PART")
        part.writeBytes(bytes)
        if (!part.renameTo(File(dir, "$index$CHUNK"))) throw IOException("staging chunk not stored")
    }

    fun read(index: Int): ByteArray = File(dir, "$index$CHUNK").readBytes()

    companion object {
        const val DIR = "sxmic_history_staging"
        private const val PART = ".part"
        private const val CHUNK = ".json"

        fun of(context: Context) = SxmicHistoryStaging(File(context.noBackupFilesDir, DIR))
    }
}
