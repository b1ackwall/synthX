package com.v1per.synthx.ui.screens.sxmic

import com.v1per.synthx.R
import com.v1per.synthx.data.sxmic.SxmicErrorCode
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicPing
import com.v1per.synthx.data.sxmic.SxmicRequest
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import com.v1per.synthx.data.sxmic.SxmicRequestState
import com.v1per.synthx.data.sxmic.SxmicComputer
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures.LAPTOP
import com.v1per.synthx.data.sxmic.sync.SxmicSession
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures.PAIRING
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures.REQUEST_ID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** sXmic away from its page: the connection, the popup and what goes on without being asked. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class SxmicAppViewModelTest : SxmicViewModelTestBase() {
    private val pickedUp = SxmicSyncFixtures.request(state = SxmicRequestState.PICKED_UP)
    private val closed = SxmicOutcome.Failed(SxmicFailure.Server(SxmicErrorCode.REQUEST_CLOSED, 409, false))
    private val unreachable = SxmicOutcome.Failed(SxmicFailure.Unreachable)

    /** Saves the computer and lets it answer with [request]. */
    private fun asking(request: SxmicRequest = pickedUp): SxmicAppViewModel {
        store.saved[PAIRING.computerId] = SxmicComputer(PAIRING, "Example PC", lastUsedMillis = 2_000L)
        service.pingResult = { SxmicOutcome.Ok(SxmicPing(10, listOf(request), computerName = "Example PC")) }
        return appViewModel()
    }

    /** The popup is drawn, long enough ago for its buttons to count. */
    private fun SxmicAppViewModel.popupUp() {
        assertTrue(syncState.value.promptDialogVisible)
        onPopupShown()
        nowMillis += SxmicAppViewModel.TAPS_IGNORED_MS
    }

    private fun accepts() = api.calls.count { it.startsWith("accept") }

    // The connection

    @Test fun aMissingComputerIsLookedForOnlyOnScreenAndAgainAsTheNetworkChanges() {
        val app = asking()
        service.pingResult = { unreachable }
        service.identifyResult = { _, _ -> unreachable }
        val visible = app.show()
        assertEquals(1, discovery.running)
        networkChanges.tryEmit(Unit)
        assertEquals(2, discovery.searches)
        visible.cancel()
        assertEquals(0, discovery.running)
        scheduler.advanceTimeBy(600_000)
        assertEquals(2, discovery.searches)
    }

    @Test fun withoutASavedComputerNothingRuns() {
        val app = appViewModel()
        val visible = app.show()
        networkChanges.tryEmit(Unit)
        scheduler.advanceTimeBy(300_000)
        assertEquals(0, service.pings + service.identified.size)
        assertEquals(0, session().holderCount(SxmicSession.Holder.APP))
        assertEquals(0, networkChanges.subscriptionCount.value, "not even the network is watched")
        visible.cancel()
    }

    @Test fun aSavedComputerIsConnectedOnAnyPageAndOnlyOnScreen() {
        val visible = asking().show()
        assertEquals(1, session().holderCount(SxmicSession.Holder.APP))
        assertEquals(1, networkChanges.subscriptionCount.value)
        visible.cancel()
        val pings = service.pings
        scheduler.advanceTimeBy(300_000)
        assertEquals(pings, service.pings)
        assertEquals(0, session().holderCount(SxmicSession.Holder.APP))
        assertEquals(0, networkChanges.subscriptionCount.value)
    }

    @Test fun aReleaseBuildLoadsAndSendsNothing() {
        session(enabled = false)
        val visible = asking().show()
        networkChanges.tryEmit(Unit)
        scheduler.advanceTimeBy(300_000)
        assertEquals(0, service.pings + service.identified.size)
        assertFalse(session().state.value.loaded)
        visible.cancel()
    }

    @Test fun aNetworkChangeTriesAgainAtOnce() {
        val app = asking()
        service.pingResult = { unreachable }
        val visible = app.show()
        scheduler.advanceTimeBy(100_000)
        val pings = service.pings
        networkChanges.tryEmit(Unit)
        assertEquals(pings + 1, service.pings)
        scheduler.advanceTimeBy(3_001)
        assertEquals(pings + 2, service.pings)
        visible.cancel()
    }

    // The popup

    @Test fun everyRequestThatNeedsAnAnswerGetsThePopupWithTheComputersName() {
        for (kind in listOf(
            SxmicRequestKind.TRANSFER,
            SxmicRequestKind.DELIVER,
            SxmicRequestKind.METADATA,
            SxmicRequestKind.HISTORY,
            SxmicRequestKind.HISTORY_UNDO,
        )) {
            newProcess()
            val app = asking(SxmicSyncFixtures.request(kind = kind, state = SxmicRequestState.PICKED_UP))
            val visible = app.show()
            assertTrue(app.syncState.value.promptDialogVisible, "$kind")
            assertEquals("Example PC", app.syncState.value.prompt?.computer)
            visible.cancel()
        }
    }

    @Test fun tapsInTheFirstHalfSecondDoNothing() {
        val app = asking()
        val visible = app.show()
        assertFalse(app.accept(), "not drawn yet")
        app.onPopupShown()
        nowMillis += SxmicAppViewModel.TAPS_IGNORED_MS - 1
        assertFalse(app.accept())
        assertFalse(app.decline())
        assertFalse(app.later())
        assertFalse(app.setAlwaysAllow(true))
        assertTrue(app.syncState.value.promptDialogVisible)
        assertTrue(api.calls.none { it.startsWith("accept") || it.startsWith("decline") })
        nowMillis += 1
        assertTrue(app.accept())
        assertEquals(1, accepts())
        visible.cancel()
    }

    @Test fun laterClosesThePopupForGoodAndThePageKeepsAsking() {
        val app = asking()
        var visible = app.show()
        app.popupUp()
        app.later()
        assertFalse(app.syncState.value.promptDialogVisible)
        scheduler.advanceTimeBy(30_000)
        visible.cancel()
        api.onRequest = { SxmicOutcome.Ok(pickedUp) }
        visible = app.show()
        scheduler.advanceTimeBy(30_000)
        assertFalse(app.syncState.value.promptDialogVisible, "not after coming back either")

        val page = viewModel()
        assertEquals(REQUEST_ID, assertNotNull(page.syncState.value.prompt).requestId)
        page.acceptTransfer()
        assertEquals(1, accepts())
        assertEquals(1, serviceStarts)
        visible.cancel()
    }

    @Test fun anotherRequestAsksAgainAfterLater() {
        val app = asking()
        val visible = app.show()
        app.popupUp()
        app.later()
        answer(pickedUp.copy(id = "r_AnotherOne00"))
        session().pingSoon()
        assertTrue(app.syncState.value.promptDialogVisible)
        visible.cancel()
    }

    @Test fun aRequestCancelledOnThePcClosesThePopup() {
        val app = asking()
        val visible = app.show()
        app.popupUp()
        answer(null)
        session().pingSoon()
        assertNull(app.syncState.value.prompt)
        assertFalse(app.syncState.value.promptDialogVisible)
        assertFalse(app.syncState.value.requestGone, "nobody pressed Accept")
        visible.cancel()
    }

    /** By the computer's clock, which is far ahead here, and with the computer gone. */
    @Test fun anExpiredRequestClosesThePopupEvenWhileTheComputerIsAway() {
        val app = asking()
        service.pingResult = {
            SxmicOutcome.Ok(SxmicPing(10, listOf(pickedUp.copy(expiresAtSeconds = 5_060)), serverTimeSeconds = 5_000))
        }
        val visible = app.show()
        service.pingResult = { unreachable }
        scheduler.advanceTimeBy(59_900)
        assertTrue(app.syncState.value.promptDialogVisible)
        scheduler.advanceTimeBy(200)
        assertNull(app.syncState.value.prompt)
        visible.cancel()
    }

    /** At once, even when the new one does not answer. */
    @Test fun anotherComputerClosesThePopup() {
        store.saved[LAPTOP.computerId] = SxmicComputer(LAPTOP, "Example laptop", lastUsedMillis = 1_000L)
        val app = asking()
        val visible = app.show()
        app.popupUp()
        service.pingResult = { unreachable }
        assertTrue(session().select(LAPTOP.computerId))
        assertNull(app.syncState.value.prompt)
        assertFalse(app.syncState.value.promptDialogVisible)
        visible.cancel()
    }

    @Test fun anAcceptThatComesTooLateSaysSo() {
        val app = asking()
        val visible = app.show()
        app.popupUp()
        api.onAccept = { closed }
        answer(null)
        app.accept()
        assertTrue(app.syncState.value.requestGone)
        assertNull(app.syncState.value.prompt)
        assertEquals(0, serviceStarts)
        app.dismissGone()
        assertFalse(app.syncState.value.requestGone)
        visible.cancel()
    }

    /** The answer goes to the computer that asked, never to the one chosen since. */
    @Test fun anAcceptIsNotSentToAnotherComputer() {
        store.saved[LAPTOP.computerId] = SxmicComputer(LAPTOP, "Example laptop", lastUsedMillis = 1_000L)
        val app = asking()
        val visible = app.show()
        app.popupUp()
        service.pingResult = { SxmicOutcome.Ok(SxmicPing(10)) }
        visible.cancel()
        session().select(LAPTOP.computerId)
        app.accept()
        assertEquals(0, accepts())
        assertTrue(app.syncState.value.requestGone)
        visible.cancel()
    }

    @Test fun anAcceptThatDoesNotArriveKeepsThePopupAndCanBeRepeated() {
        val app = asking()
        val visible = app.show()
        app.popupUp()
        api.onAccept = { unreachable }
        app.accept()
        assertTrue(app.syncState.value.promptDialogVisible)
        assertEquals(R.string.sxmic_error_unreachable, app.syncState.value.promptError)
        assertFalse(app.syncState.value.busy)
        api.onAccept = { SxmicOutcome.Ok(pickedUp.copy(state = SxmicRequestState.ACCEPTED)) }
        app.accept()
        assertEquals(2, accepts())
        assertNull(app.syncState.value.promptError)
        visible.cancel()
    }

    /** synthX is left while the answer is on its way: it still arrives and the work starts. */
    @Test fun leavingRightAfterAcceptLosesNothing() {
        val app = asking()
        val visible = app.show()
        app.popupUp()
        val answered = CompletableDeferred<Unit>()
        api.whileAccepting = { answered.await() }
        app.accept()
        visible.cancel()
        assertEquals(0, serviceStarts)
        answered.complete(Unit)
        assertEquals(1, serviceStarts)
        assertNotNull(jobStore.load())
        assertNull(app.syncState.value.prompt)
    }

    @Test fun awayFromTheScreenThePopupClosesAndOpensOnlyOnceConfirmed() {
        val app = asking()
        var visible = app.show()
        visible.cancel()
        assertFalse(app.syncState.value.promptDialogVisible)
        api.onRequest = { unreachable }
        service.pingResult = { unreachable }
        visible = app.show()
        assertFalse(app.syncState.value.promptDialogVisible)
        answer(pickedUp)
        session().pingSoon()
        assertTrue(app.syncState.value.promptDialogVisible)
        visible.cancel()
    }

    // What needs no answer, and resuming

    @Test fun anAlwaysAllowedLibrarySendStaysSilent() {
        val metadata = SxmicSyncFixtures.request(kind = SxmicRequestKind.METADATA, state = SxmicRequestState.PICKED_UP)
        store.pairing = PAIRING.withMetadataAlwaysAllowed()
        answer(metadata)
        api.onAccept = { SxmicOutcome.Ok(metadata.copy(state = SxmicRequestState.ACCEPTED)) }
        val app = appViewModel()
        val visible = app.show()
        assertEquals(listOf(REQUEST_ID), metadataSends)
        assertNull(app.syncState.value.prompt)
        visible.cancel()
    }

    @Test fun theTimeLimitGoesOnWithoutThePage() {
        jobStore.save(
            SxmicSyncFixtures.request().toStoredJob(PAIRING.deviceId, SxmicSyncFixtures.JOB_ID, serviceRunning = false)
                .copy(lastPause = "fgs_timeout", pauseReported = true),
        )
        val visible = asking(
            SxmicSyncFixtures.request(state = SxmicRequestState.PAUSED, reason = "fgs_timeout", action = "wait"),
        ).show()
        assertEquals(1, api.calls.count { it.startsWith("resume") })
        assertEquals(1, serviceStarts)
        visible.cancel()
    }

    /** The offer is only state here; the page is the one place that draws it. */
    @Test fun afterStopResumingWaitsForThePageAndIsOfferedOnEveryVisit() {
        jobStore.save(
            SxmicSyncFixtures.request().toStoredJob(PAIRING.deviceId, SxmicSyncFixtures.JOB_ID, serviceRunning = false)
                .copy(lastPause = "user_stop", pauseReported = true),
        )
        val visible = asking(
            SxmicSyncFixtures.request(state = SxmicRequestState.PAUSED, reason = "user_stop", action = "wait"),
        ).show()
        assertEquals(0, serviceStarts)
        assertTrue(api.calls.none { it.startsWith("resume") })
        val first = viewModel()
        assertTrue(first.syncState.value.resumeDialogVisible)
        first.dismissResume()
        scheduler.advanceTimeBy(30_000)
        assertFalse(first.syncState.value.resumeDialogVisible)
        first.close()
        assertTrue(viewModel().syncState.value.resumeDialogVisible)
        visible.cancel()
    }

    @Test fun whatThePageHasShownIsGoneOnTheNextVisitAndWhatItHasNotStays() {
        val app = asking()
        val accepted = SxmicSyncFixtures.request(state = SxmicRequestState.IN_PROGRESS, action = "upload")
        foregroundAllowed = false
        val visible = app.show()
        app.popupUp()
        answer(accepted)
        app.accept()
        val first = viewModel()
        assertEquals(R.string.sxmic_sync_error_service, first.syncState.value.error, "it arose before the visit")
        foregroundAllowed = true
        first.close()
        assertNull(viewModel().syncState.value.error)
        visible.cancel()
    }
}
