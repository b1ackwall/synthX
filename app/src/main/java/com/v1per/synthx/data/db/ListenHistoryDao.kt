package com.v1per.synthx.data.db

import androidx.room.Dao
import androidx.room.Insert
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

    /** Moves every play of [oldSongId] to [newSongId] (Replace Song). Runs in the caller's transaction. */
    @Query("UPDATE listen_history SET song_id = :newSongId WHERE song_id = :oldSongId")
    suspend fun repointSong(oldSongId: String, newSongId: String): Int

    /** Every play, oldest first by row id. */
    @Query("SELECT * FROM listen_history ORDER BY id ASC")
    suspend fun getAll(): List<ListenHistoryEntity>
}
