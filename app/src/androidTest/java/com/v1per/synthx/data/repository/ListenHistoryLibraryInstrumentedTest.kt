package com.v1per.synthx.data.repository

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.v1per.synthx.data.AudioFileDeletion
import com.v1per.synthx.data.db.ListenHistoryEntity
import com.v1per.synthx.playback.ListenOpen
import com.v1per.synthx.playback.ListenProgress
import com.v1per.synthx.playback.ListenReason
import com.v1per.synthx.playback.RoomListenHistoryStore
import com.v1per.synthx.ui.testing.TestTimeouts
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * listen_history against the real Room schema and library operations: the stored row a recorded play
 * writes, Replace Song moving the old song's history to the replacement inside its transaction,
 * delete keeping a song's history, and the saved queue's source surviving every kind of cursor write.
 */
@RunWith(AndroidJUnit4::class)
class ListenHistoryLibraryInstrumentedTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.device()

    private lateinit var fx: ReplaceSongTestFixture

    private val history get() = fx.database.listenHistoryDao()

    @Before fun setUp() = runBlocking {
        fx = ReplaceSongTestFixture(ApplicationProvider.getApplicationContext())
        fx.seed()
    }

    @After fun tearDown() = fx.close()

    private suspend fun play(songId: String, ms: Long, endedAt: Long = 1L) = history.insert(
        ListenHistoryEntity(
            songId = songId,
            endedAt = endedAt,
            msPlayed = ms,
            reasonStart = "clickrow",
            reasonEnd = "trackdone",
            shuffle = false,
            skipped = ms < 15_000,
        ),
    )

    @Test fun aRecordedPlayStoresItsRowAndRecomputesSkippedOnEveryWrite() = runBlocking {
        val store = RoomListenHistoryStore { history }
        val rowId = store.insert(
            ListenOpen(1, "old", 5_000L, ListenReason.APPLOAD, true, QueueSource.album("al-1")),
        )
        val opened = history.getAll().single()
        assertEquals(rowId, opened.id)
        assertEquals("old", opened.songId)
        assertEquals(5_000L, opened.endedAt)
        assertEquals(0L, opened.msPlayed)
        assertEquals("appload", opened.reasonStart)
        assertEquals("unknown", opened.reasonEnd)
        assertTrue(opened.shuffle)
        assertTrue(opened.skipped)
        assertNull(opened.spotifyTrackUri)
        assertEquals("album", opened.playSource)
        assertEquals("al-1", opened.sourceId)

        store.update(rowId, ListenProgress(1, 6_000L, 14_999L, ListenReason.UNKNOWN))
        assertTrue("14999 ms is a skip", history.getAll().single().skipped)

        store.update(rowId, ListenProgress(1, 7_000L, 15_000L, ListenReason.FWDBTN))
        val closed = history.getAll().single()
        assertFalse("15000 ms is not a skip", closed.skipped)
        assertEquals(15_000L, closed.msPlayed)
        assertEquals(7_000L, closed.endedAt)
        assertEquals("fwdbtn", closed.reasonEnd)
    }

    @Test fun replaceSongMovesTheOldSongsHistoryToTheReplacement() = runBlocking {
        play("old", 20_000)
        play("old", 3_000)
        play("new", 40_000)
        play("elsewhere", 50_000)
        val before = history.getAll()

        fx.replace(fx.repository(audioFileDelete = { AudioFileDeletion.Deleted }))

        assertNull(fx.songDao.getSongById("old"))
        val after = history.getAll()
        assertEquals(before.map { it.id }, after.map { it.id })
        assertEquals(listOf("new", "new", "new", "elsewhere"), after.map { it.songId })
        assertEquals(
            "only song_id changes",
            before.map { it.copy(songId = "") },
            after.map { it.copy(songId = "") },
        )
    }

    @Test fun deletingASongKeepsItsHistory() = runBlocking {
        play("old", 20_000)
        play("new", 30_000)

        withTimeout(10_000) { fx.repository(audioFileDelete = { AudioFileDeletion.Deleted }).deleteSong("old") }

        assertNull(fx.songDao.getSongById("old"))
        assertEquals(listOf("old", "new"), history.getAll().map { it.songId })
    }

    @Test fun theSavedQueueSourceSurvivesEveryCursorWrite() = runBlocking {
        val repository = fx.repository()
        val slots = listOf(QueueSlotRecord("s1", "old"), QueueSlotRecord("s2", "new"))
        suspend fun source() = repository.getQueueSnapshot().cursor?.source

        repository.setUnifiedQueueState(
            slots,
            slots,
            "s1",
            0,
            false,
            0,
            sourceWrite = QueueSourceWrite.Set(QueueSource.playlist("p")),
        )
        assertEquals(QueueSource.playlist("p"), source())

        repository.setCursorAlreadyAdmitted("s2", 1_000)
        assertEquals("a cursor move keeps it", QueueSource.playlist("p"), source())
        repository.setQueueState(slots.reversed(), "s2", 1_000)
        assertEquals("a queue edit keeps it", QueueSource.playlist("p"), source())
        repository.setShuffleEnabledAlreadyAdmitted(true)
        repository.setRepeatModeAlreadyAdmitted(2)
        repository.setUnifiedQueueState(slots, slots, "s2", 1_000, true, 2)
        assertEquals("a shuffle toggle keeps it", QueueSource.playlist("p"), source())

        repository.setUnifiedQueueState(
            slots,
            slots,
            "s1",
            0,
            false,
            0,
            sourceWrite = QueueSourceWrite.Set(QueueSource.SONGS),
        )
        assertEquals(QueueSource.SONGS, source())
        repository.setUnifiedQueueState(slots, slots, "s1", 0, false, 0, sourceWrite = QueueSourceWrite.Set(null))
        assertNull("a fresh play with no source clears it", source())
    }
}
