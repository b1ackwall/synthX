package com.v1per.synthx.data.sxmic.sync

import android.content.Context
import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.v1per.synthx.data.sxmic.SxmicVectorBatch
import com.v1per.synthx.data.sxmic.SxmicVectorMessage
import com.v1per.synthx.ui.testing.TestTimeouts
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/**
 * The sXmic vector database on a device: the exported version 1 schema is what Room builds, a batch is stored in
 * one transaction, a newer vector replaces an older one, and every vector can be read page by page. Uses its own
 * database files, never the app's sxmic_vectors.db.
 */
@RunWith(AndroidJUnit4::class)
class SxmicVectorDatabaseInstrumentedTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.device()

    @get:Rule val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        SxmicVectorDatabase::class.java,
        emptyList(),
        FrameworkSQLiteOpenHelperFactory(),
    )

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val name = "sxmic-vectors-test-${UUID.randomUUID()}.db"
    private val database by lazy { Room.databaseBuilder(context, SxmicVectorDatabase::class.java, name).build() }
    private val store by lazy { RoomSxmicVectorStore(database.vectorDao()) }

    @After fun tearDown() {
        database.close()
        context.deleteDatabase(name)
    }

    @Test fun theExportedSchemaIsWhatRoomBuilds() {
        helper.createDatabase(name, SxmicVectorDatabase.VERSION).close()
        helper.runMigrationsAndValidate(
            name,
            SxmicVectorDatabase.VERSION,
            true,
            *SxmicVectorDatabase.MIGRATIONS,
        ).close()
        runBlocking { assertEquals(0, store.count()) }
    }

    @Test fun aBatchIsStoredAndAReplacedVectorKeepsOneRow() = runBlocking {
        val ids = List(40) { "%064x".format(it) }
        store.store(batch(ids, SxmicVectorMessage.VECTOR_VERSION, seed = 1))
        assertEquals(40, store.count())
        assertEquals(ids, store.heldIds())
        store.store(batch(ids.take(1), "older-version", seed = 2))
        assertEquals(40, store.count())
        assertEquals("older-version", store.versionOf(ids[0]))
        assertEquals(ids.drop(1), store.heldIds())
        store.store(batch(ids.take(1), SxmicVectorMessage.VECTOR_VERSION, seed = 3))
        assertArrayEquals(row(3, 0), database.vectorDao().vectorOf(ids[0]))
    }

    @Test fun everyVectorIsVisitedPageByPage() = runBlocking {
        val ids = List(600) { "%064x".format(it + 1000) }
        ids.chunked(100).forEach { store.store(batch(it, SxmicVectorMessage.VECTOR_VERSION, seed = 4)) }
        val seen = mutableListOf<String>()
        store.forEachVector(pageSize = 128) {
            assertEquals(SxmicVectorMessage.ROW_BYTES, it.vector.size)
            seen += it.songId
        }
        assertEquals(ids, seen)
    }

    private fun batch(ids: List<String>, version: String, seed: Int) =
        SxmicVectorBatch("0".repeat(64), version, ids, ids.indices.map { row(seed, it) })

    private fun row(seed: Int, index: Int) = ByteArray(SxmicVectorMessage.ROW_BYTES) {
        (seed * 31 + index * 7 + it).toByte()
    }
}
