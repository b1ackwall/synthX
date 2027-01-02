package com.v1per.synthx.ui.screens.sxmic

import com.v1per.synthx.R
import com.v1per.synthx.data.sxmic.sync.SxmicJobCounts
import com.v1per.synthx.data.sxmic.sync.SxmicJobSongEntity
import com.v1per.synthx.data.sxmic.sync.SxmicLine
import com.v1per.synthx.data.sxmic.sync.SxmicTransactionEntity
import com.v1per.synthx.data.sxmic.sync.SxmicTransactionState
import com.v1per.synthx.data.sxmic.sync.SxmicTransactionType
import com.v1per.synthx.data.sxmic.sync.sxmicResultLine
import com.v1per.synthx.ui.testing.TestTimeouts
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The words for transfers and deliveries, on the page and in the notification of their end. */
class SxmicJobTransactionTextTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm()

    private val some = SxmicJobCounts(
        songs = 120,
        toReceive = 120,
        received = 120,
        toCompute = 120,
        computed = 118,
        failed = 2,
        vectors = 118,
        onPhone = 118,
    )

    private fun entity(
        state: SxmicTransactionState,
        counts: SxmicJobCounts = some,
        type: String = SxmicTransactionType.DOWNLOAD,
        reason: String? = null,
    ) = SxmicTransactionEntity(
        id = "r_1", type = type, computerId = "computer-a", computerName = null, phoneName = "Example phone",
        state = state.wire, reason = reason, askedAt = 1, acceptedAt = 2, job = counts,
    )

    private fun result(
        state: SxmicTransactionState,
        counts: SxmicJobCounts = some,
        type: String = SxmicTransactionType.DOWNLOAD,
    ) = SxmicJobTransactionText.result(entity(state, counts, type).toRow())

    @Test fun anOpenOneSaysItsStep() {
        val running = SxmicTransactionState.RUNNING
        val begun = SxmicJobCounts(songs = 120, toReceive = 120, received = 40, toCompute = 120, vectors = 120)
        assertEquals(SxmicLine(R.string.sxmic_job_sending, 40, 120), result(running, begun))
        assertEquals(
            SxmicLine(R.string.sxmic_job_computing, 62, 120),
            result(running, begun.copy(received = 120, computed = 62)),
        )
        assertEquals(SxmicLine(R.string.sxmic_job_receiving, 118, 118), result(running))
        assertEquals(
            SxmicLine.counted(R.plurals.sxmic_job_stream, 80, 80, 62, 60),
            result(running, begun.copy(received = 80, computed = 62, onPhone = 60), SxmicTransactionType.STREAM),
        )
        val waiting = entity(SxmicTransactionState.PAUSED, reason = "connection_lost").toRow()
        assertEquals(SxmicLine(R.string.sxmic_job_pause_connection), SxmicJobTransactionText.result(waiting))
    }

    @Test fun anEndedOneSaysHowManyAndItsNotificationToo() {
        val none = some.copy(computed = 0, vectors = 0, onPhone = 0, failed = 120)
        val expected = listOf(
            entity(SxmicTransactionState.SUCCESS) to
                (
                    SxmicLine(R.string.sxmic_job_success, 118) to
                        SxmicLine.counted(R.plurals.sxmic_notice_success, 118, 118)
                    ),
            entity(SxmicTransactionState.PARTIAL) to
                (
                    SxmicLine.counted(R.plurals.sxmic_job_some, 120, 118, 120) to
                        SxmicLine.counted(R.plurals.sxmic_notice_partial, 120, 118, 120)
                    ),
            entity(SxmicTransactionState.CANCELLED, some.copy(skipped = 1)) to
                (
                    SxmicLine.counted(R.plurals.sxmic_job_some, 119, 118, 119) to
                        SxmicLine.counted(R.plurals.sxmic_notice_cancelled, 119, 118, 119)
                    ),
            entity(SxmicTransactionState.FAILED, none) to
                (SxmicLine(R.string.sxmic_job_none_computed) to SxmicLine(R.string.sxmic_notice_none_computed)),
            entity(SxmicTransactionState.FAILED, none, SxmicTransactionType.SEND) to
                (SxmicLine(R.string.sxmic_job_none_sent) to SxmicLine(R.string.sxmic_notice_none_sent)),
        )
        for ((row, lines) in expected) {
            assertEquals(lines, SxmicJobTransactionText.result(row.toRow()) to sxmicResultLine(row), row.state)
        }
        assertNull(sxmicResultLine(entity(SxmicTransactionState.UNCONFIRMED)))
    }

    @Test fun verifiedStandsOnlyBesideWhatWasChecked() {
        fun facts(counts: SxmicJobCounts, type: String = SxmicTransactionType.DOWNLOAD) =
            SxmicJobTransactionText.facts(entity(SxmicTransactionState.RUNNING, counts, type).toRow(), "1 GB").map {
                it.text
            }

        val fresh = SxmicJobCounts(songs = 2, toReceive = 2, toCompute = 2, vectors = 2)
        assertEquals(
            listOf(R.string.sxmic_job_fact_songs, R.string.sxmic_job_fact_computed, R.string.sxmic_job_fact_vectors),
            facts(fresh),
        )
        assertEquals(
            listOf(
                R.string.sxmic_job_fact_songs_verified,
                R.string.sxmic_job_fact_computed,
                R.string.sxmic_job_fact_vectors_verified,
            ),
            facts(some),
        )
        assertEquals(
            listOf(R.string.sxmic_job_fact_vectors),
            facts(fresh.copy(toReceive = 0), SxmicTransactionType.SEND),
        )
        assertEquals(emptyList(), facts(SxmicJobCounts()))
    }

    @Test fun everyProblemSaysWhyAndAGoneSongIsNone() {
        fun song(step: String, reason: String?) = SxmicJobSongEntity("r_1", "s", "Invented", "Artist", 1, step, reason)
        assertEquals(
            R.string.sxmic_job_song_failed_unreadable,
            SxmicJobTransactionText.song(song("failed", "unreadable"), over = true),
        )
        assertEquals(
            R.string.sxmic_job_song_unreadable,
            SxmicJobTransactionText.song(song("skipped", "unreadable"), over = true),
        )
        assertEquals(R.string.sxmic_job_song_sent, SxmicJobTransactionText.song(song("received", null), over = false))
        assertEquals(
            R.string.sxmic_job_song_no_vector,
            SxmicJobTransactionText.song(song("received", null), over = true),
        )
        assertEquals(
            listOf(true, true, false),
            listOf(song("failed", null), song("skipped", "changed"), song("skipped", "missing"))
                .map(SxmicJobTransactionText::isProblem),
        )
    }
}
