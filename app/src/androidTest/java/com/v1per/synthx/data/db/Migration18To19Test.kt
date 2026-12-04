package com.v1per.synthx.data.db

import android.content.Context
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.v1per.synthx.data.backup.BackupSnapshotValidator
import com.v1per.synthx.data.db.MigrationTestSupport.columnNames
import com.v1per.synthx.data.db.MigrationTestSupport.foreignKeyViolations
import com.v1per.synthx.data.db.MigrationTestSupport.readRows
import com.v1per.synthx.data.db.MigrationTestSupport.singleInt
import com.v1per.synthx.data.db.MigrationTestSupport.strings
import com.v1per.synthx.ui.testing.TestTimeouts
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 18->19 adds `listen_history` (no foreign key to songs) and the saved queue's play source and
 * source id to `playback_cursor`. Purely additive: every v18 row survives unchanged, history starts
 * empty and the saved queue has no source.
 */
@RunWith(AndroidJUnit4::class)
class Migration18To19Test {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.device()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val names = mutableSetOf<String>()

    @get:Rule val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        SynthXDatabase::class.java,
        emptyList(),
        FrameworkSQLiteOpenHelperFactory(),
    )

    @After fun tearDown() = names.forEach(context::deleteDatabase)

    private fun databaseName(label: String) = "migration-18-19-$label-${UUID.randomUUID()}.db".also(names::add)

    @Test
    fun migrationAddsTheHistoryTableAndTheSourceAndKeepsEveryRow() {
        val name = databaseName("rows")
        val before = helper.createDatabase(name, 18).use { database ->
            seedV18(database)
            KEPT_TABLES.associateWith { database.readRows(it, orderBy = ORDER_BY.getValue(it)) }
        }

        helper.runMigrationsAndValidate(name, 19, true, MIGRATION_18_19).use { database ->
            assertEquals(
                listOf(
                    "id",
                    "song_id",
                    "ended_at",
                    "ms_played",
                    "reason_start",
                    "reason_end",
                    "shuffle",
                    "skipped",
                    "spotify_track_uri",
                    "play_source",
                    "source_id",
                ),
                database.columnNames("listen_history"),
            )
            assertEquals(0, database.singleInt("SELECT COUNT(*) FROM listen_history"))
            assertEquals(
                listOf("index_listen_history_ended_at", "index_listen_history_song_id"),
                database.strings(
                    "SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'listen_history' " +
                        "AND name LIKE 'index_%' ORDER BY name",
                ),
            )
            assertEquals(
                listOf(
                    "id",
                    "current_slot_id",
                    "position_ms",
                    "shuffle_enabled",
                    "repeat_mode",
                    "shuffle_reordered",
                    "queue_customized",
                    "current_queue_position",
                    "play_source",
                    "source_id",
                ),
                database.columnNames("playback_cursor"),
            )
            KEPT_TABLES.forEach { table ->
                val columns = if (table == "playback_cursor") V18_CURSOR_COLUMNS else database.columnNames(table)
                assertEquals(table, before.getValue(table), database.readRows(table, columns, ORDER_BY.getValue(table)))
            }
            assertEquals(
                "the saved queue has no source",
                1,
                database.singleInt(
                    "SELECT COUNT(*) FROM playback_cursor WHERE play_source IS NULL AND source_id IS NULL",
                ),
            )
        }
    }

    @Test
    fun historyRowsNeedNoSongRowAndOutliveTheirSong() {
        val name = databaseName("no-fk")
        helper.createDatabase(name, 18).use(::seedV18)

        helper.runMigrationsAndValidate(name, 19, true, MIGRATION_18_19).use { database ->
            database.execSQL("PRAGMA foreign_keys = ON")
            database.execSQL(
                "INSERT INTO listen_history (song_id, ended_at, ms_played, reason_start, reason_end, shuffle, " +
                    "skipped, spotify_track_uri, play_source, source_id) VALUES " +
                    "(?, 1000, 20000, 'clickrow', 'trackdone', 0, 0, NULL, 'album', 'album-1'), " +
                    "('not-in-library', 2000, 5000, 'fwdbtn', 'fwdbtn', 1, 1, NULL, NULL, NULL)",
                arrayOf<Any?>(SONG_A),
            )
            database.execSQL("DELETE FROM songs WHERE id = ?", arrayOf<Any?>(SONG_A))

            assertEquals(2, database.singleInt("SELECT COUNT(*) FROM listen_history"))
            assertEquals(0, database.foreignKeyViolations())
        }
    }

    @Test
    fun aDatabaseWithoutACursorRowMigratesToo() {
        val name = databaseName("no-cursor")
        helper.createDatabase(name, 18).use { database ->
            database.execSQL(
                "INSERT INTO songs (id, title, duration, file_path, date_added) VALUES ('s', 'S', 1, '/s', 1)",
            )
        }

        helper.runMigrationsAndValidate(name, 19, true, MIGRATION_18_19).use { database ->
            assertEquals(0, database.singleInt("SELECT COUNT(*) FROM playback_cursor"))
            assertEquals(0, database.singleInt("SELECT COUNT(*) FROM listen_history"))
        }
    }

    @Test
    fun standaloneBuilderMigratesAV18CandidateToCurrent() {
        val name = databaseName("standalone")
        helper.createDatabase(name, 18).use(::seedV18)

        val standalone = SynthXDatabase.createStandalone(context, name)
        try {
            standalone.openHelper.writableDatabase
        } finally {
            standalone.close()
        }

        val validated = BackupSnapshotValidator.validate(context.getDatabasePath(name), migrationSnapshot = false)
        assertEquals(SynthXDatabase.VERSION, validated.schema.userVersion)
    }

    /** Two songs, a playlist holding one, a saved queue and a full v18 cursor. */
    private fun seedV18(database: SupportSQLiteDatabase) {
        database.execSQL(
            "INSERT INTO songs (id, title, duration, file_path, date_added) VALUES (?, 'A', 1000, '/a.flac', 1), " +
                "(?, 'B', 1000, '/b.flac', 1)",
            arrayOf<Any?>(SONG_A, SONG_B),
        )
        database.execSQL(
            "INSERT INTO playlists (id, name, position, created_at, updated_at) VALUES ('p1', 'Mix', 0, 1, 1)",
        )
        database.execSQL(
            "INSERT INTO playlist_songs (playlist_id, song_id, position, added_at) VALUES ('p1', ?, 0, 1)",
            arrayOf<Any?>(SONG_B),
        )
        database.execSQL(
            "INSERT INTO queue_items (slot_id, position, song_id, extra_kind, extra_sequence) VALUES " +
                "('slot-1', 0, ?, NULL, NULL), ('slot-2', 1, ?, 1, 4)",
            arrayOf<Any?>(SONG_B, SONG_A),
        )
        database.execSQL(
            "INSERT INTO queue_baseline_items (slot_id, position, song_id) VALUES ('slot-1', 0, ?)",
            arrayOf<Any?>(SONG_B),
        )
        database.execSQL(
            "INSERT INTO playback_cursor (id, current_slot_id, position_ms, shuffle_enabled, repeat_mode, " +
                "shuffle_reordered, queue_customized, current_queue_position) VALUES (0, 'slot-2', 4321, 1, 2, 1, 1, 1)",
        )
    }

    private companion object {
        const val SONG_A = "song-a"
        const val SONG_B = "song-b"
        val KEPT_TABLES = listOf("songs", "playlist_songs", "queue_items", "queue_baseline_items", "playback_cursor")
        val ORDER_BY = mapOf(
            "songs" to "id",
            "playlist_songs" to "position",
            "queue_items" to "position",
            "queue_baseline_items" to "position",
            "playback_cursor" to "id",
        )
        val V18_CURSOR_COLUMNS = listOf(
            "id",
            "current_slot_id",
            "position_ms",
            "shuffle_enabled",
            "repeat_mode",
            "shuffle_reordered",
            "queue_customized",
            "current_queue_position",
        )
    }
}
