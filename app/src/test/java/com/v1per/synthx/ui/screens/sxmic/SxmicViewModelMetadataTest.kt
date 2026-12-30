package com.v1per.synthx.ui.screens.sxmic

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.CompletableDeferred
import com.v1per.synthx.R
import com.v1per.synthx.data.sxmic.SxmicErrorCode
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import com.v1per.synthx.data.sxmic.SxmicRequestState
import com.v1per.synthx.data.sxmic.sync.SxmicMetadataSendState
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures.PAIRING
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures.REQUEST_ID
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A `metadata` request on the page (PROTOCOL.md 7.5, 10.11): pickup, the prompt with the phone's own count, one send
 * on Accept, and "Always allow for this PC", which is stored with the pairing and accepts later requests at once.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class SxmicViewModelMetadataTest : SxmicViewModelTestBase() {
    private fun metadata(state: SxmicRequestState) =
        SxmicSyncFixtures.request(kind = SxmicRequestKind.METADATA, state = state)

    @Test fun aMetadataRequestIsPromptedWithTheOwnCountAndSentOnceOnAccept() {
        store.pairing = PAIRING
        answer(metadata(SxmicRequestState.PENDING))
        api.onPickup = { SxmicOutcome.Ok(metadata(SxmicRequestState.PICKED_UP)) }
        api.onAccept = { SxmicOutcome.Ok(metadata(SxmicRequestState.ACCEPTED)) }
        val vm = viewModel()
        val visible = vm.show()
        assertTrue("pickup $REQUEST_ID" in api.calls)
        val prompt = assertNotNull(vm.syncState.value.prompt)
        assertEquals(SxmicRequestKind.METADATA, prompt.kind)
        assertEquals(7, prompt.ownSongs)
        assertTrue(vm.syncState.value.promptDialogVisible)
        assertFalse(vm.syncState.value.alwaysAllow, "the box starts unticked")
        assertEquals(emptyList(), metadataSends, "nothing is sent before Accept")

        answer(metadata(SxmicRequestState.ACCEPTED))
        vm.acceptTransfer()
        assertTrue("accept $REQUEST_ID" in api.calls)
        assertEquals(listOf(REQUEST_ID), metadataSends)
        assertIs<SxmicMetadataSendState.Done>(session!!.work.metadataSend.value)
        assertNull(vm.syncState.value.prompt)
        assertNull(vm.syncState.value.job, "no progress on the phone: the PC shows it")
        assertEquals(0, serviceStarts, "no transfer")
        assertEquals(1, workStarts, "the service keeps the app in the foreground meanwhile")
        assertNull(jobStore.load(), "no job")
        assertFalse(assertNotNull(store.pairing).metadataAlwaysAllowed, "unticked: nothing stored")

        // Later heartbeats with the request still open start nothing again.
        answer(metadata(SxmicRequestState.IN_PROGRESS))
        session!!.pingSoon()
        assertEquals(listOf(REQUEST_ID), metadataSends)
        visible.cancel()
    }

    @Test fun alwaysAllowIsStoredOnAcceptAndLaterRequestsAreAcceptedWithoutAPrompt() {
        store.pairing = PAIRING
        answer(metadata(SxmicRequestState.PICKED_UP))
        api.onAccept = { SxmicOutcome.Ok(metadata(SxmicRequestState.ACCEPTED)) }
        val vm = viewModel()
        val visible = vm.show()
        assertNotNull(vm.syncState.value.prompt)
        vm.setAlwaysAllow(true)
        answer(metadata(SxmicRequestState.ACCEPTED))
        vm.acceptTransfer()
        assertTrue(assertNotNull(store.pairing).metadataAlwaysAllowed, "stored with the pairing")
        assertTrue(session!!.metadataAlwaysAllowed())

        val next = "r_NEXTreq0000a"
        val pending = SxmicSyncFixtures.request(SxmicRequestKind.METADATA, SxmicRequestState.PENDING, id = next)
        val picked = SxmicSyncFixtures.request(SxmicRequestKind.METADATA, SxmicRequestState.PICKED_UP, id = next)
        val accepted = SxmicSyncFixtures.request(SxmicRequestKind.METADATA, SxmicRequestState.ACCEPTED, id = next)
        api.onPickup = { SxmicOutcome.Ok(picked) }
        api.onAccept = { SxmicOutcome.Ok(accepted) }
        answer(pending)
        session!!.pingSoon()
        assertTrue("pickup $next" in api.calls && "accept $next" in api.calls, "calls: ${api.calls}")
        assertNull(vm.syncState.value.prompt, "no prompt")
        assertFalse(vm.syncState.value.promptDialogVisible)
        assertEquals(listOf(REQUEST_ID, next), metadataSends)
        assertEquals(2, workStarts, "the same path without a prompt")
        visible.cancel()
    }

    /** Declining with the box ticked stores nothing; transfers are always prompted. */
    @Test fun alwaysAllowCoversOnlyAcceptedMetadataRequests() {
        store.pairing = PAIRING.withMetadataAlwaysAllowed()
        answer(SxmicSyncFixtures.request(state = SxmicRequestState.PICKED_UP))
        val vm = viewModel()
        val visible = vm.show()
        assertEquals(SxmicRequestKind.TRANSFER, assertNotNull(vm.syncState.value.prompt).kind)
        assertFalse(api.calls.any { it.startsWith("accept") }, "a transfer is never accepted on its own")
        visible.cancel()

        store.pairing = PAIRING
        session = null
        answer(metadata(SxmicRequestState.PICKED_UP))
        val other = viewModel()
        val shown = other.show()
        other.setAlwaysAllow(true)
        other.declineTransfer()
        assertFalse(assertNotNull(store.pairing).metadataAlwaysAllowed)
        shown.cancel()
    }

    @Test fun aRemovedPairingTakesTheChoiceWithIt() {
        store.pairing = PAIRING.withMetadataAlwaysAllowed()
        service.pingResult = { SxmicOutcome.Failed(SxmicFailure.Server(SxmicErrorCode.UNAUTHENTICATED, 401, false)) }
        val vm = viewModel()
        val visible = vm.show()
        assertNull(store.pairing)
        assertFalse(session!!.metadataAlwaysAllowed())
        visible.cancel()
    }

    /** An accepted request this process did not send (the app died mid-send) is left to the PC's timeout. */
    @Test fun anAcceptedRequestIsNeverResentSilently() {
        store.pairing = PAIRING.withMetadataAlwaysAllowed()
        answer(metadata(SxmicRequestState.ACCEPTED))
        val vm = viewModel()
        val visible = vm.show()
        assertEquals(emptyList(), metadataSends)
        assertNull(vm.syncState.value.prompt)
        assertFalse(api.calls.any { it.startsWith("metadata") || it.startsWith("accept") }, "calls: ${api.calls}")
        visible.cancel()
    }

    @Test fun aFailedSendIsShownAndAnUncountableLibraryStillPrompts() {
        store.pairing = PAIRING
        ownSongCount = null
        metadataResult = { SxmicMetadataSendState.Failed(it, null, null) }
        answer(metadata(SxmicRequestState.PICKED_UP))
        api.onAccept = { SxmicOutcome.Ok(metadata(SxmicRequestState.ACCEPTED)) }
        val vm = viewModel()
        val visible = vm.show()
        assertNull(assertNotNull(vm.syncState.value.prompt).ownSongs)
        vm.acceptTransfer()
        assertEquals(R.string.sxmic_metadata_failed, vm.syncState.value.error)
        visible.cancel()
    }

    @Test fun aDeliveryOfPlaysAndAnUndoRunUnderTheServiceToo() {
        for (kind in listOf(SxmicRequestKind.HISTORY, SxmicRequestKind.HISTORY_UNDO)) {
            store.pairing = PAIRING
            session = null
            answer(SxmicSyncFixtures.request(kind = kind, state = SxmicRequestState.PICKED_UP))
            api.onAccept = {
                SxmicOutcome.Ok(SxmicSyncFixtures.request(kind = kind, state = SxmicRequestState.ACCEPTED))
            }
            workStarts = 0
            historyRuns.clear()
            val vm = viewModel()
            val visible = vm.show()
            vm.acceptTransfer()
            assertEquals(listOf(REQUEST_ID), historyRuns)
            assertEquals(1, workStarts, "$kind")
            assertEquals(0, serviceStarts)
            visible.cancel()
        }
    }

    /** Android refuses the foreground: what was accepted still runs, and the page says to stay. */
    @Test fun aRefusedServiceDoesNotLoseTheSend() {
        store.pairing = PAIRING
        foregroundAllowed = false
        answer(metadata(SxmicRequestState.PICKED_UP))
        api.onAccept = { SxmicOutcome.Ok(metadata(SxmicRequestState.ACCEPTED)) }
        val sending = CompletableDeferred<SxmicMetadataSendState>()
        metadataResult = { sending.await() }
        val vm = viewModel()
        val visible = vm.show()
        vm.acceptTransfer()
        assertEquals(listOf(REQUEST_ID), metadataSends)
        assertEquals(R.string.sxmic_work_refused, vm.syncState.value.error)
        assertFalse(vm.uiState.value.changeable, "still locked")
        sending.complete(SxmicMetadataSendState.Closed(REQUEST_ID))
        assertTrue(vm.uiState.value.changeable)
        visible.cancel()
    }

    @Test fun aSendStoppedByTheTimeLimitSaysToStartItAgain() {
        store.pairing = PAIRING
        answer(metadata(SxmicRequestState.PICKED_UP))
        api.onAccept = { SxmicOutcome.Ok(metadata(SxmicRequestState.ACCEPTED)) }
        metadataResult = { awaitCancellation() }
        val vm = viewModel()
        val visible = vm.show()
        vm.acceptTransfer()
        session!!.work.stopAtLimit()
        assertEquals(R.string.sxmic_work_time_limit, vm.syncState.value.error)
        assertTrue(vm.uiState.value.changeable, "no longer locked")
        visible.cancel()
    }
}
