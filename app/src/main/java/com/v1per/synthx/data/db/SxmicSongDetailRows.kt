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

/** The songs and their artists, read in one transaction so the two lists agree. */
data class SxmicSongDetails(val songs: List<SxmicSongDetailRow>, val artists: List<SxmicSongArtistRow>)
