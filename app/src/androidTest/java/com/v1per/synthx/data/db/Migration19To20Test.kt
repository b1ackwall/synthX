package com.v1per.synthx.data.db

import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.v1per.synthx.data.backup.BackupSnapshotValidator
import com.v1per.synthx.data.db.MigrationTestSupport.columnNames
import com.v1per.synthx.data.db.MigrationTestSupport.readRows
import com.v1per.synthx.data.db.MigrationTestSupport.singleInt
import com.v1per.synthx.data.db.MigrationTestSupport.strings
import com.v1per.synthx.ui.testing.TestTimeouts
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 19->20 lets `listen_history` hold plays imported from sXmic: a `delivery_id` column, a unique
 * (song_id, spotify_track_uri, ended_at) index and an index on `delivery_id`. Purely additive: every v19 row keeps
 * every value exactly (compared as SQL literals, so types too) and gets a null delivery ID, synthX's own plays (null
 * Spotify track) never conflict with each other, and the other tables are untouched.
 */
@RunWith(AndroidJUnit4::class)
class Migration19To20Test {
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

    private fun databaseName(label: String) = "migration-19-20-$label-${UUID.randomUUID()}.db".also(names::add)

    @Test
    fun migrationAddsTheDeliveryColumnAndIndexesAndKeepsEveryRow() {
        val name = databaseName("rows")
        val before = helper.createDatabase(name, 19).use { database ->
            seedV19(database)
            database.literalRows() to KEPT_TABLES.associateWith { database.readRows(it, orderBy = "rowid") }
        }

        helper.runMigrationsAndValidate(name, 20, true, MIGRATION_19_20).use { database ->
            assertEquals(V19_HISTORY_COLUMNS + "delivery_id", database.columnNames("listen_history"))
            assertEquals("every v19 row, value for value", before.first, database.literalRows())
            assertEquals(
                "no row has a delivery",
                0,
                database.singleInt("SELECT COUNT(*) FROM listen_history WHERE delivery_id IS NOT NULL"),
            )
            assertEquals(
                listOf(
                    "index_listen_history_delivery_id",
                    "index_listen_history_ended_at",
                    "index_listen_history_song_id",
                    "index_listen_history_song_id_spotify_track_uri_ended_at",
                ),
                database.strings(
                    "SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'listen_history' " +
                        "AND name LIKE 'index_%' ORDER BY name",
                ),
            )
            assertEquals(
                "only the imported-play index is unique",
                listOf("index_listen_history_song_id_spotify_track_uri_ended_at"),
                database.strings(
                    "SELECT name FROM pragma_index_list('listen_history') WHERE \"unique\" = 1 " +
                        "AND name LIKE 'index_%'",
                ),
            )
            KEPT_TABLES.forEach { table ->
                assertEquals(table, before.second.getValue(table), database.readRows(table, orderBy = "rowid"))
            }
        }
    }

    @Test
    fun theUniqueIndexRefusesASecondImportedPlayButNeverSynthXsOwn() {
        val name = databaseName("unique")
        helper.createDatabase(name, 19).use(::seedV19)

        helper.runMigrationsAndValidate(name, 20, true, MIGRATION_19_20).use { database ->
            // Own plays: a null Spotify track, so two with the same song and end time are both kept.
            database.execSQL(OWN_PLAY, arrayOf<Any?>(SONG_A, 7000))
            database.execSQL(OWN_PLAY, arrayOf<Any?>(SONG_A, 7000))
            assertThrows(SQLiteConstraintException::class.java) {
                database.execSQL(IMPORTED_PLAY, arrayOf<Any?>(SONG_A, 5000, URI_1, "h_AAAAAAAAAAAA"))
            }
            database.execSQL(
                "INSERT OR IGNORE INTO listen_history (song_id, ended_at, ms_played, reason_start, reason_end, " +
                    "shuffle, skipped, spotify_track_uri, play_source, source_id, delivery_id) VALUES " +
                    "(?, 5000, 1, 'unknown', 'unknown', 0, 1, ?, NULL, NULL, 'h_AAAAAAAAAAAA')",
                arrayOf<Any?>(SONG_A, URI_1),
            )
            // The same track and time on another song is another play.
            database.execSQL(IMPORTED_PLAY, arrayOf<Any?>(SONG_B, 5000, URI_1, "h_AAAAAAAAAAAA"))
            assertEquals(
                SEEDED_ROWS + 3,
                database.singleInt("SELECT COUNT(*) FROM listen_history"),
            )
        }
    }

