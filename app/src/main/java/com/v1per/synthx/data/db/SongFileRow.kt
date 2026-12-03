package com.v1per.synthx.data.db

import androidx.room.ColumnInfo

/** A song's ID and its file's URI string, without the rest of the row (the sXmic library check reads only these). */
data class SongFileRow(val id: String, @ColumnInfo(name = "file_path") val filePath: String)
