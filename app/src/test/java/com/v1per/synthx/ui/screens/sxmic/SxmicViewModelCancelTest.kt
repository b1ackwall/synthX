package com.v1per.synthx.ui.screens.sxmic

import com.v1per.synthx.R
import com.v1per.synthx.data.sxmic.SxmicErrorCode
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicNextAction
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicPing
import com.v1per.synthx.data.sxmic.SxmicRequestState
import com.v1per.synthx.data.sxmic.TransactionCountsWire
import com.v1per.synthx.data.sxmic.TransactionWire
import com.v1per.synthx.data.sxmic.sync.SxmicCancelStore
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures.LAPTOP
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures.PAIRING
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures.REQUEST_ID
import com.v1per.synthx.data.sxmic.sync.SxmicTransactionState
import com.v1per.synthx.data.sxmic.sync.SxmicWaitingCancel
import com.v1per.synthx.data.sxmic.SxmicComputer
import kotlinx.coroutines.cancel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Cancel transfer: the job is over here at once, and its computer hears of it before anything else. */
internal class SxmicViewModelCancelTest : SxmicViewModelTestBase() {
    private val offline = SxmicOutcome.Failed(SxmicFailure.Unreachable)
    private val running = SxmicSyncFixtures.request(state = SxmicRequestState.IN_PROGRESS, action = "upload")

    private fun row() = assertNotNull(transactionRows.row(REQUEST_ID))

    private fun listed() = row().toRow()

    private fun recorded(state: String, reason: String? = null, by: String? = null) {
        val counts = TransactionCountsWire(songs = 3, computed = 2, vectors = 3, onPhone = 1)
        api.onTransaction = {
            SxmicOutcome.Ok(TransactionWire(it, "download_compute", state, reason, by, counts = counts))
        }
    }

    /** An accepted transfer, with the service running. */
    private fun accepted(): SxmicViewModel {
        store.pairing = PAIRING
        answer(SxmicSyncFixtures.request(state = SxmicRequestState.PICKED_UP))
        val vm = viewModel()
        vm.show()
        answer(running)
        vm.acceptTransfer()
        assertEquals(1, serviceStarts)
        api.calls.clear()
        return vm
    }

    private fun goOffline() {
        service.pingResult = { offline }
        api.onCancel = { offline }
    }

    private fun assertWaiting(vm: SxmicViewModel) {
        assertEquals(SxmicCancelNotice.WAITING, vm.syncState.value.cancelNotice)
        assertNull(vm.syncState.value.job)
        assertNull(vm.syncState.value.resume)
        assertNull(vm.uiState.value.lock)
        assertTrue(row().current.isOpen, "no final state before the answer")
        assertEquals(SxmicTransactionState.UNCONFIRMED, listed().state)
        assertEquals(R.string.sxmic_cancel_waiting, SxmicTransactionText.reason(listed()))
    }

    private fun assertCancelled(vm: SxmicViewModel) {
        val state = vm.syncState.value
        assertNull(state.cancelNotice)
        assertEquals(R.string.sxmic_transaction_cancelled, SxmicSyncText.state(assertNotNull(state.job)))
        assertEquals(SxmicTransactionState.CANCELLED, listed().state)
        assertEquals(R.string.sxmic_transaction_reason_cancelled_here, SxmicTransactionText.reason(listed()))
        assertEquals(1, row().job?.onPhone, "the count reached")
        assertEquals(emptyList(), SxmicCancelStore(folder.root).load())
    }

    @Test fun aCancelEndsTheJobOnBothSides() {
        val vm = accepted()
        recorded("cancelled", "phone_cancelled", "phone")
        answer(null)
        vm.cancelTransfer()
        assertEquals(1, serviceCancels)
        assertEquals("cancel $REQUEST_ID", api.calls.first())
        assertTrue(api.calls.none { it.startsWith("pause") })
        assertNull(jobStore.load())
        assertCancelled(vm)
    }

    @Test fun withThePcGoneItIsOverHereAndToldAfterARestartBeforeAnythingElse() {
        goOffline()
        val first = accepted().also { goOffline() }
        first.cancelTransfer()
        assertWaiting(first)

        newProcess()
        val vm = viewModel()
        val visible = vm.show()
        assertWaiting(vm)
        assertEquals(0, api.calls.count { it.startsWith("pause") })

        // Its computer is back and still counts on this phone.
        api.calls.clear()
        recorded("cancelled", "phone_cancelled", "phone")
        var told = false
        val order = mutableListOf<String>()
        api.onCancel = {
            told = true
            order += "cancel"
            SxmicOutcome.Ok(running.copy(state = SxmicRequestState.CANCELLED, reason = "phone_cancelled"))
        }
        service.pingResult = {
            order += "ping"
            SxmicOutcome.Ok(SxmicPing(10, if (told) emptyList() else listOf(running)))
        }
        session!!.pingSoon()
        assertEquals(listOf("cancel", "ping"), order.take(2))
        assertCancelled(vm)
        assertEquals(1, serviceStarts, "nothing was offered or started again")
        session!!.pingSoon()
        assertEquals(1, api.calls.count { it.startsWith("cancel") })
        visible.cancel()
    }

