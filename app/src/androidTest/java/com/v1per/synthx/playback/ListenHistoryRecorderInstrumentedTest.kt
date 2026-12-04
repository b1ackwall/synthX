package com.v1per.synthx.playback

import android.os.Bundle
import androidx.media3.common.Player
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.v1per.synthx.data.repository.QueueCursor
import com.v1per.synthx.data.repository.QueueSlot
import com.v1per.synthx.data.repository.QueueSnapshot
import com.v1per.synthx.data.repository.QueueSource
import com.v1per.synthx.data.repository.QueueSourceWrite
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The listening history recorded from the real [SynthXPlaybackService] player and a real engine: which
 * reasons each command writes, the queue's source on every play (also after a restore), progress on
 * pause, and logout when the last owner leaves. Writes go to a [RecordingListenSink].
 *
 * The extra controller is flagged as the notification controller, so the engine is the only owner.
 */
@RunWith(AndroidJUnit4::class)
class ListenHistoryRecorderInstrumentedTest : PlaybackServiceTestBase() {

    override val extraControllerHints: Bundle get() = notificationFlagHints()

    private val repository = RecordingQueueRepository()
    private val sink = RecordingListenSink()
    private val album = QueueSource.album("album-1")

    override fun createPersistence(): QueuePersistence = QueuePersistence(repository)

    @Before fun installSink() = onMain {
        ListenHistoryRecorder.sinkOverride = sink
        // A fresh session: the next play is this test's first, as after a process start.
        ListenHistoryRecorder.resetForTest()
        // The engine built in setUp pushed its flag to the session just dropped.
        ListenHistoryRecorder.setShuffle(context, engine._shuffleEnabled.value)
    }

    @After fun restoreClassSink() = onMain {
        ListenHistoryRecorder.sinkOverride = classListenSink
        ListenHistoryRecorder.resetForTest()
    }

    private fun awaitOpens(count: Int) = await("$count plays opened") { sink.opens.size >= count }

    private fun playFromTap(count: Int = 3, startIndex: Int = 0) {
        runBlocking { engine.playQueue(songs(count), startIndex, null, PlayOrigin(ListenCause.CLICKROW, album)) }
        await("playing") { onMain { extraController.isPlaying } }
        awaitOpens(1)
    }

    @Test fun aTapOpensAClickrowPlayWithItsSourceAndNextMovesAsFwdbtn() {
        playFromTap()
        val first = sink.opens[0]
        assertEquals("song-0", first.songId)
        assertEquals(ListenReason.CLICKROW, first.reasonStart)
        assertEquals(album, first.source)

        Thread.sleep(1_200)
        onMain { engine.next() }
        awaitOpens(2)

        assertEquals(ListenReason.FWDBTN, sink.endOf(first.token))
        assertTrue("played time counted", sink.lastProgress(first.token)!!.msPlayed >= 1_000)
        val second = sink.opens[1]
        assertEquals("song-1", second.songId)
        assertEquals(ListenReason.FWDBTN, second.reasonStart)
        assertEquals("later songs keep the queue's source", album, second.source)
    }

    @Test fun aFreshPlaySavesItsSourceAndAShuffleToggleKeepsIt() {
        playFromTap()
        await("the fresh play's unified write") { repository.sourceWrites.isNotEmpty() }
        assertEquals(listOf<QueueSourceWrite>(QueueSourceWrite.Set(album)), repository.sourceWrites.toList())

        runBlocking { engine.setShuffleEnabled(true) }
        await("the shuffle toggle's unified write") { repository.sourceWrites.size >= 2 }
        assertEquals(QueueSourceWrite.Keep, repository.sourceWrites.last())
    }

    @Test fun pauseSavesProgressAndResumeContinuesTheSamePlay() {
        playFromTap()
        Thread.sleep(1_000)
        onMain { engine.pause() }
        await("pause saved") { sink.lastProgress(sink.opens[0].token)?.msPlayed?.let { it >= 900 } == true }
        assertEquals(ListenReason.UNKNOWN, sink.lastProgress(sink.opens[0].token)!!.reasonEnd)

        onMain { engine.resume() }
        await("playing again") { onMain { extraController.isPlaying } }
        settle()
        assertEquals(1, sink.opens.size)
    }

    @Test fun previousThatRestartsTheSongEndsAndStartsWithBackbtn() {
        playFromTap()
        onMain { engine.pause() }
        await("paused") { onMain { !extraController.isPlaying } }
        seekSystemTo(5_000)
        onMain { engine.previous() }
        await("the restarted play closed") { sink.endOf(sink.opens[0].token) != null }
        assertEquals("nothing opens while paused", 1, sink.opens.size)
        onMain { engine.resume() }
        awaitOpens(2)

        val (first, second) = sink.opens
        assertEquals(ListenReason.BACKBTN, sink.endOf(first.token))
        assertEquals(first.songId, second.songId)
        assertEquals(ListenReason.BACKBTN, second.reasonStart)
    }

    @Test fun aNaturalEndIsTrackdoneAndRepeatOneMakesANewPlay() {
        playFromTap()
        onMain { engine.setRepeatMode(RepeatMode.One) }
        await("repeat one") { onMain { extraController.repeatMode == Player.REPEAT_MODE_ONE } }
        onMain { extraController.seekTo(58_500) }
        awaitOpens(2)
        assertEquals(ListenReason.TRACKDONE, sink.endOf(sink.opens[0].token))
        assertEquals("song-0", sink.opens[1].songId)
        assertEquals(ListenReason.TRACKDONE, sink.opens[1].reasonStart)

        onMain { engine.setRepeatMode(RepeatMode.Off) }
        await("repeat off") { onMain { extraController.repeatMode == Player.REPEAT_MODE_OFF } }
        onMain { extraController.seekTo(58_500) }
        awaitOpens(3)
        assertEquals("song-1", sink.opens[2].songId)
        assertEquals(ListenReason.TRACKDONE, sink.opens[2].reasonStart)
    }

    @Test fun releasingTheLastOwnerClosesThePlayWithLogout() {
        playFromTap()
        releaseEngine()
        await("closed with logout") { sink.endOf(sink.opens[0].token) == ListenReason.LOGOUT }
    }

    @Test fun theRestoredSongStartsWithApploadAndTheSavedSource() {
        val saved = songs(2, "saved").mapIndexed { index, song -> QueueSlot("saved-slot-$index", song) }
        val source = QueueSource.playlist("p-9")
        repository.snapshot = QueueSnapshot(
            slots = saved,
            storedSlotCount = saved.size,
            cursor = QueueCursor("saved-slot-0", 0L, shuffleEnabled = false, repeatMode = 0, source = source),
            storedPositions = mapOf("saved-slot-0" to 0, "saved-slot-1" to 1),
        )
        repository.baseline = saved

        runBlocking { engine.restoreSavedQueue() }
        await("restored") { onMain { extraController.currentMediaItem?.mediaId == "saved-slot-0" } }
        settle()
        assertTrue("loading writes nothing", sink.opens.isEmpty())

        onMain { engine.resume() }
        awaitOpens(1)
        assertEquals("saved-0", sink.opens[0].songId)
        assertEquals(ListenReason.APPLOAD, sink.opens[0].reasonStart)
        assertEquals(source, sink.opens[0].source)

        onMain { engine.next() }
        awaitOpens(2)
        assertEquals(source, sink.opens[1].source)
    }
}
