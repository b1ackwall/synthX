package com.v1per.synthx.data.sxmic.sync

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.v1per.synthx.data.sxmic.SxmicJob
import com.v1per.synthx.data.sxmic.TransactionCountsWire
import kotlinx.coroutines.flow.Flow

/** How far a transfer or delivery of vectors got, by the computer's numbers; stored with its transaction. */
data class SxmicJobCounts(
    /** Every song of the job. */
    @ColumnInfo(name = "songs") val songs: Int = 0,
    @ColumnInfo(name = "to_receive") val toReceive: Int = 0,
    /** Songs whose SHA-256 and song ID the computer compared. */
    @ColumnInfo(name = "received") val received: Int = 0,
    @ColumnInfo(name = "received_bytes") val receivedBytes: Long = 0,
    @ColumnInfo(name = "to_compute") val toCompute: Int = 0,
    @ColumnInfo(name = "computed") val computed: Int = 0,
    @ColumnInfo(name = "failed") val failed: Int = 0,
    /** No longer on this phone. */
    @ColumnInfo(name = "skipped") val skipped: Int = 0,
    /** Left out for another reason. */
    @ColumnInfo(name = "unsent") val unsent: Int = 0,
    /** The vectors that go to this phone. */
    @ColumnInfo(name = "vectors") val vectors: Int = 0,
    /** The vectors this phone checked, stored and confirmed. */
    @ColumnInfo(name = "on_phone") val onPhone: Int = 0,
) {
    /** The songs that should have a vector here: all but those no longer on this phone. */
    val wanted: Int get() = songs - skipped

    /** The same job as the computer says of it now. It counts skipped songs, [leftOutBytes], among the sent ones. */
    fun after(job: SxmicJob, leftOutBytes: Long = 0): SxmicJobCounts {
        val leftOut = skipped + unsent
        return copy(
            songs = maxOf(songs, job.deliverVectors.toCount()),
            toReceive = job.uploadSongs.toCount(),
            received = (job.uploadDoneSongs.toCount() - leftOut).coerceAtLeast(0),
            receivedBytes = (job.uploadDoneBytes - leftOutBytes).coerceAtLeast(0),
            toCompute = (job.uploadSongs.toCount() - leftOut).coerceAtLeast(0),
            computed = job.computeDone.toCount(),
            failed = job.computeFailed.toCount(),
            vectors = job.deliverVectors.toCount(),
            onPhone = job.deliverAcked.toCount(),
        )
    }

    internal fun after(wire: TransactionCountsWire) = copy(
        songs = wire.songs,
        toReceive = wire.toReceive,
        received = wire.received,
        receivedBytes = wire.receivedBytes ?: receivedBytes,
        toCompute = wire.toCompute,
        computed = wire.computed,
        failed = wire.failed,
        skipped = wire.skipped,
        unsent = wire.unsent,
        vectors = wire.vectors,
        onPhone = wire.onPhone,
    )

    private fun Long.toCount(): Int = coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
}

/** What this phone knows of one song of a job, the later the further. */
enum class SxmicSongStep(val wire: String) {
    RECEIVED("received"),
    SKIPPED("skipped"),
    FAILED("failed"),
    ON_PHONE("on_phone"),
    ;

    companion object {
        fun fromWire(value: String): SxmicSongStep? = entries.firstOrNull { it.wire == value }
    }
}

/** One song of a job; [title] and [artist] are text as of then, null when the song was gone already. */
@Entity(tableName = "job_songs", primaryKeys = ["transaction_id", "song_id"])
data class SxmicJobSongEntity(
    @ColumnInfo(name = "transaction_id") val transactionId: String,
    @ColumnInfo(name = "song_id") val songId: String,
    @ColumnInfo(name = "title") val title: String?,
    @ColumnInfo(name = "artist") val artist: String?,
    @ColumnInfo(name = "size") val size: Long?,
    /** A [SxmicSongStep]. */
    @ColumnInfo(name = "step") val step: String,
    /** Why it failed or was skipped, as the protocol names it. */
    @ColumnInfo(name = "reason") val reason: String? = null,
)

