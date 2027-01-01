package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.sxmic.SxmicAcceptedBy
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicMetadataSummary
import com.v1per.synthx.data.sxmic.SxmicProblem
import com.v1per.synthx.data.sxmic.SxmicRequestKind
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
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The states of a transaction, which changes are allowed, and what each step of a library info leaves in the record. */
@OptIn(ExperimentalCoroutinesApi::class)
class SxmicTransactionRecorderTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm()

    private val dao = FakeTransactionDao()
    private var now = NOW

    private fun asked(
        id: String = ID,
        expiresAt: Long? = ASKED + 300,
        ahead: Long = 0,
        computer: String = "computer-a",
    ) = SxmicAsked(
        computerId = computer,
        computerName = "Example PC",
        phoneName = "Example phone",
        request = SxmicSyncFixtures.request(SxmicRequestKind.METADATA, id = id)
            .copy(createdAtSeconds = ASKED, expiresAtSeconds = expiresAt),
        aheadMillis = ahead,
    )

    private fun TestScope.recorder(from: () -> SxmicTransactionDao = { dao }) =
        SxmicTransactionRecorder(from, backgroundScope) { now }.also { runCurrent() }

    private fun row(id: String = ID) = assertNotNull(dao.row(id))

    private fun done(id: String = ID) =
        SxmicMetadataSendState.Done(id, SxmicMetadataSummary(entries = 12, missing = 2, covers = 9, files = 10), 4, 5)

    private fun answer(state: SxmicTransactionState, reason: String? = null, by: String? = null) =
        TransactionWire(ID, "library_info", state.wire, reason, by, askedAt = ASKED)

    @Test fun aStateThatIsOverNeverChanges() {
        val over = listOf(SUCCESS, PARTIAL, FAILED, CANCELLED, DECLINED, EXPIRED)
        assertEquals(over, SxmicTransactionState.entries.filter { it.isOver })
        for (type in listOf("library_info", "another type")) {
            for (before in over) {
                for (after in SxmicTransactionState.entries) {
                    assertEquals(false, SxmicTransactionRules.mayChange(type, before, after), "$before to $after")
                }
            }
        }
    }

    @Test fun onlyTheseChangesAreAllowed() {
        fun allowed(type: String, before: SxmicTransactionState) =
            SxmicTransactionState.entries.filter { SxmicTransactionRules.mayChange(type, before, it) }.toSet()

        val over = setOf(SUCCESS, PARTIAL, FAILED, CANCELLED, DECLINED, EXPIRED)
        assertEquals(
            setOf(RUNNING, FAILED, CANCELLED, DECLINED, EXPIRED, UNCONFIRMED),
            allowed("another type", WAITING),
        )
        assertEquals(setOf(PAUSED, SUCCESS, PARTIAL, FAILED, CANCELLED, UNCONFIRMED), allowed("another type", RUNNING))
        assertEquals(setOf(RUNNING, SUCCESS, PARTIAL, FAILED, CANCELLED, UNCONFIRMED), allowed("another type", PAUSED))
        assertEquals(over, allowed("another type", UNCONFIRMED))
        // Library information is all or nothing.
        assertEquals(setOf(SUCCESS, FAILED, CANCELLED, UNCONFIRMED), allowed("library_info", RUNNING))
        assertEquals(over - PARTIAL, allowed("library_info", UNCONFIRMED))
    }

    @Test fun aSendIsRecordedFromTheRequestToItsSuccess() = runTest {
        val recorder = recorder()
        recorder.received(asked(ahead = 2_000))
        runCurrent()
        assertEquals(WAITING, row().current)
        assertEquals(ASKED * 1_000 - 2_000, row().askedAt, "the computer's time by this phone's clock")
        assertEquals(
            listOf("computer-a", "Example PC", "Example phone"),
            row().run {
                listOf(computerId, computerName, phoneName)
            },
        )

        now += 5_000
        recorder.accepted(asked(), SxmicAcceptedBy.USER)
        runCurrent()
        assertEquals(RUNNING, row().current)
        assertEquals("user", row().acceptedBy)

        now += 3_000
        recorder.sendEnded(SxmicMetadataSendState.Sending(ID))
        recorder.sendEnded(done())
        runCurrent()
        assertEquals(SUCCESS, row().current)
        assertEquals(3_000, row().finishedAt!! - row().acceptedAt!!)
        assertEquals(listOf(10, 2, 4, 5), row().run { listOf(songs, missing, coversSent, coversHeld) })

        recorder.sendEnded(SxmicMetadataSendState.Closed(ID))
        recorder.settled(answer(CANCELLED), 0)
        recorder.declined(ID)
        runCurrent()
        assertEquals(SUCCESS, row().current, "it is over")
    }

    /** The accept is often written first: the request is then recorded with it. */
    @Test fun anAcceptWithoutItsRequestRecordsBoth() = runTest {
        val recorder = recorder()
        recorder.accepted(asked(), SxmicAcceptedBy.ALWAYS)
        recorder.received(asked())
        runCurrent()
        assertEquals(RUNNING, row().current)
        assertEquals("always", row().acceptedBy)
        assertEquals(1, dao.rows.value.size)
    }

    @Test fun onlyWhatTheComputerConfirmedIsAResult() = runTest {
        val ends = mapOf(
            SxmicMetadataSendState.Failed(ID, null, SxmicProblem.PHONE_ERROR) to FAILED,
            SxmicMetadataSendState.Failed(ID, SxmicFailure.Unreachable, null) to UNCONFIRMED,
            SxmicMetadataSendState.Failed(ID, null, null) to UNCONFIRMED,
            SxmicMetadataSendState.Closed(ID) to UNCONFIRMED,
            SxmicMetadataSendState.TimeLimit(ID) to UNCONFIRMED,
        )
        for ((end, state) in ends) {
            dao.rows.value = emptyList()
            val recorder = recorder()
            recorder.accepted(asked(), SxmicAcceptedBy.USER)
            recorder.sendEnded(end)
            runCurrent()
            assertEquals(state, row().current, "$end")
            assertEquals("phone_error".takeIf { state == FAILED }, row().reason)
            assertEquals(state == FAILED, row().finishedAt != null)
        }
    }

    @Test fun unconfirmedBecomesWhatTheComputerRecorded() = runTest {
        val recorder = recorder()
        recorder.accepted(asked(), SxmicAcceptedBy.USER)
        recorder.sendEnded(SxmicMetadataSendState.Failed(ID, SxmicFailure.Unreachable, null))
        recorder.settled(answer(RUNNING), 0)
        recorder.settled(TransactionWire(ID, "library_info", "something new"), 0)
        runCurrent()
        assertEquals(UNCONFIRMED, row().current, "the computer does not know it yet, or says something new")

        val answer = TransactionWire(
            ID, "library_info", "success", acceptedBy = "user", askedAt = ASKED, acceptedAt = ASKED + 10,
            finishedAt = ASKED + 17, songs = 10, missing = 2, coversSent = 4, coversHeld = 5,
        )
        recorder.settled(answer, aheadMillis = 1_000)
        runCurrent()
        assertEquals(SUCCESS, row().current)
        assertEquals((ASKED + 17) * 1_000 - 1_000, row().finishedAt)
        assertEquals(7_000, row().finishedAt!! - row().acceptedAt!!)
        assertEquals(listOf(10, 2, 4, 5), row().run { listOf(songs, missing, coversSent, coversHeld) })
    }

    @Test fun aRequestThatWentAwayBecomesWhatTheComputerSays() = runTest {
        for ((state, reason) in listOf(
            CANCELLED to "pc_cancelled",
            EXPIRED to "not_answered",
            FAILED to "metadata_timeout",
        )) {
            dao.rows.value = emptyList()
            val recorder = recorder()
            recorder.received(asked())
            recorder.settled(answer(state, reason, by = "computer".takeIf { state == CANCELLED }), 0)
            runCurrent()
            assertEquals(state, row().current)
            assertEquals(reason, row().reason)
            assertEquals("computer".takeIf { state == CANCELLED }, row().cancelledBy)
        }
    }

    @Test fun aDeclineIsRecorded() = runTest {
        val recorder = recorder()
        recorder.received(asked())
        recorder.declined(ID)
        runCurrent()
        assertEquals(DECLINED, row().current)
        assertEquals(now, row().finishedAt)
    }

    /** synthX was closed: a send it left running is unconfirmed, a request that still waits is not touched. */
    @Test fun aNewProcessClosesWhatTheLastOneLeft() = runTest {
        recorder().accepted(asked(), SxmicAcceptedBy.USER)
        recorder().received(asked("r_waiting00000"))
        runCurrent()
        recorder()
        runCurrent()
        assertEquals(UNCONFIRMED, row().current)
        assertEquals(WAITING, row("r_waiting00000").current)
    }

    /** With the computer away nobody says what became of it: it does not wait forever. A pickup moves the time. */
    @Test fun aRequestPastItsTimeIsUnconfirmed() = runTest {
        now = ASKED * 1_000
        val recorder = recorder()
        recorder.received(asked(expiresAt = ASKED + 60))
        runCurrent()
        recorder.received(asked(expiresAt = ASKED + 120))
        runCurrent()
        advanceTimeBy(60_000 + SxmicTransactionRecorder.EXPIRY_GRACE_MS + 1)
        runCurrent()
        assertEquals(WAITING, row().current, "picked up: it has more time")
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(UNCONFIRMED, row().current)

        // The same after synthX was closed meanwhile.
        dao.rows.value = emptyList()
        recorder.received(asked(expiresAt = null))
        runCurrent()
        dao.rows.value = listOf(row().copy(expiresAt = now - 1))
        recorder()
        advanceTimeBy(SxmicTransactionRecorder.EXPIRY_GRACE_MS + 1)
        runCurrent()
        assertEquals(UNCONFIRMED, row().current)
    }

    /** A step that cannot be written is left out; the next ones are written again. */
    @Test fun aFailedRecordIsLeftOut() = runTest {
        var opens = false
        val recorder = recorder { if (opens) dao else throw IOException("cannot be opened") }
        recorder.received(asked())
        assertEquals(emptyList(), recorder.unsettled("computer-a"), "answered all the same")
        opens = true
        dao.failing = true
        recorder.accepted(asked(), SxmicAcceptedBy.USER)
        assertEquals(emptyList(), recorder.unsettled("computer-a"))
        assertNull(dao.row(ID))
        dao.failing = false
        recorder.received(asked())
        runCurrent()
        assertEquals(WAITING, row().current)
        // The accept is lost again, and the success still counts.
        dao.failing = true
        recorder.accepted(asked(), SxmicAcceptedBy.USER)
        runCurrent()
        dao.failing = false
        recorder.sendEnded(done())
        runCurrent()
        assertEquals(SUCCESS, row().current)
    }

    private companion object {
        const val ID = SxmicSyncFixtures.REQUEST_ID
        const val ASKED = 1_767_226_800L
        const val NOW = ASKED * 1_000 + 500
    }
}
