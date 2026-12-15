package com.v1per.synthx.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import com.v1per.synthx.data.backup.DatabaseStartupGate
import com.v1per.synthx.data.backup.RestoreStartup

@Database(
    entities = [
        SongEntity::class,
        ArtistEntity::class,
        AlbumEntity::class,
        SongArtistEntity::class,
        PlaylistGroupEntity::class,
        PlaylistEntity::class,
        PlaylistSongEntity::class,
        QueueItemEntity::class,
        BaselineQueueItemEntity::class,
        PlaybackCursorEntity::class,
        PendingCleanupEntity::class,
        ListenHistoryEntity::class,
    ],
    version = 20,
    exportSchema = true,
)
abstract class SynthXDatabase : RoomDatabase() {

    abstract fun songDao(): SongDao
    abstract fun artistDao(): ArtistDao
    abstract fun albumDao(): AlbumDao
    abstract fun songArtistDao(): SongArtistDao
    abstract fun playlistDao(): PlaylistDao
    abstract fun queueDao(): QueueDao
    abstract fun pendingCleanupDao(): PendingCleanupDao
    abstract fun listenHistoryDao(): ListenHistoryDao

    companion object {
        /** Must track the `version` in the @Database annotation above. */
        const val VERSION = 20

        const val DB_NAME = "synthx.db"

        @Volatile private var INSTANCE: SynthXDatabase? = null

        // MIGRATION_1_2 through MIGRATION_7_8 live in SynthXLegacyMigrations.kt, MIGRATION_8_9 onward in
        // SynthXMigrations.kt.

        /**
         * The canonical migration chain, in order. Single source of truth for every Room
         * builder in this file — the live singleton in [getOrCreate] and the offline
         * restore candidate in [createStandalone] must migrate identically, so neither
         * builds its own list. Append new migrations here and nowhere else.
         *
         * MIGRATION_2_3 and MIGRATION_3_4 wiped song-derived data for hash-strategy and
         * artist-splitting changes before this app held real user data. MIGRATION_6_7 drops
         * the listen_history table and the two never-written songs columns verified and
         * verified_at. MIGRATION_11_12 recreates the two transient queue-order tables empty
         * because old rows have no stable slot id, and rebuilds playback_cursor with its slot id
         * NULL (position and shuffle/repeat are kept); the library and playlist data are
         * preserved. MIGRATION_15_16 merges albums whose
         * titles match ignoring case and that share a derived primary artist: it repoints their
         * songs to the surviving row, fills that row's missing year or art from a duplicate,
         * then deletes the duplicate album rows. Destructive treatment must remain an explicit
         * exception going forward: this app manages a large library built from years of hand
         * curation, with no external backup of future changes beyond what this app itself
         * provides. A migration that deletes or overwrites existing data with no backfill
         * path is an exceptional, deliberately and carefully reviewed decision — never
         * routine practice.
         * See CLAUDE.md's Architecture section for the full pre-migration checklist.
         */
        internal val ALL_MIGRATIONS: Array<Migration> = arrayOf(
            MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6,
            MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11,
            MIGRATION_11_12, MIGRATION_12_13, MIGRATION_13_14, MIGRATION_14_15,
            MIGRATION_15_16, MIGRATION_16_17, MIGRATION_17_18, MIGRATION_18_19, MIGRATION_19_20,
        )

        fun getInstance(context: Context): SynthXDatabase {
            // Fail closed synchronously. Callers must asynchronously await DatabaseStartupGate;
            // this factory never blocks a main thread on SAF and never opens Room prematurely.
            DatabaseStartupGate.requireReady()
            RestoreStartup.requireNormal()
            return getOrCreate(context)
        }

        /**
         * The startup gate's own access, used to force a pending migration to actually run (and
         * be validated) before [DatabaseStartupGate] grants process-wide readiness. Deliberately
         * skips [DatabaseStartupGate.requireReady] — calling it here, from inside the gate that
         * readiness depends on, would always throw.
         */
        internal fun getInstanceForMigrationGate(context: Context): SynthXDatabase {
            RestoreStartup.requireNormal()
            return getOrCreate(context)
        }

        /** Restore-owned access after normal admission has closed but before Room is closed. */
        internal fun getInstanceForRestore(context: Context): SynthXDatabase {
            DatabaseStartupGate.requireReady()
            RestoreStartup.await()
            check(
                com.v1per.synthx.data.backup.RestoreCoordinator.currentMode() ==
                    com.v1per.synthx.data.backup.RestoreCoordinator.Mode.RESTORE_PREPARING,
            ) { "Restore-internal Room access requires restore preparation ownership" }
            return getOrCreate(context)
        }

        private fun getOrCreate(context: Context): SynthXDatabase = INSTANCE ?: synchronized(this) {
            INSTANCE ?: Room.databaseBuilder(
                context.applicationContext,
                SynthXDatabase::class.java,
                DB_NAME,
            )
                .addMigrations(*ALL_MIGRATIONS)
                .build()
                .also { INSTANCE = it }
        }

        /** Builds an isolated Room instance for an offline restore candidate, never the singleton. */
        internal fun createStandalone(context: Context, databaseName: String): SynthXDatabase {
            require(databaseName != DB_NAME) {
                "Standalone Room instances cannot target the live database name"
            }
            return Room.databaseBuilder(
                context.applicationContext,
                SynthXDatabase::class.java,
                databaseName,
            )
                .addMigrations(*ALL_MIGRATIONS)
                .build()
        }

        /**
         * Closes the database and drops the singleton so the next [getInstance] rebuilds it.
         *
         * Only safe when nothing else is going to touch the old handle — every repository
         * and ViewModel built before this call still holds DAOs bound to the closed
         * instance and will throw on use. The restore flow therefore terminates the
         * process immediately afterwards rather than trying to keep the session alive.
         */
        fun closeInstance() {
            synchronized(this) {
                INSTANCE?.close()
                INSTANCE = null
            }
        }
    }
}
