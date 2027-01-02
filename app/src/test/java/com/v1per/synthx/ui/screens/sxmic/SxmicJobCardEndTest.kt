package com.v1per.synthx.ui.screens.sxmic

import com.v1per.synthx.R
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicNextAction
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicRequestState
import com.v1per.synthx.data.sxmic.TransactionCountsWire
import com.v1per.synthx.data.sxmic.TransactionWire
import com.v1per.synthx.data.sxmic.sync.SxmicJobProgress
import com.v1per.synthx.data.sxmic.sync.SxmicRunOutcome
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures.PAIRING
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures.REQUEST_ID
import com.v1per.synthx.data.sxmic.sync.settle
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The transfer card right after a job ended, while the computer holds the next heartbeat. */
internal class SxmicJobCardEndTest : SxmicViewModelTestBase() {
    private val said = mutableListOf<Int>()

    private fun progress(state: SxmicRequestState, phase: String) = SxmicJobProgress(
        requestId = REQUEST_ID, jobId = SxmicSyncFixtures.JOB_ID, mode = "download", phase = phase, state = state,
        queuePosition = null, songsDone = 2, songsTotal = 2, bytesDone = 2, bytesTotal = 2, vectorsAcked = 3,
        vectorsTotal = 3, mayDisconnect = false,
    )

    private fun card(vm: SxmicViewModel) = assertNotNull(vm.syncState.value.job)

    /** As the service does: the last progress, the record, the stored job, then it reports itself stopped. */
    private fun end(state: SxmicRequestState): SxmicViewModel {
        store.pairing = PAIRING
        answer(SxmicSyncFixtures.request(state = SxmicRequestState.PICKED_UP))
        val vm = viewModel()
        vm.show()
        vm.acceptTransfer()
        val session = session!!
        session.publishProgress(progress(SxmicRequestState.IN_PROGRESS, "delivering"))
        service.hold = { awaitCancellation() }
        session.publishProgress(progress(state, "finished"))
        said += SxmicSyncText.state(card(vm))
        val job = assertNotNull(session.storedJob.current.value)
        val outcome = SxmicRunOutcome.Finished(SxmicSyncFixtures.job(SxmicNextAction.Done, state))
        runBlocking {
            val result = session.jobRecord.ended(job.requestId, outcome, api, 0)
            said += SxmicSyncText.state(card(vm))
            session.settle(job, outcome, result)
        }
        session.setServiceRunning(false)
        said += SxmicSyncText.state(card(vm))
        return vm
    }

    private fun recorded(state: String) {
        val counts = TransactionCountsWire(songs = 3, computed = 3, vectors = 3, onPhone = 3)
        api.onTransaction = { SxmicOutcome.Ok(TransactionWire(it, "download_compute", state, counts = counts)) }
    }

    @Test fun everyEndIsShownAtOnceInTheTransactionsWords() {
        val ends = mapOf(
            "success" to Pair(SxmicRequestState.DONE, R.string.sxmic_transaction_success),
            "partial" to Pair(SxmicRequestState.DONE, R.string.sxmic_transaction_partial),
            "failed" to Pair(SxmicRequestState.FAILED, R.string.sxmic_transaction_failed),
            "cancelled" to Pair(SxmicRequestState.CANCELLED, R.string.sxmic_transaction_cancelled),
        )
        for ((recorded, end) in ends) {
            newProcess()
            jobStore.clear()
            transactionRows.rows.value = emptyList()
            service.hold = {}
            said.clear()
            recorded(recorded)
            val vm = end(end.first)
            val running = R.string.sxmic_state_in_progress
            assertEquals(listOf(running, running, end.second), said, recorded)
            val job = card(vm)
            assertTrue(job.isOver && !job.running, recorded)
            assertEquals(transactionRows.row(REQUEST_ID)?.toRow(), job.end, recorded)
            assertNull(vm.uiState.value.lock, "$recorded: nothing is left to cancel")
            assertTrue(!vm.syncState.value.stored, recorded)
        }
    }

    /** The result could not be read: the card still says one thing, and the recorded result takes its place. */
    @Test fun anEndWithoutAResultIsReadWithTheNextAnswer() {
        api.onTransaction = { SxmicOutcome.Failed(SxmicFailure.Unreachable) }
        val vm = end(SxmicRequestState.DONE)
        assertEquals(R.string.sxmic_state_done, said.last())
        recorded("partial")
        service.hold = {}
        answer(null)
        session!!.pingSoon()
        assertEquals(R.string.sxmic_transaction_partial, SxmicSyncText.state(card(vm)))
        assertNull(vm.uiState.value.lock)
    }

    /** synthX was closed as it ended: the page reads the end and says the same as the transaction. */
    @Test fun anEndNobodySawIsReadWithItsResult() {
        store.pairing = PAIRING
        recorded("partial")
        answer(SxmicSyncFixtures.request(state = SxmicRequestState.PICKED_UP))
        val first = viewModel()
        first.show()
        first.acceptTransfer()
        newProcess()
        val reading = CompletableDeferred<Unit>()
        api.onRequest = {
            reading.complete(Unit)
            SxmicOutcome.Ok(SxmicSyncFixtures.request(state = SxmicRequestState.DONE))
        }
        answer(null)
        val vm = viewModel()
        vm.show()
        assertTrue(reading.isCompleted)
        assertEquals(R.string.sxmic_transaction_partial, SxmicSyncText.state(card(vm)))
        assertNull(jobStore.load())
    }
}
