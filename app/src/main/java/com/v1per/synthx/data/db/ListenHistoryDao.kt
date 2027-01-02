package com.v1per.synthx.data.db

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

/** The service of an imported play, as PROTOCOL.md 7.16 names it, by its key in the track column. */
internal const val PLAY_SERVICE = "CASE WHEN spotify_track_uri LIKE 'apple:%' THEN 'apple_music' " +
    "WHEN spotify_track_uri LIKE 'tidal:%' THEN 'tidal' ELSE 'spotify' END"

/** One imported play as a delivery is compared with it. */
data class ImportedPlayRow(
    val key: String,
    @ColumnInfo(name = "ended_at") val endedAt: Long,
    @ColumnInfo(name = "delivery_id") val deliveryId: String?,
)

/** How many imported plays of one service a song has. */
data class ServicePlaysRow(@ColumnInfo(name = "song_id") val songId: String, val service: String, val plays: Int)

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
     * play that [newSongId] already holds stays with [oldSongId]: for a Spotify play the unique index forbids a second
     * copy (same track and end time), and the replace must not fail over it; an Apple Music or Tidal play is the same
     * one whatever its end time, as its key names its start.
     */
    @Query(
        "UPDATE OR IGNORE listen_history SET song_id = :newSongId WHERE song_id = :oldSongId AND NOT (" +
            "(spotify_track_uri LIKE 'apple:%' OR spotify_track_uri LIKE 'tidal:%') AND EXISTS (" +
            "SELECT 1 FROM listen_history AS held WHERE held.song_id = :newSongId " +
            "AND held.spotify_track_uri = listen_history.spotify_track_uri))",
    )
    suspend fun repointSong(oldSongId: String, newSongId: String): Int

    /**
     * Inserts imported plays, skipping each one whose (song, key, end time) is already there; returns each row's id, -1
     * for a skipped one. Runs in the caller's transaction (SxmicHistoryStore), which leaves out the Apple Music and
     * Tidal plays that are there with another end time.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertImported(rows: List<ListenHistoryEntity>): List<Long>

    /** The imported plays of one song with one of these keys; at most 900 keys. */
    @Query(
        "SELECT spotify_track_uri AS `key`, ended_at, delivery_id FROM listen_history " +
            "WHERE song_id = :songId AND spotify_track_uri IN (:keys)",
    )
    suspend fun importedPlays(songId: String, keys: List<String>): List<ImportedPlayRow>

    /** The rows one sXmic delivery added, counted per song and service. */
    @Query(
        "SELECT song_id, $PLAY_SERVICE AS service, COUNT(*) AS plays FROM listen_history " +
            "WHERE delivery_id = :deliveryId GROUP BY song_id, service ORDER BY song_id",
    )
    suspend fun deliverySongs(deliveryId: String): List<ServicePlaysRow>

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
