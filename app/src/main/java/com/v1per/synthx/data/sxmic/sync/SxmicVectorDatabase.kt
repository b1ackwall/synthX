package com.v1per.synthx.data.sxmic.sync

import android.content.Context
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Upsert
import androidx.room.migration.Migration

/**
 * One vector per song from sXmic: the song ID (64 lowercase hex), the vector version it was made with
 * (`mulan-l10-ms-v1`), and the 2048 float32 little-endian values exactly as received (8 KiB).
 */
@Entity(tableName = "vectors")
class SxmicVectorEntity(
    @PrimaryKey @ColumnInfo(name = "song_id") val songId: String,
    @ColumnInfo(name = "version") val version: String,
    @ColumnInfo(name = "vector", typeAffinity = ColumnInfo.BLOB) val vector: ByteArray,
)

/** A song ID with the version of the vector held for it, without the vector. */
class SxmicVectorVersionRow(
    @ColumnInfo(name = "song_id") val songId: String,
    @ColumnInfo(name = "version") val version: String,
)

/** One row of a rowid-ordered page, for reading every vector without loading them all at once. */
class SxmicVectorPageRow(
    @ColumnInfo(name = "row_id") val rowId: Long,
    @ColumnInfo(name = "song_id") val songId: String,
    @ColumnInfo(name = "version") val version: String,
    @ColumnInfo(name = "vector") val vector: ByteArray,
)

@Dao
interface SxmicVectorDao {
    /** One transaction for the whole list (Room wraps a list upsert in one). */
    @Upsert
    suspend fun upsertAll(rows: List<SxmicVectorEntity>)

    @Query("SELECT song_id FROM vectors WHERE version = :version ORDER BY song_id")
    suspend fun heldIds(version: String): List<String>

    @Query("SELECT version FROM vectors WHERE song_id = :songId")
    suspend fun versionOf(songId: String): String?

    @Query("SELECT song_id, version FROM vectors")
    suspend fun allVersions(): List<SxmicVectorVersionRow>

    @Query("SELECT vector FROM vectors WHERE song_id = :songId")
    suspend fun vectorOf(songId: String): ByteArray?

    @Query("SELECT COUNT(*) FROM vectors")
    suspend fun count(): Int

    @Query(
        "SELECT rowid AS row_id, song_id, version, vector FROM vectors WHERE rowid > :afterRowId " +
            "ORDER BY rowid LIMIT :limit",
    )
    suspend fun page(afterRowId: Long, limit: Int): List<SxmicVectorPageRow>
}

/**
 * The phone's sXmic vectors, in their own database file ([FILE_NAME]), apart from the synthX database: they are
 * derived from the songs' bytes and the PC sends any that are missing again, so synthX backups and restores never
 * touch this file, and it keeps the vectors of deleted songs and across an unpair (PROTOCOL.md 7.10).
 *
 * Outside RestoreCoordinator's admission by design: a restore never reads or replaces this file.
 */
@Database(entities = [SxmicVectorEntity::class], version = SxmicVectorDatabase.VERSION, exportSchema = true)
abstract class SxmicVectorDatabase : RoomDatabase() {
    abstract fun vectorDao(): SxmicVectorDao

    companion object {
        const val VERSION = 1
        const val FILE_NAME = "sxmic_vectors.db"

        /** This database's own migration chain; empty at version 1. */
        val MIGRATIONS: Array<Migration> = emptyArray()

        @Volatile private var instance: SxmicVectorDatabase? = null

        fun getInstance(context: Context): SxmicVectorDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(context.applicationContext, SxmicVectorDatabase::class.java, FILE_NAME)
                .addMigrations(*MIGRATIONS)
                .build()
                .also { instance = it }
        }
    }
}
