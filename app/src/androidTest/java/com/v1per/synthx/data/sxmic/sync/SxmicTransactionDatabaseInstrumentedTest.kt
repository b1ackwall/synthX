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
 * The database of transactions on a device: the exported version 1 schema is what Room builds, it is created in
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
