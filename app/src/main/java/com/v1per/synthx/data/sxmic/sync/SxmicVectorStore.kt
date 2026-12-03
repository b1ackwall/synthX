package com.v1per.synthx.data.sxmic.sync

import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteFullException
import com.v1per.synthx.data.sxmic.SxmicVectorBatch
import com.v1per.synthx.data.sxmic.SxmicVectorMessage

/** What the sync needs from the vector database. Faked in the runner and manifest tests. */
interface SxmicVectorStore {
    /**
     * Stores every vector of [batch] in one transaction; storing the same batch again changes nothing. Throws
     * [SxmicVectorStorageFullException] when the disk is full and [SxmicVectorStoreException] on any other failure.
     */
    suspend fun store(batch: SxmicVectorBatch)

    /** The IDs that hold a vector of [version], ascending. */
    suspend fun heldIds(version: String = SxmicVectorMessage.VECTOR_VERSION): List<String>

    /** Every held song ID with its vector's version (no vectors), for the manifest. */
    suspend fun versions(): Map<String, String>

    suspend fun versionOf(songId: String): String?

    suspend fun count(): Int
}

class RoomSxmicVectorStore(private val dao: SxmicVectorDao) : SxmicVectorStore {
    /** Room runs the list upsert in one transaction. A full disk is [SxmicVectorStorageFullException]. */
    override suspend fun store(batch: SxmicVectorBatch) {
        val rows = batch.ids.indices.map { SxmicVectorEntity(batch.ids[it], batch.version, batch.rows[it]) }
        try {
            dao.upsertAll(rows)
        } catch (e: SQLiteFullException) {
            throw SxmicVectorStorageFullException(e)
        } catch (e: SQLiteException) {
            throw SxmicVectorStoreException(e)
        }
    }

    override suspend fun heldIds(version: String): List<String> = dao.heldIds(version)

    override suspend fun versions(): Map<String, String> = dao.allVersions().associate { it.songId to it.version }

    override suspend fun versionOf(songId: String): String? = dao.versionOf(songId)

    override suspend fun count(): Int = dao.count()

    /**
     * Visits every stored vector in rowid order, [pageSize] rows at a time, so a reader of the whole library (a
     * later recommender) never holds more than one page on the heap.
     */
    suspend fun forEachVector(pageSize: Int = DEFAULT_PAGE, visit: suspend (SxmicVectorPageRow) -> Unit) {
        var after = 0L
        while (true) {
            val page = dao.page(after, pageSize)
            page.forEach { visit(it) }
            if (page.size < pageSize) return
            after = page.last().rowId
        }
    }

    private companion object {
        const val DEFAULT_PAGE = 256
    }
}
