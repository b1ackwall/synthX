package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.sxmic.SxmicAcceptedBy
import com.v1per.synthx.data.sxmic.SxmicErrorCode
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicJob
import com.v1per.synthx.data.sxmic.SxmicNextAction
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import com.v1per.synthx.data.sxmic.SxmicRequestState
import com.v1per.synthx.data.sxmic.SxmicTransferMode
import com.v1per.synthx.data.sxmic.TransactionCountsWire
import com.v1per.synthx.data.sxmic.TransactionReasonWire
import com.v1per.synthx.data.sxmic.TransactionWire
import com.v1per.synthx.data.sxmic.sync.SxmicTransactionState.CANCELLED
import com.v1per.synthx.data.sxmic.sync.SxmicTransactionState.DECLINED
import com.v1per.synthx.data.sxmic.sync.SxmicTransactionState.EXPIRED
import com.v1per.synthx.data.sxmic.sync.SxmicTransactionState.FAILED
import com.v1per.synthx.data.sxmic.sync.SxmicTransactionState.PARTIAL
import com.v1per.synthx.data.sxmic.sync.SxmicTransactionState.PAUSED
import com.v1per.synthx.data.sxmic.sync.SxmicTransactionState.RUNNING
import com.v1per.synthx.data.sxmic.sync.SxmicTransactionState.SUCCESS
import com.v1per.synthx.data.sxmic.sync.SxmicTransactionState.UNCONFIRMED
import com.v1per.synthx.data.sxmic.sync.SxmicTransactionState.WAITING
import com.v1per.synthx.ui.testing.TestTimeouts
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** What transfers and deliveries leave in the record: each state of each type, the counts, the songs and the timeline. */
@OptIn(ExperimentalCoroutinesApi::class)
class SxmicJobRecorderTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm()

    private val dao = FakeTransactionDao()
    private val jobDao = FakeJobTransactionDao()
    private var now = NOW

    private class Record(val requests: SxmicTransactionRecorder, val jobs: SxmicJobRecorder)

    private fun TestScope.record(): Record {
        val requests = SxmicTransactionRecorder({ dao }, backgroundScope) { now }
        val jobs = SxmicJobRecorder(
            requests,
            { jobDao },
            names = { ids -> ids.filter { it != GONE }.associateWith { SxmicSongName("Title $it", "Artist") } },
            clock = { now },
        )
        return Record(requests, jobs).also { runCurrent() }
    }

    private fun asked(type: String) = SxmicAsked(
        computerId = "computer-a",
        computerName = "Example PC",
        phoneName = "Example phone",
        request = SxmicSyncFixtures.request(
            if (type == SxmicTransactionType.SEND) SxmicRequestKind.DELIVER else SxmicRequestKind.TRANSFER,
        ).copy(
            mode = when (type) {
                SxmicTransactionType.SEND -> null
                SxmicTransactionType.STREAM -> SxmicTransferMode.STREAM
                else -> SxmicTransferMode.DOWNLOAD
            },
            createdAtSeconds = NOW / 1_000,
        ),
        aheadMillis = 0,
    )

    /** An accepted job of [type] with three songs. */
    private fun TestScope.accepted(type: String = SxmicTransactionType.DOWNLOAD): Record {
        dao.rows.value = emptyList()
        jobDao.songs.value = emptyMap()
        jobDao.lines.value = emptyMap()
        return record().also {
            it.requests.accepted(asked(type), SxmicAcceptedBy.USER)
            runCurrent()
        }
    }

    private fun row() = assertNotNull(dao.row(ID))

    private fun lines() = jobDao.lines.value[ID].orEmpty().map {
        it.reason?.let { why -> "${it.event} $why" }
            ?: it.event
    }

    private fun job(
        next: SxmicNextAction = UPLOAD,
        sent: Long = 0,
        computed: Long = 0,
        failed: Long = 0,
        acked: Long = 0,
        state: SxmicRequestState = SxmicRequestState.IN_PROGRESS,
    ): SxmicJob = SxmicSyncFixtures.job(next, state).copy(
        uploadSongs = 3,
        uploadDoneSongs = sent,
        computeSongs = 3,
        computeDone = computed,
        computeFailed = failed,
        deliverVectors = 3 - failed,
        deliverAcked = acked,
        outcome = "delivered".takeIf { state == SxmicRequestState.DONE },
    )

    private fun counts(onPhone: Int = 3, computed: Int = 3, failed: Int = 0, skipped: Int = 0) = TransactionCountsWire(
        songs = 3, toReceive = 3, received = 3 - skipped, toCompute = 3 - skipped, computed = computed, failed = failed,
        skipped = skipped, vectors = computed, onPhone = onPhone,
    )

    private fun answer(
        state: SxmicTransactionState,
        counts: TransactionCountsWire = counts(),
        reason: String? = null,
        by: String? = null,
        reasons: List<TransactionReasonWire> = emptyList(),
    ) = SxmicWholeTransaction(TransactionWire(ID, "", state.wire, reason, by, counts = counts), reasons)

    private fun songs(step: SxmicSongStep, vararg ids: String, reason: String? = null) =
        ids.map { SxmicSongResult(it, step, reason, size = 10) }

    private fun TestScope.ended(
        record: Record,
        outcome: SxmicRunOutcome,
        answer: SxmicOutcome<SxmicWholeTransaction>?,
    ): SxmicTransactionEntity? {
        var end: SxmicTransactionEntity? = null
        backgroundScope.launch { end = record.jobs.ended(ID, outcome, answer, 0) }
        runCurrent()
        return end
    }

    @Test fun everyTypeIsRecordedFromItsRequestToItsSuccess() = runTest {
        for (type in SxmicTransactionType.JOBS) {
            dao.rows.value = emptyList()
            val record = record()
            record.requests.received(asked(type))
            runCurrent()
            assertEquals(listOf(type, WAITING, 3), listOf(row().type, row().current, row().job?.songs))
            record.requests.accepted(asked(type), SxmicAcceptedBy.USER)
            record.jobs.progress(job())
            runCurrent()
            assertEquals(RUNNING, row().current)
            val end = ended(record, SxmicRunOutcome.Finished(job()), SxmicOutcome.Ok(answer(SUCCESS)))
            assertEquals(SUCCESS, end?.current)
            assertEquals(3, end?.job?.onPhone)
            jobDao.lines.value = emptyMap()
        }
    }

    @Test fun theCountsSongsAndTimelineFollowTheJob() = runTest {
        val record = accepted()
        record.jobs.progress(job(sent = 1))
        record.jobs.songs(ID, songs(SxmicSongStep.RECEIVED, "a"))
        runCurrent()
        assertEquals(listOf(3, 1), row().job?.run { listOf(toReceive, received) })
        assertEquals("Title a", jobDao.song("a")?.title)
        now += 1_000
        record.jobs.songs(ID, songs(SxmicSongStep.RECEIVED, "b", "c"))
        record.jobs.progress(job(WAIT, sent = 3, computed = 2, failed = 1))
        runCurrent()
        record.jobs.songs(ID, songs(SxmicSongStep.ON_PHONE, "a", "b"))
        record.jobs.progress(job(WAIT, sent = 3, computed = 2, failed = 1, acked = 2))
        runCurrent()
        assertEquals(listOf("accepted", "receiving", "received", "computing", "computed", "sending", "sent"), lines())
        val reasons = listOf(TransactionReasonWire("c", "failed", "too_short"))
        record.jobs.settled(answer(PARTIAL, counts(onPhone = 2, computed = 2, failed = 1), reasons = reasons), 0)
        runCurrent()
        assertEquals(PARTIAL, row().current)
        assertEquals(listOf("on_phone", "on_phone", "failed"), listOf("a", "b", "c").map { jobDao.song(it)?.step })
        assertEquals("too_short", jobDao.song("c")?.reason)
        assertEquals("ended", lines().last())
    }

    @Test fun aSongGoneFromThePhoneIsSkippedAndDoesNotPreventSuccess() = runTest {
        val record = accepted()
        record.jobs.songs(ID, songs(SxmicSongStep.SKIPPED, GONE, reason = "missing"))
        record.jobs.progress(
            job(WAIT, sent = 3, computed = 2, acked = 2).copy(deliverVectors = 2, uploadDoneBytes = 30),
        )
        runCurrent()
        assertEquals(20, row().job?.receivedBytes, "its size was not sent")
        assertEquals(listOf(1, 2, 2), row().job?.run { listOf(skipped, received, wanted) })
        assertNull(jobDao.song(GONE)?.title, "its title is not known any more")
        // An older sXmic says nothing about the end: it follows from the job.
        val job = job(SxmicNextAction.Done, sent = 3, computed = 2, acked = 2, state = SxmicRequestState.DONE)
            .copy(deliverVectors = 2)
        assertEquals(SUCCESS, ended(record, SxmicRunOutcome.Finished(job), NO_RECORD)?.current)
    }

    /** The one rule that must not fail: no Success while a vector is missing. */
    @Test fun successNeedsEveryVectorComputedAndOnThePhone() {
        val all = SxmicJobCounts(songs = 3, toCompute = 3, computed = 3, vectors = 3, onPhone = 3)
        for (type in SxmicTransactionType.JOBS) {
            assertEquals(SUCCESS, sxmicJobResult(type, delivered = true, all))
            assertEquals(PARTIAL, sxmicJobResult(type, delivered = false, all))
            assertEquals(PARTIAL, sxmicJobResult(type, true, all.copy(onPhone = 2)))
            assertEquals(
                PARTIAL,
                sxmicJobResult(type, true, all.copy(failed = 1, computed = 2, vectors = 2, onPhone = 2)),
            )
            assertEquals(PARTIAL, sxmicJobResult(type, true, all.copy(unsent = 1)))
            assertEquals(FAILED, sxmicJobResult(type, true, SxmicJobCounts(songs = 3, failed = 3)))
        }
        val computed = all.copy(onPhone = 0)
        assertEquals(PARTIAL, sxmicJobResult(SxmicTransactionType.STREAM, false, computed))
        assertEquals(FAILED, sxmicJobResult(SxmicTransactionType.SEND, false, computed))
    }

    @Test fun anOlderSxmicsJobEndsAsItsLastAnswerSays() = runTest {
        val ends = mapOf(
            job(SxmicNextAction.Done, 3, 3, 0, 3, SxmicRequestState.DONE) to SUCCESS,
            job(SxmicNextAction.Done, 3, 2, 1, 2, SxmicRequestState.DONE) to PARTIAL,
            job(SxmicNextAction.Done, 3, 0, 3, 0, SxmicRequestState.DONE) to FAILED,
            job(SxmicNextAction.Done, 3, 3, 0, 0, SxmicRequestState.DONE).copy(outcome = "stored") to PARTIAL,
            job(SxmicNextAction.Done, 1, 0, 0, 0, SxmicRequestState.CANCELLED) to CANCELLED,
        )
        for ((job, state) in ends) {
            val record = accepted()
            assertEquals(state, ended(record, SxmicRunOutcome.Finished(job), NO_RECORD)?.current, "$job")
            assertEquals("computer".takeIf { state == CANCELLED }, row().cancelledBy)
        }
    }

    @Test fun anEndNobodyConfirmedIsUnconfirmedUntilTheComputerAnswers() = runTest {
        for (type in SxmicTransactionType.JOBS) {
            val record = accepted(type)
            val job = job(SxmicNextAction.Done, 3, 3, 0, 3, SxmicRequestState.DONE)
            val lost = SxmicOutcome.Failed(SxmicFailure.Unreachable)
            assertNull(ended(record, SxmicRunOutcome.Finished(job), lost))
            assertEquals(UNCONFIRMED, row().current)
            record.jobs.progress(job())
            record.jobs.settled(answer(RUNNING), 0)
            runCurrent()
            assertEquals(UNCONFIRMED, row().current)
            record.jobs.settled(answer(SUCCESS), 0)
            runCurrent()
            assertEquals(SUCCESS, row().current)
            record.jobs.settled(answer(FAILED), 0)
            record.jobs.paused(ID, "user_stop")
            runCurrent()
            assertEquals(SUCCESS, row().current, "it is over")
        }
    }

    @Test fun aRequestThatNeverRanKeepsNoTimeline() = runTest {
        for ((state, reason) in listOf(EXPIRED to "not_answered", CANCELLED to "pc_cancelled")) {
            dao.rows.value = emptyList()
            val record = record()
            record.requests.received(asked(SxmicTransactionType.SEND))
            record.jobs.settled(answer(state, TransactionCountsWire(), reason), 0)
            runCurrent()
            assertEquals(listOf(state, reason), listOf(row().current, row().reason))
            assertEquals(emptyList(), lines())
        }
        dao.rows.value = emptyList()
        val record = record()
        record.requests.received(asked(SxmicTransactionType.STREAM))
        record.requests.declined(ID)
        runCurrent()
        assertEquals(DECLINED, row().current)
    }

    @Test fun whatStopsItPausesItAndItGoesOn() = runTest {
        for (reason in listOf("user_stop", "fgs_timeout", "pc_unreachable", "reboot", "backend_restarted")) {
            val record = accepted()
            record.jobs.progress(job(sent = 1))
            record.jobs.paused(ID, reason)
            runCurrent()
            assertEquals(listOf(PAUSED, reason), listOf(row().current, row().reason))
            record.jobs.progress(job(sent = 1))
            runCurrent()
            assertEquals(listOf(RUNNING, null), listOf(row().current, row().reason))
            assertEquals(listOf("accepted", "receiving", "paused $reason", "resumed $reason"), lines())
        }
    }

    @Test fun computingPausedWhileSongsGoIsRunningUntilNothingMoves() = runTest {
        val record = accepted()
        record.jobs.progress(job(sent = 1).copy(computePaused = true))
        runCurrent()
        assertEquals(listOf(RUNNING, "compute_paused"), listOf(row().current, row().reason))
        record.jobs.progress(job(WAIT, sent = 3).copy(computePaused = true))
        runCurrent()
        assertEquals(listOf(PAUSED, "compute_paused"), listOf(row().current, row().reason))
        record.jobs.progress(job(WAIT, sent = 3))
        runCurrent()
        assertEquals(RUNNING, row().current)
        assertEquals(1, lines().count { it == "paused compute_paused" })
    }

    /** synthX was closed while computing was paused: that goes on until something says otherwise. */
    @Test fun aStopDoesNotEndThePauseOfComputing() = runTest {
        val record = accepted()
        record.jobs.progress(job(WAIT, sent = 3).copy(computePaused = true))
        record.jobs.paused(ID, "reboot")
        runCurrent()
        record.jobs.mirrored(answer(PAUSED, counts(onPhone = 0, computed = 0), "reboot"))
        runCurrent()
        assertEquals(listOf(PAUSED, "reboot"), listOf(row().current, row().reason))
        assertEquals(listOf("accepted", "receiving", "received", "paused compute_paused", "paused reboot"), lines())
    }

    @Test fun aConnectionThatDropsAgainSoonIsOneLine() = runTest {
        val record = accepted()
        fun dropAndReturn() {
            now += 10_000
            record.jobs.progress(job(sent = 1), lost = true)
            runCurrent()
            assertEquals(PAUSED, row().current)
            now += 10_000
            record.jobs.progress(job(sent = 1))
            runCurrent()
        }
        repeat(3) { dropAndReturn() }
        val line = jobDao.lines.value.getValue(ID).single { it.event == "paused" }
        assertEquals(3, line.times)
        now += SXMIC_REPEAT_MS
        dropAndReturn()
        assertEquals(2, lines().count { it == "paused connection_lost" })
    }

    /** synthX is open again and does nothing for the job yet: it stands as the computer says. */
    @Test fun aWaitingJobStandsAsTheComputerSays() = runTest {
        val record = accepted()
        val counts = counts(onPhone = 0, computed = 1)
        record.jobs.mirrored(answer(PAUSED, counts.copy(receivedBytes = 30), "compute_paused"))
        record.jobs.mirrored(answer(PAUSED, counts, "compute_paused"))
        runCurrent()
        assertEquals(30, row().job?.receivedBytes, "kept when the computer does not say it")
        assertEquals(listOf(PAUSED, "compute_paused", 1), listOf(row().current, row().reason, row().job?.computed))
        record.jobs.mirrored(answer(PAUSED, counts(onPhone = 0), "waiting_phone"))
        runCurrent()
        assertEquals(RUNNING, row().current, "this phone is there")
        record.jobs.mirrored(ID, SxmicRequestState.PAUSED, "backend_restarted")
        runCurrent()
        assertEquals(listOf(PAUSED, "backend_restarted"), listOf(row().current, row().reason))
    }

    @Test fun aNewProcessFindsARunningJobPaused() = runTest {
        accepted()
        val record = record()
        assertEquals(listOf(PAUSED, "connection_lost"), listOf(row().current, row().reason))
        record.jobs.progress(job())
        runCurrent()
        assertEquals(RUNNING, row().current)
    }

    /** A job that was open before this phone recorded jobs has no row, and gets none. */
    @Test fun aJobWithoutARequestInTheRecordIsLeftOut() = runTest {
        val record = record()
        record.jobs.progress(job())
        record.jobs.songs(ID, songs(SxmicSongStep.RECEIVED, "a"))
        assertNull(ended(record, SxmicRunOutcome.Finished(job()), SxmicOutcome.Ok(answer(SUCCESS))))
        assertEquals(emptyList(), dao.rows.value)
        assertEquals(emptyMap(), jobDao.songs.value)
    }

    /** A late word of an earlier step changes nothing, and a success leaves no song at "sent". */
    @Test fun aSongsResultOnlyGoesForward() = runTest {
        val record = accepted()
        record.jobs.songs(ID, songs(SxmicSongStep.ON_PHONE, "a"))
        runCurrent()
        record.jobs.songs(ID, songs(SxmicSongStep.RECEIVED, "a", "b"))
        runCurrent()
        assertEquals(listOf("on_phone", "received"), listOf("a", "b").map { jobDao.song(it)?.step })
        record.jobs.settled(answer(SUCCESS), 0)
        runCurrent()
        assertEquals(listOf("on_phone", "on_phone"), listOf("a", "b").map { jobDao.song(it)?.step })
    }

    /** What happens while the storage is slow is written together, and nothing waits for it. */
    @Test fun aThousandSongsAreGatheredWhileAWriteRuns() = runTest {
        val record = accepted()
        jobDao.writes = 0
        repeat(1_500) { record.jobs.songs(ID, songs(SxmicSongStep.RECEIVED, "s$it")) }
        record.jobs.progress(job(sent = 3))
        runCurrent()
        assertEquals(1_500, jobDao.songs.value.size)
        assertEquals(8, jobDao.writes, "1,500 songs in parts of 200")
    }

    @Test fun aFailedRecordIsLeftOutAndTheNextOneWritten() = runTest {
        val record = accepted()
        dao.failing = true
        jobDao.failing = true
        record.jobs.progress(job(sent = 1))
        record.jobs.songs(ID, songs(SxmicSongStep.RECEIVED, "a"))
        runCurrent()
        assertNull(ended(record, SxmicRunOutcome.Finished(job()), SxmicOutcome.Ok(answer(SUCCESS))), "answered anyway")
        dao.failing = false
        jobDao.failing = false
        record.jobs.songs(ID, songs(SxmicSongStep.RECEIVED, "b"))
        record.jobs.progress(job(sent = 2))
        runCurrent()
        assertEquals(2, row().job?.received)
        assertNotNull(jobDao.song("a"), "what could not be written is written with the next")
    }

    private companion object {
        const val ID = SxmicSyncFixtures.REQUEST_ID
        const val GONE = "gone"
        const val NOW = 1_767_226_800_000L
        val UPLOAD = SxmicNextAction.Upload(emptyList())
        val WAIT = SxmicNextAction.Wait(5)
        val NO_RECORD = SxmicOutcome.Failed(SxmicFailure.Server(SxmicErrorCode.NOT_FOUND, 404, false))
    }
}
