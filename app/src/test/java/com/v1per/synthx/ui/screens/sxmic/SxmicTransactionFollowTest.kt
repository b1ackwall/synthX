package com.v1per.synthx.ui.screens.sxmic

import com.v1per.synthx.data.sxmic.SxmicAcceptedBy
import com.v1per.synthx.data.sxmic.SxmicErrorCode
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicMetadataSummary
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import com.v1per.synthx.data.sxmic.SxmicRequestState
import com.v1per.synthx.data.sxmic.TransactionWire
import com.v1per.synthx.data.sxmic.sync.SxmicMetadataSendState
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures.LAPTOP
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures.PAIRING
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures.REQUEST_ID
import com.v1per.synthx.data.sxmic.sync.SxmicTransactionEntity
import com.v1per.synthx.data.sxmic.sync.SxmicTransactionState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Library info in the record of transactions, from the computer's request to its end, with the real session and controller. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class SxmicTransactionFollowTest : SxmicViewModelTestBase() {
    private fun metadata(state: SxmicRequestState) =
        SxmicSyncFixtures.request(kind = SxmicRequestKind.METADATA, state = state)

    private fun row(): SxmicTransactionEntity = assertNotNull(transactionRows.row(REQUEST_ID))

    private val asks get() = api.calls.count { it.startsWith("transaction") }

    /** The computer says how the request ended. */
    private fun recorded(state: String, reason: String? = null, by: String? = null) {
        api.onTransaction = { SxmicOutcome.Ok(TransactionWire(it, "library_info", state, reason, by, finishedAt = 9)) }
    }

    /** The computer asks, and the prompt is open. */
    private fun asked(always: Boolean = false): SxmicViewModel {
        store.pairing = if (always) PAIRING.withMetadataAlwaysAllowed() else PAIRING
        answer(metadata(SxmicRequestState.PENDING))
        api.onPickup = { SxmicOutcome.Ok(metadata(SxmicRequestState.PICKED_UP)) }
        api.onAccept = { SxmicOutcome.Ok(metadata(SxmicRequestState.ACCEPTED)) }
        return viewModel()
    }

    /** The next answer of the computer no longer lists the request. */
    private fun requestGone() {
        answer(null)
        session!!.pingSoon()
    }

    @Test fun aRequestAcceptedByHandIsRecordedAsItHappens() {
        val sending = CompletableDeferred<Unit>()
        metadataResult = {
            sending.await()
            SxmicMetadataSendState.Done(it, SxmicMetadataSummary(3, 1, 1, 2), coversSent = 1, coversHeld = 2)
        }
        val vm = asked()
        val visible = vm.show()
        assertEquals(SxmicTransactionState.WAITING, row().current)
        assertEquals(PAIRING.computerId, row().computerId)
        answer(metadata(SxmicRequestState.ACCEPTED))
        vm.acceptTransfer()
        assertEquals(SxmicTransactionState.RUNNING, row().current)
        assertEquals("user", row().acceptedBy)
        assertEquals(listOf<SxmicAcceptedBy?>(SxmicAcceptedBy.USER), api.acceptedBy, "the computer is told")
        sending.complete(Unit)
        assertEquals(SxmicTransactionState.SUCCESS, row().current)
        assertEquals(listOf(2, 1, 1, 2), row().run { listOf(songs, missing, coversSent, coversHeld) })
        requestGone()
        assertEquals(0, asks, "its end is known")
        visible.cancel()
    }

    @Test fun anAlwaysAllowedRequestSaysSo() {
        val visible = asked(always = true).show()
        assertEquals(SxmicTransactionState.SUCCESS, row().current)
        assertEquals("always", row().acceptedBy)
        assertEquals(listOf<SxmicAcceptedBy?>(SxmicAcceptedBy.ALWAYS), api.acceptedBy)
        visible.cancel()
    }

    @Test fun aDeclineIsRecordedAndNotAskedAbout() {
        val vm = asked()
        val visible = vm.show()
        answer(null)
        vm.declineTransfer()
        assertEquals(SxmicTransactionState.DECLINED, row().current)
        assertEquals(0, asks)
        visible.cancel()
    }

    @Test fun aRequestThatGoesAwayIsAskedAboutOnceItIsNoLongerOpen() {
        recorded("cancelled", "pc_cancelled", "computer")
        val visible = asked().show()
        session!!.pingSoon()
        assertEquals(0, asks, "the computer still lists it")
        assertEquals(SxmicTransactionState.WAITING, row().current)
        requestGone()
        assertEquals(SxmicTransactionState.CANCELLED, row().current)
        assertEquals("computer", row().cancelledBy)
        session!!.pingSoon()
        assertEquals(1, asks)
        visible.cancel()
    }

    /** The connection drops before the computer confirms: unconfirmed, until it says how it ended. */
    @Test fun aLostSendIsSettledWhenTheComputerAnswersAgain() {
        metadataResult = { SxmicMetadataSendState.Failed(it, SxmicFailure.Unreachable, null) }
        val vm = asked()
        val visible = vm.show()
        answer(metadata(SxmicRequestState.IN_PROGRESS))
        vm.acceptTransfer()
        assertEquals(SxmicTransactionState.UNCONFIRMED, row().current)
        assertEquals(0, asks, "the computer still lists it")
        api.onTransaction = { SxmicOutcome.Failed(SxmicFailure.Unreachable) }
        requestGone()
        assertEquals(1, asks)
        assertEquals(SxmicTransactionState.UNCONFIRMED, row().current)
        recorded("failed", "backend_restarted")
        session!!.pingSoon()
        assertEquals(SxmicTransactionState.FAILED, row().current)
        assertEquals("backend_restarted", row().reason)
        visible.cancel()
    }

    /** Cancelled on the computer during a send: asked about once the send is over, without waiting for the next answer. */
    @Test fun aRunningSendIsNotAskedAboutUntilItEnds() {
        val sending = CompletableDeferred<SxmicMetadataSendState>()
        metadataResult = { sending.await() }
        recorded("cancelled", "pc_cancelled", "computer")
        val vm = asked()
        val visible = vm.show()
        vm.acceptTransfer()
        requestGone()
        assertEquals(0, asks)
        assertEquals(SxmicTransactionState.RUNNING, row().current)
        sending.complete(SxmicMetadataSendState.Closed(REQUEST_ID))
        assertEquals(1, asks)
        assertEquals(SxmicTransactionState.CANCELLED, row().current)
        visible.cancel()
    }

    /** synthX was closed during a send: the next process asks, and sends nothing again. */
    @Test fun aSendOfAnEarlierProcessIsSettledToo() {
        metadataResult = { CompletableDeferred<SxmicMetadataSendState>().await() }
        val vm = asked()
        val visible = vm.show()
        vm.acceptTransfer()
        assertEquals(SxmicTransactionState.RUNNING, row().current)
        visible.cancel()

        newProcess()
        recorded("failed", "metadata_timeout")
        answer(null)
        val again = viewModel().show()
        assertEquals(SxmicTransactionState.FAILED, row().current)
        assertEquals(1, metadataSends.size)
        again.cancel()
    }

    /** An older sXmic has no such path: what is not known stays unconfirmed, and it is asked once. */
    @Test fun anOlderSxmicLeavesItUnconfirmed() {
        val visible = asked().show()
        requestGone()
        assertEquals(SxmicTransactionState.UNCONFIRMED, row().current)
        session!!.pingSoon()
        session!!.pingSoon()
        assertEquals(1, asks)
        visible.cancel()
    }

    /** Only NOT_FOUND means that there is no answer. */
    @Test fun anotherErrorIsAskedAboutAgain() {
        api.onTransaction = { SxmicOutcome.Failed(SxmicFailure.Server(SxmicErrorCode.UNKNOWN, 500, true)) }
        val visible = asked().show()
        requestGone()
        session!!.pingSoon()
        assertEquals(SxmicTransactionState.WAITING, row().current)
        assertEquals(2, asks)
        visible.cancel()
    }

    @Test fun aComputerIsAskedOnlyAboutItsOwn() {
        store.pairing = PAIRING
        answer(null)
        transactionRows.rows.value = listOf(
            SxmicTransactionEntity(
                id = REQUEST_ID,
                type = "library_info",
                computerId = LAPTOP.computerId,
                computerName = null,
                phoneName = "Example phone",
                state = "unconfirmed",
                askedAt = 1,
            ),
        )
        val visible = viewModel().show()
        session!!.pingSoon()
        assertEquals(0, asks)
        visible.cancel()
    }

    @Test fun transfersAndPlaysAreNotRecordedYet() {
        store.pairing = PAIRING
        for (kind in listOf(SxmicRequestKind.TRANSFER, SxmicRequestKind.HISTORY)) {
            newProcess()
            answer(SxmicSyncFixtures.request(kind = kind, state = SxmicRequestState.PICKED_UP))
            api.onAccept =
                { SxmicOutcome.Ok(SxmicSyncFixtures.request(kind = kind, state = SxmicRequestState.ACCEPTED)) }
            val vm = viewModel()
            val visible = vm.show()
            vm.acceptTransfer()
            assertEquals(emptyList(), transactionRows.rows.value, "$kind")
            visible.cancel()
        }
        assertTrue(api.acceptedBy.all { it == null }, "and say nothing new to the computer")
    }

    /** The record cannot be written at all: the library information arrives all the same. */
    @Test fun aFailedRecordDoesNotStopTheSend() {
        transactionRows.failing = true
        val vm = asked()
        val visible = vm.show()
        vm.acceptTransfer()
        assertEquals(listOf(REQUEST_ID), metadataSends)
        assertIs<SxmicMetadataSendState.Done>(session!!.work.metadataSend.value)
        assertNull(vm.syncState.value.error)
        visible.cancel()
    }
}
