package com.v1per.synthx.data.sxmic.sync

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.v1per.synthx.data.db.ArtistEntity
import com.v1per.synthx.data.db.SynthXDatabase
import com.v1per.synthx.ui.testing.TestTimeouts
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/**
 * The database of transactions on a device: the exported schema is what Room builds, an update from version 1 keeps
 * every library info record as it was, it is created in
 * noBackupFilesDir next to an existing synthX database that keeps its version and content, and its queries list, order
 * and keep apart. Uses its own files, never the app's.
 */
@RunWith(AndroidJUnit4::class)
class SxmicTransactionDatabaseInstrumentedTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.device()

    @get:Rule val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        SxmicTransactionDatabase::class.java,
        emptyList(),
        FrameworkSQLiteOpenHelperFactory(),
    )

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val name = "sxmic-transactions-test-${UUID.randomUUID()}.db"
    private val mainName = "main-$name"
    private val file = File(context.noBackupFilesDir, name)
    private var database = SxmicTransactionDatabase.open(context, file)
    private val dao get() = database.transactionDao()

    @After fun tearDown() {
        database.close()
        SQLiteDatabase.deleteDatabase(file)
        context.deleteDatabase(name)
        context.deleteDatabase(mainName)
    }

    private fun row(id: String, askedAt: Long, state: String = "success", computer: String = "computer-a") =
        SxmicTransactionEntity(
            id = id,
            type = "library_info",
            computerId = computer,
            computerName = "Example PC",
            phoneName = "Example phone",
            state = state,
            askedAt = askedAt,
        )

    /** Room refuses a file whose schema is not its own, and this one is built from the exported schema alone. */
    @Test fun theExportedSchemaIsWhatRoomBuilds() = runBlocking {
        helper.createDatabase(name, SxmicTransactionDatabase.VERSION).close()
        val exported = SxmicTransactionDatabase.open(context, context.getDatabasePath(name))
        try {
            exported.transactionDao().insert(row("r_1", askedAt = 1))
            assertEquals("success", exported.transactionDao().read("r_1")?.state)
        } finally {
            exported.close()
        }
    }

    /** The file that synthX with version 1 left, with every kind of row: Room opens it, and nothing in it changed. */
    @Test fun anUpdateFromVersion1KeepsTheLibraryInfoRecords() = runBlocking {
        helper.createDatabase(name, 1).use { old ->
            old.execSQL(
                "INSERT INTO transactions VALUES ('r_1', 'library_info', 'computer-a', 'Example PC', " +
                    "'Example phone', 'success', NULL, NULL, 'always', 10, 20, 30, 40, 5, 1, 2, 3)",
            )
            old.execSQL(
                "INSERT INTO transactions VALUES ('r_2', 'library_info', 'computer-a', NULL, 'Example phone', " +
                    "'cancelled', 'pc_cancelled', 'computer', NULL, 11, NULL, NULL, 41, NULL, NULL, NULL, NULL)",
            )
        }
        helper.runMigrationsAndValidate(name, 2, true, SXMIC_TRANSACTIONS_1_2).close()
        val updated = SxmicTransactionDatabase.open(context, context.getDatabasePath(name))
        try {
            assertEquals(
                SxmicTransactionEntity(
                    "r_1", "library_info", "computer-a", "Example PC", "Example phone", "success", null, null, "always",
                    10, 20, 30, 40, 5, 1, 2, 3, job = null,
                ),
                updated.transactionDao().read("r_1"),
            )
            assertEquals(listOf("r_2", "r_1"), updated.transactionDao().newest("computer-a", 9).first().map { it.id })
            val job = row(
                "r_3",
                askedAt = 50,
            ).copy(type = "stream_compute", job = SxmicJobCounts(songs = 3, onPhone = 2))
            updated.transactionDao().insert(job)
            assertEquals(job, updated.transactionDao().read("r_3"))
        } finally {
            updated.close()
        }
    }

    /** The file that synthX with version 2 left: every row stays, and deliveries of plays can be recorded. */
    @Test fun anUpdateFromVersion2KeepsEveryRecord() = runBlocking {
        helper.createDatabase(name, 2).use { old ->
            old.execSQL(
                "INSERT INTO transactions (transaction_id, type, computer_id, phone_name, state, asked_at, " +
                    "job_songs, job_on_phone) VALUES ('r_1', 'send_to_phone', 'computer-a', 'Example phone', 'success', 10, 3, 3)",
            )
            old.execSQL(
                "INSERT INTO job_songs (transaction_id, song_id, title, step) " +
                    "VALUES ('r_1', 'a', 'T', 'on_phone')",
            )
        }
        helper.runMigrationsAndValidate(name, 3, true, SXMIC_TRANSACTIONS_2_3).close()
        val updated = SxmicTransactionDatabase.open(context, context.getDatabasePath(name))
        try {
            val kept = checkNotNull(updated.transactionDao().read("r_1"))
            assertEquals(listOf("send_to_phone", 3, null), listOf(kept.type, kept.job?.onPhone, kept.plays))
            assertEquals("T", updated.jobDao().songsOf("r_1", listOf("a")).single().title)
            val plays = row("r_2", 20).copy(type = "add_plays", plays = SxmicPlayCounts("h_1", 7, null, 5, 2, 0))
            updated.transactionDao().insert(plays)
            assertEquals(plays, updated.transactionDao().read("r_2"))
        } finally {
            updated.close()
        }
    }

    @Test fun playsAreSummedPerServiceListedPerSongAndLinked() = runBlocking {
        fun delivery(id: String, type: String, state: String, finished: Long, removed: Int = 0) =
            row(id, finished, state).copy(
                type = type,
                finishedAt = finished,
                plays = SxmicPlayCounts("h_1", 7, removed = removed),
            )
        dao.insert(delivery("r_add", "add_plays", "success", 10))
        dao.insert(delivery("r_undo_failed", "undo_plays", "failed", 15))
        assertEquals(null, database.playDao().watchLink("r_add").first())
        dao.insert(delivery("r_undo", "undo_plays", "success", 20, removed = 5))
        dao.insert(delivery("r_undo_again", "undo_plays", "success", 30))
        assertEquals(20L, database.playDao().watchLink("r_add").first())
        assertEquals(10L, database.playDao().watchLink("r_undo").first())

        fun song(id: String, title: String?, service: String, added: Int, present: Int = 0) =
            SxmicPlaySongEntity("r_add", id, service, title, null, added, present)
        database.playDao().putSongs(
            listOf(
                song("a", "beta", "tidal", 1),
                song("b", "Alpha", "spotify", 2, 3),
                song("b", "Alpha", "tidal", 4),
                song("c", null, "spotify", 5),
            ),
        )
        assertEquals(
            setOf(SxmicServicePlays("spotify", 7, 3, 0), SxmicServicePlays("tidal", 5, 0, 0)),
            database.playDao().watchServices("r_add").first().toSet(),
        )
        assertEquals(listOf("b", "b", "a"), database.playDao().watchSongs("r_add", 2).first().map { it.songId })
        assertEquals("c", database.playDao().watchSongs("r_add", 9).first().last().songId)
    }

    private fun song(id: String, title: String?, step: String, reason: String? = null) =
        SxmicJobSongEntity("r_1", id, title, "Artist", 1, step, reason)

    @Test fun aJobsSongsAndTimelineAreKeptAndRead() = runBlocking {
        val jobs = database.jobDao()
        jobs.putSongs(
            listOf(
                song("a", "beta", "received"),
                song("b", "Alpha", "failed", "too_short"),
                song("c", null, "skipped", "missing"),
                song("d", "gamma", "skipped", "changed"),
            ),
        )
        jobs.putSongs(listOf(song("x", "other", "failed").copy(transactionId = "r_2")))
        assertEquals(
            listOf("b", "a", "d", "c"),
            jobs.watchSongs("r_1", all = true, limit = 10).first().map {
                it.songId
            },
        )
        assertEquals(listOf("b", "d"), jobs.watchSongs("r_1", all = false, limit = 2).first().map { it.songId })
        assertEquals(listOf(1, 1), listOf(jobs.skipped("r_1", missing = true), jobs.skipped("r_1", missing = false)))
        jobs.allOnPhone("r_1")
        assertEquals("on_phone", jobs.songsOf("r_1", listOf("a", "zzz")).single().step)
        assertEquals("failed", jobs.songsOf("r_1", listOf("b")).single().step)

        fun line(position: Int, event: String) = SxmicJobEventEntity("r_1", position, 5L, event)
        jobs.replaceEvents("r_1", listOf(line(0, "accepted"), line(1, "paused"), line(2, "resumed")))
        jobs.replaceEvents("r_1", listOf(line(0, "accepted"), line(3, "ended")))
        assertEquals(listOf("accepted", "ended"), jobs.events("r_1").map { it.event })
    }

    /** An update from a version without transactions: the main database is there already, and nothing in it changes. */
    @Test fun itIsCreatedNextToAnExistingMainDatabase() = runBlocking {
        val main = Room.databaseBuilder(context, SynthXDatabase::class.java, mainName).build()
        main.artistDao().upsertArtist(ArtistEntity("artist-1", "Invented Artist", "invented artist"))
        main.close()
        val before = mainDatabase()
        assertFalse(file.exists())

        dao.insert(row("r_1", askedAt = 1))
        assertTrue(file.exists())
        assertEquals("only in noBackupFilesDir", false, context.getDatabasePath(name).exists())
        assertEquals(before, mainDatabase())

        // It is kept when synthX starts again.
        database.close()
        database = SxmicTransactionDatabase.open(context, file)
        assertEquals("success", dao.read("r_1")?.state)
    }

    private fun mainDatabase(): List<Any> =
        SQLiteDatabase.openDatabase(context.getDatabasePath(mainName).path, null, SQLiteDatabase.OPEN_READONLY).use {
            fun names(sql: String): List<String> = it.rawQuery(sql, null).use { cursor ->
                generateSequence { if (cursor.moveToNext()) cursor.getString(0) else null }.toList()
            }
            listOf(
                it.version,
                names("SELECT name || ' ' || coalesce(sql, '') FROM sqlite_master ORDER BY name"),
                names("SELECT name FROM artists"),
            )
        }

    @Test fun theOpenOnesComeFirstThenTheNewestOfOneComputer() = runBlocking {
        dao.insert(row("r_1", askedAt = 1, state = "waiting"))
        dao.insert(row("r_2", askedAt = 2))
        dao.insert(row("r_3", askedAt = 3, state = "unconfirmed"))
        dao.insert(row("r_4", askedAt = 4, computer = "computer-b"))
        // A row that is there already stays as it is.
        dao.insert(row("r_2", askedAt = 9, state = "failed"))
        assertEquals(listOf("r_1", "r_3", "r_2"), dao.newest("computer-a", 10).first().map { it.id })
        assertEquals(listOf("r_1", "r_3"), dao.newest("computer-a", 2).first().map { it.id })
        assertEquals(listOf("r_3", "r_1"), dao.unsettled("computer-a", 10).map { it.id })
        assertEquals(listOf("r_1"), dao.inState("waiting").map { it.id })
        dao.update(checkNotNull(dao.read("r_1")).copy(state = "expired", finishedAt = 5))
        assertEquals(listOf("r_3", "r_2", "r_1"), dao.newest("computer-a", 10).first().map { it.id })
    }
}