    @Test fun aJobThatHadEndedOtherwiseShowsItsRealResult() {
        val vm = accepted()
        goOffline()
        vm.cancelTransfer()
        recorded("success")
        api.onCancel = { SxmicOutcome.Ok(running.copy(state = SxmicRequestState.DONE)) }
        answer(null)
        session!!.pingSoon()
        assertEquals(SxmicTransactionState.SUCCESS, listed().state)
        assertEquals(R.string.sxmic_transaction_success, SxmicSyncText.state(assertNotNull(vm.syncState.value.job)))
        assertNull(vm.syncState.value.cancelNotice)
    }

    /** What the stopping run still reports is no news, and no stored job comes back. */
    @Test fun nothingOfTheRunBringsItBack() {
        val vm = accepted()
        goOffline()
        vm.cancelTransfer()
        val job = SxmicSyncFixtures.job(SxmicNextAction.Wait(5))
        session!!.jobRecord.progress(job)
        session!!.jobRecord.progress(job, lost = true)
        assertWaiting(vm)
    }

    /** synthX was killed after it stored the cancel and before it forgot the job. */
    @Test fun aHalfWrittenCancelCounts() {
        accepted()
        goOffline()
        assertNotNull(jobStore.load())
        SxmicCancelStore(folder.root).save(listOf(SxmicWaitingCancel(PAIRING.deviceId, REQUEST_ID)))
        newProcess()
        val vm = viewModel()
        val visible = vm.show()
        assertNull(jobStore.load())
        assertNull(vm.uiState.value.lock)
        assertEquals(SxmicCancelNotice.WAITING, vm.syncState.value.cancelNotice)
        visible.cancel()
    }

    /** The computer answers the heartbeat but fails on the cancel: what it lists is not taken up again. */
    @Test fun aListedJobIsIgnoredWhileItsCancelWaits() {
        val vm = accepted()
        val broken = SxmicOutcome.Failed(SxmicFailure.Server(SxmicErrorCode.INTERNAL_ERROR, 500, true))
        api.onCancel = { broken }
        answer(running)
        recorded("running")
        vm.cancelTransfer()
        session!!.pingSoon()
        assertWaiting(vm)
        vm.close()
        val again = viewModel()
        val visible = again.show()
        session!!.pingSoon()
        assertWaiting(again)
        assertEquals(1, serviceStarts)
        assertTrue(api.calls.none { it.startsWith("pause") || it.startsWith("resume") })
        visible.cancel()
    }

    /** The heartbeat's answer was on its way as the computer took the cancel. */
    @Test fun anAnswerFromBeforeTheCancelOffersNothing() {
        val vm = accepted()
        recorded("cancelled", "phone_cancelled", "phone")
        answer(running)
        vm.cancelTransfer()
        vm.close()
        val again = viewModel()
        val visible = again.show()
        session!!.pingSoon()
        assertNull(jobStore.load())
        assertNull(again.syncState.value.resume)
        assertEquals(1, serviceStarts)
        assertTrue(api.calls.none { it.startsWith("pause") })
        visible.cancel()
    }

    @Test fun twoComputersCanEachHaveOneWaiting() {
        val first = accepted()
        store.saved[LAPTOP.computerId] = SxmicComputer(LAPTOP, "Example laptop", 100L)
        goOffline()
        first.cancelTransfer()
        SxmicCancelStore(folder.root).run {
            save(load() + SxmicWaitingCancel(LAPTOP.deviceId, OTHER_REQUEST))
        }
        newProcess()
        val vm = viewModel()
        val visible = vm.show()
        val page = { vm.syncState.value.cancelNotice }
        vm.selectComputer(LAPTOP.computerId)
        assertEquals(SxmicCancelNotice.WAITING, page())
        api.calls.clear()
        api.onCancel = {
            SxmicOutcome.Ok(running.copy(id = it, state = SxmicRequestState.CANCELLED, reason = "phone_cancelled"))
        }
        answer(null)
        session!!.pingSoon()
        assertEquals(listOf("cancel $OTHER_REQUEST"), api.calls.filter { it.startsWith("cancel") })
        assertNull(page())
        api.calls.clear()
        vm.selectComputer(PAIRING.computerId)
        assertEquals(listOf("cancel $REQUEST_ID"), api.calls.filter { it.startsWith("cancel") })
        assertNull(page())
        visible.cancel()
    }

    @Test fun unpairingForgetsWhatWaits() {
        val vm = accepted()
        goOffline()
        vm.cancelTransfer()
        vm.requestUnpair()
        vm.confirmUnpair()
        assertEquals(emptyList(), SxmicCancelStore(folder.root).load())
        assertNull(vm.syncState.value.cancelNotice)
    }

    /** Stop is no cancel: the transfer is paused and resuming asks first. */
    @Test fun stopTellsNoCancel() {
        val vm = accepted()
        vm.stopTransfer()
        assertEquals(1, serviceStops)
        assertEquals(0, serviceCancels)
        assertNotNull(jobStore.load())
        assertTrue(api.calls.none { it.startsWith("cancel") })
    }

    private companion object {
        const val OTHER_REQUEST = "r_OtherOther12"
    }
}
