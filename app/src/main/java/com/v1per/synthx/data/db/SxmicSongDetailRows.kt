package com.v1per.synthx.data.db

import androidx.room.ColumnInfo

/** One song as the sXmic library information reads it (SongDao.getSxmicSongDetails): every row, missing ones included. */
data class SxmicSongDetailRow(
    val id: String,
    val title: String,
    @ColumnInfo(name = "album_title") val albumTitle: String?,
    val duration: Long,
    @ColumnInfo(name = "file_path") val filePath: String,
    @ColumnInfo(name = "is_missing") val isMissing: Boolean,
    @ColumnInfo(name = "missing_since") val missingSince: Long?,
)

/** One song's artist with its position; the reader orders a song's artists by [position] itself. */
data class SxmicSongArtistRow(@ColumnInfo(name = "song_id") val songId: String, val position: Int, val name: String)

/** A song's imported plays: its listen_history rows with a Spotify track (SongDao.getSxmicImportedPlays). */
data class SxmicImportedPlaysRow(@ColumnInfo(name = "song_id") val songId: String, val plays: Int)

/** An sXmic delivery and the listen_history rows it holds (SongDao.getSxmicDeliveries). */
data class SxmicDeliveryRowsRow(
    @ColumnInfo(name = "delivery_id") val deliveryId: String,
    @ColumnInfo(name = "row_count") val rows: Int,
)

/**
 * The songs and their artists, and from the listening history each song's imported plays and each sXmic delivery's
 * rows, read in one transaction so the lists agree.
 */
data class SxmicSongDetails(
    val songs: List<SxmicSongDetailRow>,
    val artists: List<SxmicSongArtistRow>,
    val importedPlays: List<SxmicImportedPlaysRow> = emptyList(),
    val deliveries: List<SxmicDeliveryRowsRow> = emptyList(),
)