    @Test
    fun standaloneBuilderMigratesAV19CandidateToCurrent() {
        val name = databaseName("standalone")
        helper.createDatabase(name, 19).use(::seedV19)

        val standalone = SynthXDatabase.createStandalone(context, name)
        try {
            standalone.openHelper.writableDatabase
        } finally {
            standalone.close()
        }

        val validated = BackupSnapshotValidator.validate(context.getDatabasePath(name), migrationSnapshot = false)
        assertEquals(SynthXDatabase.VERSION, validated.schema.userVersion)
    }

    /** listen_history's v19 columns as SQL literals (`quote`), so a changed type shows as well as a changed value. */
    private fun SupportSQLiteDatabase.literalRows(): List<String?> = strings(
        "SELECT " + V19_HISTORY_COLUMNS.joinToString(" || '|' || ") { "quote($it)" } +
            " FROM listen_history ORDER BY id",
    )

    /** Two songs, a playlist, a cursor, two own plays with the same end time and an imported-looking play. */
    private fun seedV19(database: SupportSQLiteDatabase) {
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
            "INSERT INTO playback_cursor (id, current_slot_id, position_ms, shuffle_enabled, repeat_mode, " +
                "shuffle_reordered, queue_customized, current_queue_position, play_source, source_id) VALUES " +
                "(0, NULL, 4321, 1, 2, 0, 0, NULL, 'album', 'album-1')",
        )
        database.execSQL(
            "INSERT INTO listen_history (song_id, ended_at, ms_played, reason_start, reason_end, shuffle, skipped, " +
                "spotify_track_uri, play_source, source_id) VALUES " +
                "(?, 1000, 20000, 'clickrow', 'trackdone', 0, 0, NULL, 'album', 'album-1'), " +
                "(?, 1000, 3000, 'fwdbtn', 'fwdbtn', 1, 1, NULL, NULL, NULL), " +
                "('not-in-library', 2000, 5000, 'backbtn', 'unknown', 1, 1, NULL, 'playlist', 'p1'), " +
                "(?, 5000, 215000, 'trackdone', 'trackdone', 0, 0, ?, NULL, NULL)",
            arrayOf<Any?>(SONG_A, SONG_A, SONG_A, URI_1),
        )
    }

    private companion object {
        const val SONG_A = "song-a"
        const val SONG_B = "song-b"
        const val URI_1 = "spotify:track:InventedTrackNumber001"
        const val SEEDED_ROWS = 4
        const val OWN_PLAY =
            "INSERT INTO listen_history (song_id, ended_at, ms_played, reason_start, reason_end, shuffle, skipped, " +
                "spotify_track_uri, play_source, source_id, delivery_id) VALUES " +
                "(?, ?, 30000, 'clickrow', 'trackdone', 0, 0, NULL, NULL, NULL, NULL)"
        const val IMPORTED_PLAY =
            "INSERT INTO listen_history (song_id, ended_at, ms_played, reason_start, reason_end, shuffle, skipped, " +
                "spotify_track_uri, play_source, source_id, delivery_id) VALUES " +
                "(?, ?, 1000, 'unknown', 'unknown', 0, 1, ?, NULL, NULL, ?)"
        val KEPT_TABLES = listOf("songs", "playlists", "playlist_songs", "playback_cursor")
        val V19_HISTORY_COLUMNS = listOf(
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
        )
    }
}
