package com.v1per.synthx.data.sxmic.sync

import androidx.room.withTransaction
import com.v1per.synthx.data.backup.DatabaseStartupGate
import com.v1per.synthx.data.db.SynthXDatabase
import com.v1per.synthx.data.repository.RepositoryDbOperation
import com.v1per.synthx.data.sxmic.LibraryChangeWire
import com.v1per.synthx.data.sxmic.SxmicHistoryRow

/**
 * What a write did, with the library's fingerprints from just before and just after it (PROTOCOL.md 7.18), or a null
 * [change] when they could not be read.
 */
internal class SxmicLibraryWritten<T>(val result: T, val change: LibraryChangeWire?)

/**
 * What a delivery of plays reads and writes in synthX's database (faked in the receiver's tests). The rows come as
 * batches that are read one at a time: a sequence that throws ends the call, and a write with it.
 */
internal interface SxmicHistoryStore {
    /** Every song ID the phone holds, missing songs included. */
    suspend fun songIds(): Set<String>

    /** Writes one delivery in one transaction (PROTOCOL.md 7.16, step 4): every play that is not there, or none. */
    suspend fun write(
        deliveryId: String,
        batches: Sequence<List<SxmicHistoryRow>>,
    ): SxmicLibraryWritten<List<SxmicSongPlays>>

    /** Deletes one delivery's rows in one transaction (PROTOCOL.md 7.17); returns what it removed. */
    suspend fun undo(deliveryId: String): SxmicLibraryWritten<List<SxmicSongPlays>>

    /** What an undo of the delivery would remove now. */
    suspend fun held(deliveryId: String): List<SxmicSongPlays>

    /** Whether the delivery was written, and with which result ([SxmicHistoryWrite.recount]). */
    suspend fun recount(deliveryId: String, batches: Sequence<List<SxmicHistoryRow>>): SxmicRecount
}

/**
 * [SxmicHistoryStore] over synthX's database. Every access is admitted by [RepositoryDbOperation] after the startup
 * gate and is one transaction, so a restore never meets half a delivery. The fingerprints of before and after are read
 * inside the write's, so they differ by that write alone; [rest] is what no such write touches.
 */
internal class AndroidSxmicHistoryStore(
    private val database: () -> SynthXDatabase,
    private val rest: suspend () -> SxmicLibraryRest?,
) : SxmicHistoryStore {
    override suspend fun songIds(): Set<String> = transaction { it.songDao().getSxmicSongIds().toSet() }

    override suspend fun write(
        deliveryId: String,
        batches: Sequence<List<SxmicHistoryRow>>,
    ): SxmicLibraryWritten<List<SxmicSongPlays>> {
        val around = rest()
        return transaction { db ->
            SxmicHistoryWrite.around(db.songDao(), around) {
                SxmicHistoryWrite.write(db.listenHistoryDao(), deliveryId, batches)
            }
        }.also { makeDurable() }
    }

    override suspend fun undo(deliveryId: String): SxmicLibraryWritten<List<SxmicSongPlays>> {
        val around = rest()
        return transaction { db ->
            SxmicHistoryWrite.around(db.songDao(), around) { SxmicHistoryWrite.undo(db.listenHistoryDao(), deliveryId) }
        }.also { makeDurable() }
    }

    /**
     * A checkpoint writes the log through to the storage first: the result is kept next, and must not outlive the write
     * when the phone loses power.
     */
    private suspend fun makeDurable() {
        orNullOnFailure {
            RepositoryDbOperation.run {
                database().openHelper.writableDatabase.query("PRAGMA wal_checkpoint(PASSIVE)").use { it.moveToFirst() }
            }
        }
    }

    override suspend fun held(deliveryId: String): List<SxmicSongPlays> =
        transaction { SxmicHistoryWrite.held(it.listenHistoryDao(), deliveryId) }

    override suspend fun recount(deliveryId: String, batches: Sequence<List<SxmicHistoryRow>>): SxmicRecount =
        transaction { SxmicHistoryWrite.recount(it.listenHistoryDao(), deliveryId, batches) }

    private suspend fun <T> transaction(block: suspend (SynthXDatabase) -> T): T {
        DatabaseStartupGate.awaitReady()
        return RepositoryDbOperation.run {
            val db = database()
            db.withTransaction { block(db) }
        }
    }
}
