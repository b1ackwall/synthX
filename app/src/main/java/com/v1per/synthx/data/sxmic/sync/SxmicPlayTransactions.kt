package com.v1per.synthx.data.sxmic.sync

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Query
import androidx.room.Upsert
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

/** What a delivery of plays or an undo is about and did, by this phone's own numbers; stored with its transaction. */
data class SxmicPlayCounts(
    /** The delivery that was added, or undone: it links the two transactions. */
    @ColumnInfo(name = "delivery_id") val deliveryId: String,
    /** The plays the computer asked to add or remove. */
    @ColumnInfo(name = "asked") val asked: Int = 0,
    /** When the computer made the delivery, if it said; of an undo only. */
    @ColumnInfo(name = "delivered_at") val deliveredAt: Long? = null,
    @ColumnInfo(name = "added") val added: Int? = null,
    @ColumnInfo(name = "present") val present: Int? = null,
    @ColumnInfo(name = "removed") val removed: Int? = null,
)

/** What a delivery or an undo did to one song, per service; [title] and [artist] are text as of then. */
@Entity(tableName = "play_songs", primaryKeys = ["transaction_id", "song_id", "service"])
data class SxmicPlaySongEntity(
    @ColumnInfo(name = "transaction_id") val transactionId: String,
    @ColumnInfo(name = "song_id") val songId: String,
    @ColumnInfo(name = "service") val service: String,
    @ColumnInfo(name = "title") val title: String?,
    @ColumnInfo(name = "artist") val artist: String?,
    @ColumnInfo(name = "added") val added: Int = 0,
    @ColumnInfo(name = "present") val present: Int = 0,
    @ColumnInfo(name = "removed") val removed: Int = 0,
)

/** One service's plays of a transaction. */
data class SxmicServicePlays(val service: String, val added: Int, val present: Int, val removed: Int)

/** The results per song of deliveries and undos. */
@Dao
interface SxmicPlayTransactionDao {
    @Upsert
    suspend fun putSongs(songs: List<SxmicPlaySongEntity>)

    @Query(
        "SELECT service, SUM(added) AS added, SUM(present) AS present, SUM(removed) AS removed FROM play_songs " +
            "WHERE transaction_id = :id GROUP BY service",
    )
    fun watchServices(id: String): Flow<List<SxmicServicePlays>>

    /** Every row of the first [limit] songs, in the same order as on the computer. */
    @Query(
        "SELECT * FROM play_songs WHERE transaction_id = :id AND song_id IN (SELECT song_id FROM play_songs " +
            "WHERE transaction_id = :id GROUP BY song_id " +
            "ORDER BY MIN(title) IS NULL, MIN(title) COLLATE NOCASE, song_id LIMIT :limit) " +
            "ORDER BY title IS NULL, title COLLATE NOCASE, song_id",
    )
    fun watchSongs(id: String, limit: Int): Flow<List<SxmicPlaySongEntity>>

    /**
     * When the delivery of [id] was undone, or the one that [id] undid was added; null when this phone has no record of
     * that. An undo that removed nothing is not the one that counts.
     */
    @Query(
        "SELECT other.finished_at FROM transactions AS me JOIN transactions AS other " +
            "ON other.plays_delivery_id = me.plays_delivery_id AND other.type != me.type " +
            "WHERE me.transaction_id = :id AND other.state = 'success' " +
            "AND (other.type = 'add_plays' OR other.plays_removed > 0) ORDER BY other.finished_at DESC LIMIT 1",
    )
    fun watchLink(id: String): Flow<Long?>
}

/** Version 3 adds what deliveries of plays and undos record; every other row stays as it is. */
internal val SXMIC_TRANSACTIONS_2_3 = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        for ((column, type) in COLUMNS) db.execSQL("ALTER TABLE `transactions` ADD COLUMN `plays_$column` $type")
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `play_songs` (`transaction_id` TEXT NOT NULL, `song_id` TEXT NOT NULL, " +
                "`service` TEXT NOT NULL, `title` TEXT, `artist` TEXT, `added` INTEGER NOT NULL, " +
                "`present` INTEGER NOT NULL, `removed` INTEGER NOT NULL, " +
                "PRIMARY KEY(`transaction_id`, `song_id`, `service`))",
        )
    }
}

private val COLUMNS = listOf(
    "delivery_id" to "TEXT",
    "asked" to "INTEGER",
    "delivered_at" to "INTEGER",
    "added" to "INTEGER",
    "present" to "INTEGER",
    "removed" to "INTEGER",
)
