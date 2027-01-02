package com.v1per.synthx.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * One play of one song: a row is inserted when a queue slot first actually plays, then updated as
 * the play goes on and once more when it ends (see ListenHistoryRecorder in playback/).
 *
 * [songId] deliberately has no foreign key to `songs`: a song's history outlives the song (a
 * deleted song keeps its rows, and the same file added again hashes to the same id), and a later
 * import may hold plays of songs that are not in the library. [endedAt] is UTC epoch ms of the
 * latest write, which is the real end once the play is closed. [msPlayed] counts only time spent
 * actually playing. [reasonStart] and [reasonEnd] hold the stored values of ListenReason;
 * [reasonEnd] is `unknown` while the play is still open. [skipped] is `msPlayed < 15000`, whatever
 * the reason. [spotifyTrackUri] is always null for synthX's own plays. [playSource] is the stored
 * value of the queue's PlaySource and [sourceId] the playlist, album or artist id for those three.
 *
 * Plays imported from sXmic (PROTOCOL.md 7.16) carry the [deliveryId] that brought them and a key in [spotifyTrackUri]:
 * a Spotify track's URI, or `apple:` or `tidal:` and the play's start; synthX's own plays have neither. The unique
 * (song_id, spotify_track_uri, ended_at) index keeps a Spotify play from being added twice; an Apple Music or Tidal play
 * is the same one whatever its end time, which the delivery's write checks itself (SxmicHistoryWrite). SQLite treats
 * NULLs as distinct, so the index never constrains synthX's own plays.
 */
@Entity(
    tableName = "listen_history",
    indices = [
        Index(value = ["song_id"]),
        Index(value = ["ended_at"]),
        Index(value = ["song_id", "spotify_track_uri", "ended_at"], unique = true),
        Index(value = ["delivery_id"]),
    ],
)
data class ListenHistoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "song_id") val songId: String,
    @ColumnInfo(name = "ended_at") val endedAt: Long,
    @ColumnInfo(name = "ms_played") val msPlayed: Long,
    @ColumnInfo(name = "reason_start") val reasonStart: String,
    @ColumnInfo(name = "reason_end") val reasonEnd: String,
    @ColumnInfo(name = "shuffle") val shuffle: Boolean,
    @ColumnInfo(name = "skipped") val skipped: Boolean,
    @ColumnInfo(name = "spotify_track_uri") val spotifyTrackUri: String? = null,
    @ColumnInfo(name = "play_source") val playSource: String? = null,
    @ColumnInfo(name = "source_id") val sourceId: String? = null,
    @ColumnInfo(name = "delivery_id") val deliveryId: String? = null,
)
