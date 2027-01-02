package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.db.ImportedPlayRow
import com.v1per.synthx.data.db.ListenHistoryDao
import com.v1per.synthx.data.db.ListenHistoryEntity
import com.v1per.synthx.data.db.ServicePlaysRow
import com.v1per.synthx.data.sxmic.LibraryChangeWire
import com.v1per.synthx.data.sxmic.LibraryFingerprintWire
import com.v1per.synthx.data.sxmic.SxmicHistoryRow
import com.v1per.synthx.data.sxmic.SxmicPlayKeys
import java.io.IOException
import java.lang.reflect.Proxy

/** When a write of [FakeHistoryStore] breaks off, with what the history then holds. */
internal enum class WriteFault { NONE, BEFORE_COMMIT, AFTER_COMMIT }

/**
 * The listening history in memory under the app's own write, undo and recount code ([SxmicHistoryWrite]), with the real
 * table's unique index, and a transaction that keeps every change or none.
 */
internal class FakeHistoryStore(var songs: Set<String> = emptySet()) : SxmicHistoryStore {
    var rows = listOf<ListenHistoryEntity>()
    var fault = WriteFault.NONE
    var unreadable = false
    var writes = 0
    var undos = 0

    /** Runs inside each write, before it commits. */
    var duringWrite: suspend () -> Unit = {}
    val change = LibraryChangeWire(
        LibraryFingerprintWire(1, "a".repeat(64)),
        LibraryFingerprintWire(1, "b".repeat(64)),
    )

    override suspend fun songIds() = songs.also { readable() }

    override suspend fun write(deliveryId: String, batches: Sequence<List<SxmicHistoryRow>>) = commit {
        writes++
        SxmicHistoryWrite.write(dao, deliveryId, batches)
    }

    override suspend fun undo(deliveryId: String) = commit {
        undos++
        SxmicHistoryWrite.undo(dao, deliveryId)
    }

    override suspend fun held(deliveryId: String) = SxmicHistoryWrite.held(dao, deliveryId).also { readable() }

    override suspend fun recount(deliveryId: String, batches: Sequence<List<SxmicHistoryRow>>): SxmicRecount {
        readable()
        return SxmicHistoryWrite.recount(dao, deliveryId, batches)
    }

    private fun readable() {
        if (unreadable) throw IOException("closed for a restore")
    }

    private suspend fun commit(block: suspend () -> List<SxmicSongPlays>): SxmicLibraryWritten<List<SxmicSongPlays>> {
        val before = rows
        try {
            val result = block()
            duringWrite()
            if (fault == WriteFault.BEFORE_COMMIT) throw IOException("disk full")
            if (fault == WriteFault.AFTER_COMMIT) throw CommittedException()
            return SxmicLibraryWritten(result, change)
        } catch (e: CommittedException) {
            throw e
        } catch (e: Exception) {
            rows = before
            throw e
        }
    }

    private class CommittedException : Exception("the connection closed after the commit")

    /** The queries this code uses; any other call fails the test. */
    private val dao: ListenHistoryDao = object : ListenHistoryDao by unused() {
        override suspend fun countDelivery(deliveryId: String) = rows.count { it.deliveryId == deliveryId }

        override suspend fun deleteDelivery(deliveryId: String): Int {
            val kept = rows.filter { it.deliveryId != deliveryId }
            return (rows.size - kept.size).also { rows = kept }
        }

        override suspend fun importedPlays(songId: String, keys: List<String>) = rows
            .filter { it.songId == songId && it.spotifyTrackUri in keys }
            .map { ImportedPlayRow(checkNotNull(it.spotifyTrackUri), it.endedAt, it.deliveryId) }

        override suspend fun deliverySongs(deliveryId: String) = rows.filter { it.deliveryId == deliveryId }
            .groupingBy { it.songId to checkNotNull(SxmicPlayKeys.serviceOf(checkNotNull(it.spotifyTrackUri))).wire }
            .eachCount().map { (key, plays) -> ServicePlaysRow(key.first, key.second, plays) }

        override suspend fun insertImported(rows: List<ListenHistoryEntity>): List<Long> = rows.map { row ->
            val held = this@FakeHistoryStore.rows
            val same = held.any {
                it.songId == row.songId && it.spotifyTrackUri == row.spotifyTrackUri && it.endedAt == row.endedAt
            }
            if (same) return@map -1L
            this@FakeHistoryStore.rows = held + row
            held.size + 1L
        }
    }

    private companion object {
        fun unused(): ListenHistoryDao = Proxy.newProxyInstance(
            ListenHistoryDao::class.java.classLoader,
            arrayOf(ListenHistoryDao::class.java),
        ) { _, method, _ -> error("${method.name} is not expected") } as ListenHistoryDao
    }
}
