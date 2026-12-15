package com.v1per.synthx.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
interface ListenHistoryDao {

    /** Inserts a new play and returns its row id. */
    @Insert
    suspend fun insert(row: ListenHistoryEntity): Long

    /** The progress and end write of an existing play; [skipped] is derived by the caller. */
    @Query(
        "UPDATE listen_history SET ended_at = :endedAt, ms_played = :msPlayed, " +
            "reason_end = :reasonEnd, skipped = :skipped WHERE id = :id",
    )
    suspend fun updateProgress(id: Long, endedAt: Long, msPlayed: Long, reasonEnd: String, skipped: Boolean): Int

    /**
     * Moves every play of [oldSongId] to [newSongId] (Replace Song). Runs in the caller's transaction. An imported
     * play that [newSongId] already holds (same Spotify track and end time) stays with [oldSongId]: the unique index
     * forbids a second copy, and the replace must not fail over it.
     */
    @Query("UPDATE OR IGNORE listen_history SET song_id = :newSongId WHERE song_id = :oldSongId")
    suspend fun repointSong(oldSongId: String, newSongId: String): Int

    /**
     * Inserts imported plays, skipping each one whose (song, Spotify track, end time) is already there; returns
     * each row's id, -1 for a skipped one. Runs in the caller's transaction (SxmicHistoryStore).
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertImported(rows: List<ListenHistoryEntity>): List<Long>

    /** The rows one sXmic delivery added. */
    @Query("SELECT COUNT(*) FROM listen_history WHERE delivery_id = :deliveryId")
    suspend fun countDelivery(deliveryId: String): Int

    /** Deletes the rows one sXmic delivery added (its undo, PROTOCOL.md 7.17); returns how many. */
    @Query("DELETE FROM listen_history WHERE delivery_id = :deliveryId")
    suspend fun deleteDelivery(deliveryId: String): Int

    /** Every play, oldest first by row id. */
    @Query("SELECT * FROM listen_history ORDER BY id ASC")
    suspend fun getAll(): List<ListenHistoryEntity>
}
