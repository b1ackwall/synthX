package com.v1per.synthx.ui.screens.sxmic

import com.v1per.synthx.data.sxmic.SxmicAcceptedBy
import com.v1per.synthx.data.sxmic.SxmicErrorCode
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicRequest
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import com.v1per.synthx.data.sxmic.SxmicRequestState
import com.v1per.synthx.data.sxmic.SxmicTransferMode
import com.v1per.synthx.data.sxmic.TransactionCountsWire
import com.v1per.synthx.data.sxmic.TransactionWire
import com.v1per.synthx.data.sxmic.sync.SxmicRunOutcome
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures.PAIRING
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures.REQUEST_ID
import com.v1per.synthx.data.sxmic.sync.SxmicTransactionEntity
import com.v1per.synthx.data.sxmic.sync.SxmicTransactionState
import com.v1per.synthx.data.sxmic.sync.settle
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Transfers and deliveries in the record, with the real session and controller. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class SxmicJobTransactionFollowTest : SxmicViewModelTestBase() {
    private fun row(): SxmicTransactionEntity = assertNotNull(transactionRows.row(REQUEST_ID))

    private val asks get() = api.calls.count { it.startsWith("transaction") }

    private fun request(
        state: SxmicRequestState,
        phase: String = "uploading",
        action: String? = null,
        reason: String? = null,
    ) = SxmicSyncFixtures.request(state = state, action = action, reason = reason)
        .let { it.copy(job = it.job?.copy(phase = phase)) }

    private fun recorded(state: String, reason: String? = null, onPhone: Int = 0) {
        val counts = TransactionCountsWire(songs = 3, computed = 3, vectors = 3, onPhone = onPhone)
        api.onTransaction = { SxmicOutcome.Ok(TransactionWire(it, "download_compute", state, reason, counts = counts)) }
    }

    private fun accepted(request: SxmicRequest = request(SxmicRequestState.PICKED_UP)): SxmicViewModel {
        store.pairing = PAIRING
        answer(request)
        api.onAccept = { SxmicOutcome.Ok(request.copy(state = SxmicRequestState.IN_PROGRESS, job = JOB)) }
        return viewModel()
    }

    private fun next(request: SxmicRequest?) {
        answer(request)
        session!!.pingSoon()
    }

    @Test fun everyTypeIsRecordedFromItsRequestAndSaysWhoAccepted() {
        val types = mapOf(
            request(SxmicRequestState.PICKED_UP) to "download_compute",
            request(SxmicRequestState.PICKED_UP).copy(mode = SxmicTransferMode.STREAM) to "stream_compute",
            request(SxmicRequestState.PICKED_UP).copy(kind = SxmicRequestKind.DELIVER, mode = null) to "send_to_phone",
        )
        for ((request, type) in types) {
            newProcess()
            jobStore.clear()
            transactionRows.rows.value = emptyList()
            api.acceptedBy.clear()
            val vm = accepted(request)
            val visible = vm.show()
            assertEquals(listOf(type, "waiting"), row().run { listOf(this.type, state) })
            vm.acceptTransfer()
            assertEquals("running", row().state)
            assertEquals(listOf<SxmicAcceptedBy?>(SxmicAcceptedBy.USER), api.acceptedBy)
            visible.cancel()
        }
    }

    /** synthX was closed while the computer computed: open again, the vectors come without a popup, and it ends well. */
    @Test fun aWaitingJobGoesOnWithoutAskingAndEndsAsSuccess() = runTest {
        val vm = accepted()
        val first = vm.show()
        vm.acceptTransfer()
        assertEquals(1, serviceStarts)
        first.cancel()

        newProcess()
        answer(request(SxmicRequestState.IN_PROGRESS, phase = "delivering", action = "pull"))
        recorded("running")
        // Any page: only the app shell is there.
        val app = appViewModel()
        val again = app.show()
        assertEquals(2, serviceStarts)
        assertNull(controller().state.value.resume)
        assertNull(controller().state.value.prompt)
        assertEquals(0, api.calls.count { it.startsWith("pause") })
        val job = assertNotNull(session!!.storedJob.current.value)
        recorded("success", onPhone = 3)
        val outcome = SxmicRunOutcome.Finished(SxmicSyncFixtures.job(com.v1per.synthx.data.sxmic.SxmicNextAction.Done))
        val end = session!!.jobRecord.ended(job.requestId, outcome, api, 0)
        session!!.settle(job, outcome)
        assertEquals(SxmicTransactionState.SUCCESS, end?.current)
        assertEquals(3, row().job?.onPhone)
        again.cancel()
    }

    /** An older sXmic, which cannot be told of a cancel: to it the user stopped the job. */
    @Test fun withAnOlderSxmicACancelHerePausesIt() {
        val vm = accepted()
        val visible = vm.show()
        vm.acceptTransfer()
        recorded("running")
        api.onCancel = { SxmicOutcome.Failed(SxmicFailure.Server(SxmicErrorCode.NOT_FOUND, 404, false)) }
        api.onRequest = { SxmicOutcome.Ok(request(SxmicRequestState.IN_PROGRESS, action = "upload")) }
        vm.cancelTransfer()
        assertEquals(listOf("paused", "user_stop"), row().run { listOf(state, reason) })
        next(request(SxmicRequestState.IN_PROGRESS, action = "upload"))
        assertEquals("paused", row().state, "the computer answered before it heard of it")
        // The computer ends it later.
        recorded("cancelled", "pc_cancelled")
        next(null)
        assertEquals("cancelled", row().state)
        visible.cancel()
    }

    @Test fun anOpenJobStandsAsTheComputerSaysWhileThisPhoneDoesNothing() {
        val vm = accepted()
        val visible = vm.show()
        vm.acceptTransfer()
        val before = asks
        next(request(SxmicRequestState.IN_PROGRESS, action = "upload"))
        assertEquals(before, asks, "this phone works on it and knows better")
        recorded("paused", "compute_paused")
        next(request(SxmicRequestState.IN_PROGRESS, phase = "computing", action = "wait"))
        session!!.setServiceRunning(false)
        next(request(SxmicRequestState.IN_PROGRESS, phase = "computing", action = "wait"))
        assertEquals(listOf("paused", "compute_paused"), row().run { listOf(state, reason) })
        visible.cancel()
    }

    /** The computer answers before it hears that this phone stopped the job. */
    @Test fun anAnswerFromBeforeAStopDoesNotUndoIt() = runTest {
        val vm = accepted()
        val visible = vm.show()
        vm.acceptTransfer()
        session!!.setServiceRunning(false)
        session!!.storedJob.update { it.copy(serviceRunning = false, lastPause = "fgs_timeout", pauseReported = true) }
        recorded("running")
        next(request(SxmicRequestState.IN_PROGRESS, action = "upload"))
        assertEquals(listOf("paused", "fgs_timeout"), row().run { listOf(state, reason) })
        visible.cancel()
    }

    /** An older sXmic has no record: the request itself says whether the job is paused. */
    @Test fun anOlderSxmicsOpenJobFollowsItsRequest() {
        val vm = accepted()
        val visible = vm.show()
        vm.acceptTransfer()
        session!!.setServiceRunning(false)
        next(request(SxmicRequestState.PAUSED, action = "wait", reason = "backend_restarted"))
        assertEquals(listOf("paused", "backend_restarted"), row().run { listOf(state, reason) })
        val before = asks
        next(request(SxmicRequestState.PAUSED, action = "wait", reason = "backend_restarted"))
        assertEquals(before, asks, "asked once")
        next(null)
        assertEquals("unconfirmed", row().state, "it ended, and nobody says how")
        visible.cancel()
    }

    @Test fun aFailedRecordDoesNotStopATransfer() {
        transactionRows.failing = true
        jobRows.failing = true
        val vm = accepted()
        val visible = vm.show()
        vm.acceptTransfer()
        assertEquals(1, serviceStarts)
        assertNull(vm.syncState.value.error)
        visible.cancel()
    }

    private companion object {
        val JOB = request(SxmicRequestState.IN_PROGRESS).job

        private fun request(state: SxmicRequestState) = SxmicSyncFixtures.request(state = state, action = "upload")
    }
}
