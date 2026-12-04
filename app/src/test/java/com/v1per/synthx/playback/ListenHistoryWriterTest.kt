package com.v1per.synthx.playback

import com.v1per.synthx.data.backup.RestoreCoordinator
import com.v1per.synthx.ui.testing.TestTimeouts
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ListenHistoryWriterTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm()

    private class FakeStore(private val failInserts: Boolean = false) : ListenHistoryStore {
        val inserted = mutableListOf<ListenOpen>()
        val updates = mutableListOf<Pair<Long, ListenProgress>>()

        override suspend fun insert(play: ListenOpen): Long {
            if (failInserts) error("database failure")
            inserted += play
            return 100L + inserted.size
        }

        override suspend fun update(rowId: Long, update: ListenProgress) {
            updates += rowId to update
        }
    }

    @Before fun setUp() = RestoreCoordinator.resetForTest()

    @After fun tearDown() = RestoreCoordinator.resetForTest()

    private fun open(token: Long) = ListenOpen(token, "song-$token", 1L, ListenReason.CLICKROW, false, null)

    private fun progress(token: Long, ms: Long, end: ListenReason = ListenReason.UNKNOWN) =
        ListenProgress(token, 2L, ms, end)

    @Test
    fun updatesReachTheRowTheirInsertCreatedInCallOrder() = runBlocking {
        val store = FakeStore()
        val writer = ListenHistoryWriter(store)
        writer.open(open(1))
        writer.progress(progress(1, 5_000))
        writer.open(open(2))
        writer.progress(progress(1, 6_000, ListenReason.FWDBTN))
        writer.progress(progress(2, 1_000))
        writer.quiesce()

        assertEquals(listOf(1L, 2L), store.inserted.map { it.token })
        assertEquals(
            listOf(101L to 5_000L, 101L to 6_000L, 102L to 1_000L),
            store.updates.map { it.first to it.second.msPlayed },
        )
        assertEquals(0, RestoreCoordinator.activeOperationCountForTest())
    }

    @Test
    fun aFailedInsertDropsThatPlaysUpdates() = runBlocking {
        val store = FakeStore(failInserts = true)
        val writer = ListenHistoryWriter(store)
        writer.open(open(1))
        writer.progress(progress(1, 5_000, ListenReason.TRACKDONE))
        writer.quiesce()

        assertTrue(store.updates.isEmpty())
        assertEquals(0, RestoreCoordinator.activeOperationCountForTest())
    }

    @Test
    fun writesRefusedAdmissionAreDropped() = runBlocking {
        val store = FakeStore()
        val writer = ListenHistoryWriter(store)
        RestoreCoordinator.markClosed()
        writer.open(open(1))
        writer.progress(progress(1, 5_000))
        writer.quiesce()

        assertTrue(store.inserted.isEmpty())
        assertTrue(store.updates.isEmpty())
    }

    @Test
    fun aQuiescedWriterAcceptsNothingMore() = runBlocking {
        val store = FakeStore()
        val writer = ListenHistoryWriter(store)
        writer.quiesce()
        writer.open(open(1))

        assertTrue(store.inserted.isEmpty())
        assertEquals(0, RestoreCoordinator.activeOperationCountForTest())
    }
}