/** One line of a job's timeline, by this phone's clock. */
@Entity(tableName = "job_events", primaryKeys = ["transaction_id", "position"])
data class SxmicJobEventEntity(
    @ColumnInfo(name = "transaction_id") val transactionId: String,
    @ColumnInfo(name = "position") val position: Int,
    @ColumnInfo(name = "at") val at: Long,
    /** A [SxmicJobEvent]. */
    @ColumnInfo(name = "event") val event: String,
    @ColumnInfo(name = "reason") val reason: String? = null,
    /** How often the same interruption came back within a short time. */
    @ColumnInfo(name = "times") val times: Int = 1,
)

/** The songs and timelines of transfers and deliveries. */
@Dao
interface SxmicJobTransactionDao {
    @Upsert
    suspend fun putSongs(songs: List<SxmicJobSongEntity>)

    @Query("SELECT * FROM job_songs WHERE transaction_id = :id AND song_id IN (:songIds)")
    suspend fun songsOf(id: String, songIds: List<String>): List<SxmicJobSongEntity>

    /** A job that succeeded has every vector on this phone, also those of which no step was written. */
    @Query("UPDATE job_songs SET step = 'on_phone' WHERE transaction_id = :id AND step = 'received'")
    suspend fun allOnPhone(id: String)

    @Query(
        "SELECT COUNT(*) FROM job_songs WHERE transaction_id = :id AND step = 'skipped' " +
            "AND (reason IS 'missing') = :missing",
    )
    suspend fun skipped(id: String, missing: Boolean): Int

    /** The size of the songs that were left out. */
    @Query("SELECT COALESCE(SUM(size), 0) FROM job_songs WHERE transaction_id = :id AND step = 'skipped'")
    suspend fun skippedBytes(id: String): Long

    @Query("SELECT * FROM job_events WHERE transaction_id = :id ORDER BY position")
    suspend fun events(id: String): List<SxmicJobEventEntity>

    @Query("DELETE FROM job_events WHERE transaction_id = :id")
    suspend fun clearEvents(id: String)

    @Insert
    suspend fun addEvents(events: List<SxmicJobEventEntity>)

    @Transaction
    suspend fun replaceEvents(id: String, events: List<SxmicJobEventEntity>) {
        clearEvents(id)
        addEvents(events)
    }

    @Query("SELECT * FROM job_events WHERE transaction_id = :id ORDER BY position")
    fun watchEvents(id: String): Flow<List<SxmicJobEventEntity>>

    /** The failed and skipped songs, or all of them, in the same order as on the computer. */
    @Query(
        "SELECT * FROM job_songs WHERE transaction_id = :id AND (:all OR step IN ('failed', 'skipped')) " +
            "ORDER BY title IS NULL, title COLLATE NOCASE, song_id LIMIT :limit",
    )
    fun watchSongs(id: String, all: Boolean, limit: Int): Flow<List<SxmicJobSongEntity>>
}

/** Version 2 adds what transfers and deliveries record; the library info rows stay as they are. */
internal val SXMIC_TRANSACTIONS_1_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        for (column in COLUMNS) db.execSQL("ALTER TABLE `transactions` ADD COLUMN `job_$column` INTEGER")
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `job_songs` (`transaction_id` TEXT NOT NULL, `song_id` TEXT NOT NULL, " +
                "`title` TEXT, `artist` TEXT, `size` INTEGER, `step` TEXT NOT NULL, `reason` TEXT, " +
                "PRIMARY KEY(`transaction_id`, `song_id`))",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `job_events` (`transaction_id` TEXT NOT NULL, `position` INTEGER NOT NULL, " +
                "`at` INTEGER NOT NULL, `event` TEXT NOT NULL, `reason` TEXT, `times` INTEGER NOT NULL, " +
                "PRIMARY KEY(`transaction_id`, `position`))",
        )
    }
}

private val COLUMNS = listOf(
    "songs", "to_receive", "received", "received_bytes", "to_compute", "computed", "failed", "skipped", "unsent",
    "vectors", "on_phone",
)
