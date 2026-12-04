package com.v1per.synthx.playback

import com.v1per.synthx.data.repository.QueueSource
import com.v1per.synthx.ui.testing.TestTimeouts
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ListenSessionTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm()

    private class FakeClock : ListenClock {
        var elapsed = 1_000L
        var wall = 1_700_000_000_000L

        override fun elapsedMs() = elapsed

        override fun wallMs() = wall

        fun advance(ms: Long) {
            elapsed += ms
            wall += ms
        }
    }

    /** Applies writes the way the database would, by token. */
    private class RecordingSink : ListenSink {
        data class Row(
            val songId: String,
            val start: ListenReason,
            var end: ListenReason,
            var msPlayed: Long,
            var endedAt: Long,
            val shuffle: Boolean,
            val source: QueueSource?,
        )

        val rows = LinkedHashMap<Long, Row>()
        val progressWrites = mutableListOf<ListenProgress>()

        override fun open(play: ListenOpen) {
            rows[play.token] = Row(
                play.songId,
                play.reasonStart,
                ListenReason.UNKNOWN,
                0,
                play.endedAt,
                play.shuffle,
                play.source,
            )
        }

        override fun progress(update: ListenProgress) {
            progressWrites += update
            val row = rows.getValue(update.token)
            row.end = update.reasonEnd
            row.msPlayed = update.msPlayed
            row.endedAt = update.endedAt
        }

        fun list() = rows.values.toList()
    }

    private val clock = FakeClock()
    private val sink = RecordingSink()
    private val session = ListenSession(clock, sink)

    private fun load(slot: String, song: String, cause: ListenCause) {
        session.noteCause(slot, cause)
        session.onTransition(slot, song, natural = false)
    }

    @Test
    fun loadingASlotWritesNothingUntilItPlays() {
        load("s1", "a", ListenCause.CLICKROW)
        assertTrue(sink.list().isEmpty())

        session.onIsPlayingChanged(true)
        assertEquals(1, sink.list().size)
        val row = sink.list().single()
        assertEquals("a", row.songId)
        assertEquals(ListenReason.CLICKROW, row.start)
        assertEquals(ListenReason.UNKNOWN, row.end)
        assertEquals(0, row.msPlayed)
    }

    @Test
    fun pauseAndResumeStayInOneRowAndCountOnlyPlayingTime() {
        load("s1", "a", ListenCause.CLICKROW)
        session.onIsPlayingChanged(true)
        clock.advance(4_000)
        session.onIsPlayingChanged(false)
        assertEquals(4_000, sink.list().single().msPlayed)
        assertEquals(ListenReason.UNKNOWN, sink.list().single().end)

        clock.advance(60_000) // paused: not counted
        session.onIsPlayingChanged(true)
        clock.advance(3_000)
        session.onIsPlayingChanged(false)

        assertEquals(1, sink.list().size)
        assertEquals(7_000, sink.list().single().msPlayed)
        assertEquals(clock.wall, sink.list().single().endedAt)
    }

    @Test
    fun bufferingAndSeekingAddNoPlayingTime() {
        load("s1", "a", ListenCause.CLICKROW)
        session.onIsPlayingChanged(true)
        clock.advance(2_000)
        // A seek far ahead buffers: the player reports not playing meanwhile.
        session.onIsPlayingChanged(false)
        clock.advance(1_500)
        session.onIsPlayingChanged(true)
        clock.advance(2_000)
        session.onTransition("s2", "b", natural = true)

        assertEquals(4_000, sink.list().first().msPlayed)
    }

    @Test
    fun naturalEndClosesWithTrackdoneAndOpensTheNextAtOnce() {
        load("s1", "a", ListenCause.PLAYBTN)
        session.onIsPlayingChanged(true)
        clock.advance(200_000)
        session.onTransition("s2", "b", natural = true)

        val (first, second) = sink.list()
        assertEquals(ListenReason.PLAYBTN, first.start)
        assertEquals(ListenReason.TRACKDONE, first.end)
        assertEquals(200_000, first.msPlayed)
        assertEquals(ListenReason.TRACKDONE, second.start)
        assertEquals(ListenReason.UNKNOWN, second.end)
    }

    @Test
    fun repeatOneMakesEachRepeatANewRow() {
        load("s1", "a", ListenCause.CLICKROW)
        session.onIsPlayingChanged(true)
        clock.advance(10_000)
        session.onTransition("s1", "a", natural = true)
        clock.advance(10_000)
        session.onTransition("s1", "a", natural = true)

        val rows = sink.list()
        assertEquals(3, rows.size)
        assertEquals(listOf(ListenReason.TRACKDONE, ListenReason.TRACKDONE), rows.drop(1).map { it.start })
        assertEquals(listOf(10_000L, 10_000L), rows.take(2).map { it.msPlayed })
        assertTrue(rows.all { it.songId == "a" })
    }

    @Test
    fun eachNotedCauseMapsToItsEndAndStartReasons() {
        val expected = mapOf(
            ListenCause.FWDBTN to (ListenReason.FWDBTN to ListenReason.FWDBTN),
            ListenCause.BACKBTN to (ListenReason.BACKBTN to ListenReason.BACKBTN),
            ListenCause.CLICKROW to (ListenReason.ENDPLAY to ListenReason.CLICKROW),
            ListenCause.PLAYBTN to (ListenReason.ENDPLAY to ListenReason.PLAYBTN),
            ListenCause.TRACKERROR to (ListenReason.TRACKERROR to ListenReason.TRACKERROR),
            ListenCause.TRACKDONE to (ListenReason.TRACKDONE to ListenReason.TRACKDONE),
            ListenCause.UNKNOWN to (ListenReason.UNKNOWN to ListenReason.UNKNOWN),
        )
        load("s0", "x", ListenCause.CLICKROW)
        session.onIsPlayingChanged(true)
        expected.entries.forEachIndexed { index, (cause, reasons) ->
            clock.advance(1_000)
            load("s${index + 1}", "song$index", cause)
            val rows = sink.list()
            assertEquals(reasons.first, rows[rows.size - 2].end, "end of $cause")
            assertEquals(reasons.second, rows.last().start, "start of $cause")
        }
    }

    @Test
    fun aMoveWithoutAMatchingCauseIsUnknown() {
        load("s1", "a", ListenCause.CLICKROW)
        session.onIsPlayingChanged(true)
        session.noteCause("s9", ListenCause.FWDBTN)
        session.onTransition("s2", "b", natural = false)

        val (first, second) = sink.list()
        assertEquals(ListenReason.UNKNOWN, first.end)
        assertEquals(ListenReason.UNKNOWN, second.start)
    }

    @Test
    fun aNaturalMoveIsTrackdoneEvenWithANotedCause() {
        load("s1", "a", ListenCause.CLICKROW)
        session.onIsPlayingChanged(true)
        session.noteCause("s2", ListenCause.FWDBTN)
        session.onTransition("s2", "b", natural = true)

        assertEquals(ListenReason.TRACKDONE, sink.list().first().end)
        assertEquals(ListenReason.TRACKDONE, sink.list().last().start)
    }

    @Test
    fun aTimelineEditAroundTheCurrentSlotChangesNothing() {
        load("s1", "a", ListenCause.CLICKROW)
        session.onIsPlayingChanged(true)
        session.onTransition("s1", "a", natural = false)

        assertEquals(1, sink.list().size)
        assertEquals(ListenReason.UNKNOWN, sink.list().single().end)
    }

    @Test
    fun aSkipWhilePausedStartsWithItsCauseOnPlay() {
        load("s1", "a", ListenCause.CLICKROW)
        session.onIsPlayingChanged(true)
        clock.advance(5_000)
        session.onIsPlayingChanged(false)
        load("s2", "b", ListenCause.FWDBTN)
        load("s3", "c", ListenCause.FWDBTN)
        session.onIsPlayingChanged(true)

        val rows = sink.list()
        assertEquals(2, rows.size, "a slot skipped past while paused writes nothing")
        assertEquals(ListenReason.FWDBTN, rows[0].end)
        assertEquals("c", rows[1].songId)
        assertEquals(ListenReason.FWDBTN, rows[1].start)
    }

    @Test
    fun previousRestartClosesWithBackbtnAndOpensANewRow() {
        load("s1", "a", ListenCause.CLICKROW)
        session.onIsPlayingChanged(true)
        clock.advance(8_000)
        session.restartCurrent(ListenCause.BACKBTN)

        val (first, second) = sink.list()
        assertEquals(ListenReason.BACKBTN, first.end)
        assertEquals(8_000, first.msPlayed)
        assertEquals("a", second.songId)
        assertEquals(ListenReason.BACKBTN, second.start)
    }

    @Test
    fun apploadIsOnlyTheFirstPlayOfTheProcess() {
        load("s1", "a", ListenCause.APPLOAD)
        session.onIsPlayingChanged(true)
        assertEquals(ListenReason.APPLOAD, sink.list().single().start)

        session.closeForTeardown()
        session.onIsPlayingChanged(false)
        load("s2", "b", ListenCause.APPLOAD)
        session.onIsPlayingChanged(true)
        assertEquals(ListenReason.LOGOUT, sink.list().first().end)
        assertEquals(ListenReason.PLAYBTN, sink.list().last().start)
    }

    @Test
    fun aQueueThatEndsClosesWithTrackdoneAndAPlayAfterItIsPlaybtn() {
        load("s1", "a", ListenCause.CLICKROW)
        session.onIsPlayingChanged(true)
        clock.advance(3_000)
        session.onQueueEnded()
        session.onIsPlayingChanged(false)
        assertEquals(ListenReason.TRACKDONE, sink.list().single().end)
        assertEquals(3_000, sink.list().single().msPlayed)

        session.onIsPlayingChanged(true)
        assertEquals(ListenReason.PLAYBTN, sink.list().last().start)
        assertEquals("a", sink.list().last().songId)
    }

    @Test
    fun anErrorSkipEndsAndStartsWithTrackerror() {
        load("s1", "a", ListenCause.CLICKROW)
        session.onIsPlayingChanged(true)
        session.onIsPlayingChanged(false)
        session.onPlaybackError()
        session.noteCause("s2", ListenCause.TRACKERROR)
        session.onTransition("s2", "b", natural = false)
        session.onIsPlayingChanged(true)

        val (first, second) = sink.list()
        assertEquals(ListenReason.TRACKERROR, first.end)
        assertEquals(ListenReason.TRACKERROR, second.start)
    }

    @Test
    fun anErrorThatStaysOnTheSongStartsTheRetryWithPlaybtn() {
        load("s1", "a", ListenCause.CLICKROW)
        session.onIsPlayingChanged(true)
        session.onIsPlayingChanged(false)
        session.onPlaybackError()
        session.onIsPlayingChanged(true)

        assertEquals(ListenReason.TRACKERROR, sink.list().first().end)
        assertEquals(ListenReason.PLAYBTN, sink.list().last().start)
    }

    @Test
    fun checkpointsSaveProgressOnlyWhilePlaying() {
        load("s1", "a", ListenCause.CLICKROW)
        session.checkpoint()
        assertTrue(sink.progressWrites.isEmpty())
        session.onIsPlayingChanged(true)
        clock.advance(10_000)
        session.checkpoint()
        clock.advance(10_000)
        session.checkpoint()
        assertEquals(listOf(10_000L, 20_000L), sink.progressWrites.map { it.msPlayed })
        assertTrue(sink.progressWrites.all { it.reasonEnd == ListenReason.UNKNOWN })

        session.onIsPlayingChanged(false)
        val writes = sink.progressWrites.size
        session.checkpoint()
        assertEquals(writes, sink.progressWrites.size)
    }

    @Test
    fun releasingThePlayerClosesWithLogoutAndForgetsThePlayingState() {
        load("s1", "a", ListenCause.CLICKROW)
        session.onIsPlayingChanged(true)
        clock.advance(2_000)
        session.onPlayerReleased()
        assertEquals(ListenReason.LOGOUT, sink.list().single().end)
        assertFalse(session.hasOpenPlay)

        // The next player's first play opens a row even though no "not playing" arrived.
        load("s1", "a", ListenCause.APPLOAD)
        session.onIsPlayingChanged(true)
        assertEquals(2, sink.list().size)
        assertEquals(ListenReason.PLAYBTN, sink.list().last().start)
    }

    @Test
    fun shuffleAndSourceAreRecordedWhenThePlayOpens() {
        session.shuffle = true
        session.source = QueueSource.album("al-1")
        load("s1", "a", ListenCause.PLAYBTN)
        session.onIsPlayingChanged(true)
        session.shuffle = false
        session.source = null

        val row = sink.list().single()
        assertTrue(row.shuffle)
        assertEquals(QueueSource.album("al-1"), row.source)
    }

    @Test
    fun skippedFollowsPlayingTimeAtTheFifteenSecondBoundary() {
        assertTrue(isSkippedPlay(0))
        assertTrue(isSkippedPlay(14_999))
        assertFalse(isSkippedPlay(15_000))
        assertFalse(isSkippedPlay(200_000))
    }

    @Test
    fun aRemovedSlotWithNothingNextClosesAsUnknown() {
        load("s1", "a", ListenCause.CLICKROW)
        session.onIsPlayingChanged(true)
        session.onTransition(null, null, natural = false)
        assertEquals(ListenReason.UNKNOWN, sink.list().single().end)
        assertFalse(session.hasOpenPlay)
        assertNull(sink.list().singleOrNull { it.end == ListenReason.LOGOUT })
    }
}
