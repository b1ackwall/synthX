package com.v1per.synthx.data.sxmic.sync

import android.content.Context
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Update
import androidx.room.migration.Migration
import kotlinx.coroutines.flow.Flow
import java.io.File

/**
 * One sync with one computer, under its request's ID, which the computer uses too. [computerId] is the SHA-256 of the
 * computer's certificate, so the rows are found again after a new pairing. Times are UTC milliseconds by this phone's
 * clock. Counts only: the songs and the timeline of a transfer or delivery are in tables of their own.
 */
@Entity(tableName = "transactions", indices = [Index(value = ["computer_id", "asked_at"])])
data class SxmicTransactionEntity(
    @PrimaryKey @ColumnInfo(name = "transaction_id") val id: String,
    @ColumnInfo(name = "type") val type: String,
    @ColumnInfo(name = "computer_id") val computerId: String,
    /** The names as they were then; the computer's is null when it sent none. */
    @ColumnInfo(name = "computer_name") val computerName: String?,
    @ColumnInfo(name = "phone_name") val phoneName: String,
    /** A [SxmicTransactionState]; changed by [movedTo] only. */
    @ColumnInfo(name = "state") val state: String,
    /** The protocol's reason code, if any. */
    @ColumnInfo(name = "reason") val reason: String? = null,
    /** `phone` or `computer`. */
    @ColumnInfo(name = "cancelled_by") val cancelledBy: String? = null,
    /** `user` or `always`. */
    @ColumnInfo(name = "accepted_by") val acceptedBy: String? = null,
    @ColumnInfo(name = "asked_at") val askedAt: Long,
    /** When the computer stops waiting for an answer. */
    @ColumnInfo(name = "expires_at") val expiresAt: Long? = null,
    @ColumnInfo(name = "accepted_at") val acceptedAt: Long? = null,
    @ColumnInfo(name = "finished_at") val finishedAt: Long? = null,
    @ColumnInfo(name = "songs") val songs: Int? = null,
    @ColumnInfo(name = "missing") val missing: Int? = null,
    @ColumnInfo(name = "covers_sent") val coversSent: Int? = null,
    /** The covers the computer already had. */
    @ColumnInfo(name = "covers_held") val coversHeld: Int? = null,
    /** Of a transfer or a delivery of vectors only. */
    @Embedded(prefix = "job_") val job: SxmicJobCounts? = null,
    /** Of a delivery of plays or an undo only. */
    @Embedded(prefix = "plays_") val plays: SxmicPlayCounts? = null,
) {
    /** A state this version does not know counts as unconfirmed. */
    val current: SxmicTransactionState
        get() = SxmicTransactionState.fromWire(state) ?: SxmicTransactionState.UNCONFIRMED
}

/** In the state [after] with [change] applied, or null when [SxmicTransactionRules] forbid it. */
internal fun SxmicTransactionEntity.movedTo(
    after: SxmicTransactionState,
    change: SxmicTransactionEntity.() -> SxmicTransactionEntity = { this },
): SxmicTransactionEntity? =
    if (SxmicTransactionRules.mayChange(type, current, after)) change().copy(state = after.wire) else null

@Dao
interface SxmicTransactionDao {
    /** Leaves a row that is there already as it is. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(row: SxmicTransactionEntity)

    @Update
    suspend fun update(row: SxmicTransactionEntity)

    @Query("SELECT * FROM transactions WHERE transaction_id = :id")
    suspend fun read(id: String): SxmicTransactionEntity?

    @Query("SELECT * FROM transactions WHERE state = :state")
    suspend fun inState(state: String): List<SxmicTransactionEntity>

    /** What a computer may still have to settle, the newest first. */
    @Query(
        "SELECT * FROM transactions WHERE computer_id = :computerId " +
            "AND state IN ('waiting', 'running', 'paused', 'unconfirmed') " +
            "ORDER BY asked_at DESC LIMIT :limit",
    )
    suspend fun unsettled(computerId: String, limit: Int): List<SxmicTransactionEntity>

    /** A computer's transactions: the open ones first, then the newest first. */
    @Query(
        "SELECT * FROM transactions WHERE computer_id = :computerId " +
            "ORDER BY state IN ('waiting', 'running', 'paused') DESC, asked_at DESC, rowid DESC LIMIT :limit",
    )
    fun newest(computerId: String, limit: Int): Flow<List<SxmicTransactionEntity>>
}

/**
 * The phone's record of its syncs with sXmic computers, in its own file ([FILE_NAME]) in noBackupFilesDir, like the
 * pairings: never part of a backup or a device transfer, and apart from the synthX database. Nothing deletes a row.
 *
 * Outside RestoreCoordinator's admission by design: a restore never reads or replaces this file.
 */
@Database(
    entities = [
        SxmicTransactionEntity::class,
        SxmicJobSongEntity::class,
        SxmicJobEventEntity::class,
        SxmicPlaySongEntity::class,
    ],
    version = SxmicTransactionDatabase.VERSION,
    exportSchema = true,
)
abstract class SxmicTransactionDatabase : RoomDatabase() {
    abstract fun transactionDao(): SxmicTransactionDao

    abstract fun jobDao(): SxmicJobTransactionDao

    abstract fun playDao(): SxmicPlayTransactionDao

    companion object {
        const val VERSION = 3
        const val FILE_NAME = "sxmic_transactions.db"

        /** This database's own migration chain. */
        val MIGRATIONS: Array<Migration> = arrayOf(SXMIC_TRANSACTIONS_1_2, SXMIC_TRANSACTIONS_2_3)

        @Volatile private var instance: SxmicTransactionDatabase? = null

        fun fileOf(context: Context): File = File(context.noBackupFilesDir, FILE_NAME)

        fun getInstance(context: Context): SxmicTransactionDatabase = instance ?: synchronized(this) {
            instance ?: open(context.applicationContext, fileOf(context)).also { instance = it }
        }

        internal fun open(context: Context, file: File): SxmicTransactionDatabase =
            Room.databaseBuilder(context, SxmicTransactionDatabase::class.java, file.path)
                .addMigrations(*MIGRATIONS)
                .build()
    }
}
