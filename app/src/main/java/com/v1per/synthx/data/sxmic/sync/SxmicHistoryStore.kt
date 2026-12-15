package com.v1per.synthx.data.sxmic.sync

import android.content.Context
import androidx.room.withTransaction
import com.v1per.synthx.data.backup.DatabaseStartupGate
import com.v1per.synthx.data.db.ListenHistoryDao
import com.v1per.synthx.data.db.ListenHistoryEntity
import com.v1per.synthx.data.db.SynthXDatabase
import com.v1per.synthx.data.repository.RepositoryDbOperation
import com.v1per.synthx.data.sxmic.SxmicHistoryReceipt
import com.v1per.synthx.data.sxmic.SxmicHistoryRow
import com.v1per.synthx.playback.isSkippedPlay
import java.io.File
import java.io.IOException

/** What a delivery of plays reads and writes in synthX's database (faked in the receiver's tests). */
internal interface SxmicHistoryStore {
    /** Every song ID the phone holds, missing songs included. */
    suspend fun songIds(): Set<String>

    /** Writes one delivery in one transaction (PROTOCOL.md 7.16, step 3) and returns its receipt. */
    suspend fun write(deliveryId: String, rows: List<SxmicHistoryRow>): SxmicHistoryReceipt

    /** Deletes one delivery's rows in one transaction (PROTOCOL.md 7.17); returns how many. */
    suspend fun undo(deliveryId: String): Int
}

/**
 * [SxmicHistoryStore] over synthX's database. Every access is admitted by [RepositoryDbOperation] after the startup
 * gate, and each write or undo is one transaction, so a restore never meets half a delivery.
 */
internal class AndroidSxmicHistoryStore(private val database: () -> SynthXDatabase) : SxmicHistoryStore {
    override suspend fun songIds(): Set<String> {
        DatabaseStartupGate.awaitReady()
        return RepositoryDbOperation.run { database().songDao().getSxmicSongIds().toSet() }
    }

    override suspend fun write(deliveryId: String, rows: List<SxmicHistoryRow>): SxmicHistoryReceipt {
        DatabaseStartupGate.awaitReady()
        return RepositoryDbOperation.run {
            val db = database()
            db.withTransaction { SxmicHistoryWrite.write(db.listenHistoryDao(), deliveryId, rows) }
        }
    }

    override suspend fun undo(deliveryId: String): Int {
        DatabaseStartupGate.awaitReady()
        return RepositoryDbOperation.run {
            val db = database()
            db.withTransaction { db.listenHistoryDao().deleteDelivery(deliveryId) }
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
