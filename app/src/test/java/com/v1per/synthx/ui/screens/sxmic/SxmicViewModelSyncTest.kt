package com.v1per.synthx.ui.screens.sxmic

import androidx.lifecycle.viewModelScope
import com.v1per.synthx.R
import com.v1per.synthx.data.sxmic.SxmicEndpoint
import com.v1per.synthx.data.sxmic.SxmicErrorCode
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicPairingResult
import com.v1per.synthx.data.sxmic.SxmicPauseReason
import com.v1per.synthx.data.sxmic.SxmicPermissionCheck
import com.v1per.synthx.data.sxmic.SxmicPing
import com.v1per.synthx.data.sxmic.SxmicRequest
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import com.v1per.synthx.data.sxmic.SxmicRequestState
import com.v1per.synthx.data.sxmic.sync.FakePairingService
import com.v1per.synthx.data.sxmic.sync.FakeSyncApi
import com.v1per.synthx.data.sxmic.SxmicNextAction
import com.v1per.synthx.data.sxmic.sync.SxmicJobState
import com.v1per.synthx.data.sxmic.sync.SxmicRunOutcome
import com.v1per.synthx.data.sxmic.sync.sxmicJobAfter
import com.v1per.synthx.data.sxmic.sync.SxmicJobStore
import com.v1per.synthx.data.sxmic.sync.SxmicSession
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures.PAIRING
import com.v1per.synthx.ui.testing.TestTimeouts
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The sync part of the page: prompts, the library check, resume offers, the reboot rule, final states. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class SxmicViewModelSyncTest : SxmicViewModelTestBase() {
    @Test fun aTransferRequestIsPickedUpPromptedAndAccepted() {
        store.pairing = PAIRING
        answer(SxmicSyncFixtures.request(state = SxmicRequestState.PENDING))
        val vm = viewModel()
        val visible = vm.show()
        assertTrue("pickup ${SxmicSyncFixtures.REQUEST_ID}" in api.calls)
        val prompt = assertNotNull(vm.syncState.value.prompt)
        assertEquals(2, prompt.songs)
        assertEquals(431_073, prompt.bytes)
        assertTrue(vm.syncState.value.promptDialogVisible)
        assertEquals(0, serviceStarts, "nothing starts before Accept")

        answer(SxmicSyncFixtures.request(state = SxmicRequestState.IN_PROGRESS, action = "upload"))
        vm.acceptTransfer()
        assertTrue("accept ${SxmicSyncFixtures.REQUEST_ID}" in api.calls)
        val stored = assertNotNull(jobStore.load())
        assertEquals(SxmicSyncFixtures.JOB_ID, stored.jobId)
        assertEquals("transfer", stored.kind)
        assertEquals("download", stored.mode)
        assertEquals(1, serviceStarts)
        assertNull(vm.syncState.value.prompt)
        visible.cancel()
    }

    @Test fun declineAnswersThePcAndStartsNothing() {
        store.pairing = PAIRING
        answer(SxmicSyncFixtures.request(state = SxmicRequestState.PICKED_UP))
        val vm = viewModel()
        val visible = vm.show()
        assertFalse("pickup ${SxmicSyncFixtures.REQUEST_ID}" in api.calls, "a picked-up request is not picked up again")
        answer(null)
        vm.declineTransfer()
        assertTrue("decline ${SxmicSyncFixtures.REQUEST_ID}" in api.calls)
        assertEquals(0, serviceStarts)
        assertNull(jobStore.load())
        visible.cancel()
    }

    @Test fun aJobThatRanWhenTheProcessEndedIsPausedAsRebootThenOffersResume() {
        store.pairing = PAIRING
        jobStore.save(storedJob(serviceRunning = true))
        var current = SxmicSyncFixtures.request(state = SxmicRequestState.IN_PROGRESS, action = "upload")
        service.pingResult = { SxmicOutcome.Ok(SxmicPing(10, listOf(current))) }
        api.onRequest = { SxmicOutcome.Ok(current) }
        api.onPause = { reason ->
            current = SxmicSyncFixtures.request(state = SxmicRequestState.PAUSED, reason = reason.wire, action = "wait")
            SxmicOutcome.Ok(current)
        }
        val vm = viewModel()
        val visible = vm.show()
        assertEquals(
            listOf("pause ${SxmicSyncFixtures.REQUEST_ID} reboot"),
            api.calls.filter {
                it.startsWith("pause")
            },
        )
        assertEquals(0, serviceStarts, "the job is not started again without the user")
        val stored = assertNotNull(jobStore.load())
        assertFalse(stored.serviceRunning)
        assertTrue(stored.pauseReported)
        val offer = assertNotNull(vm.syncState.value.resume)
        assertEquals(SxmicPauseReason.REBOOT, offer.reason)
        assertTrue(vm.syncState.value.resumeDialogVisible)

        vm.dismissResume()
        assertFalse(vm.syncState.value.resumeDialogVisible)
        assertNotNull(vm.syncState.value.resume, "the inline Resume transfer button stays")
        vm.resumeTransfer()
        assertTrue("resume ${SxmicSyncFixtures.REQUEST_ID}" in api.calls)
        assertEquals(1, serviceStarts)
        visible.cancel()
    }

    @Test fun aPauseByThePcRestartOffersNoResume() {
        store.pairing = PAIRING
        jobStore.save(storedJob(serviceRunning = false))
        answer(
            SxmicSyncFixtures.request(state = SxmicRequestState.PAUSED, reason = "backend_restarted", action = "wait"),
        )
        val vm = viewModel()
        val visible = vm.show()
        assertNull(vm.syncState.value.resume)
        assertEquals("backend_restarted", vm.syncState.value.job?.reason)
        assertTrue(api.calls.none { it.startsWith("pause") || it.startsWith("resume") })
        visible.cancel()
    }

    @Test fun aPauseForAnUnknownReasonShowsTextOnly() {
        store.pairing = PAIRING
        jobStore.save(storedJob(serviceRunning = false))
        answer(SxmicSyncFixtures.request(state = SxmicRequestState.PAUSED, reason = "new_reason", action = "wait"))
        val vm = viewModel()
        val visible = vm.show()
        assertNull(vm.syncState.value.resume)
        assertEquals(R.string.sxmic_pause_unknown, SxmicSyncText.reason(SxmicRequestState.PAUSED, "new_reason"))
        visible.cancel()
    }

    @Test fun phoneWorkWithNoServiceRunningStartsTheService() {
        store.pairing = PAIRING
        jobStore.save(storedJob(serviceRunning = false))
        answer(SxmicSyncFixtures.request(state = SxmicRequestState.IN_PROGRESS, action = "pull"))
        val vm = viewModel()
        val visible = vm.show()
        assertEquals(1, serviceStarts)
        assertTrue(api.calls.none { it.startsWith("pause") })
        visible.cancel()
    }

    /** The heartbeat's answer was on its way when the user pressed Stop: it still says the job runs. */
    @Test fun anAnswerFromBeforeStopStartsNothingAndResumeIsOfferedAtOnce() {
        store.pairing = PAIRING
        jobStore.save(storedJob(serviceRunning = false).copy(lastPause = "user_stop", pauseReported = true))
        answer(SxmicSyncFixtures.request(state = SxmicRequestState.IN_PROGRESS, action = "upload"))
        api.onRequest = {
            SxmicOutcome.Ok(SxmicSyncFixtures.request(state = SxmicRequestState.PAUSED, reason = "user_stop"))
        }
        val vm = viewModel()
        val visible = vm.show()
        assertEquals(0, serviceStarts)
        assertEquals(SxmicPauseReason.USER_STOP, assertNotNull(vm.syncState.value.resume).reason)
        vm.resumeTransfer()
        assertEquals(1, serviceStarts)
        visible.cancel()
    }

    @Test fun aJobThatEndedAsPausedIsStoredAsPaused() {
        val job = SxmicSyncFixtures.job(SxmicNextAction.Wait(5), SxmicRequestState.PAUSED).copy(reason = "user_stop")
        val after = sxmicJobAfter(storedJob(serviceRunning = true), SxmicRunOutcome.Paused(job))
        assertEquals("user_stop", after.lastPause)
        assertNull(after.owedPause)
        assertEquals(SxmicRequestState.PAUSED, after.toJobView(serviceRunning = false).state)
    }

    @Test fun aComputingJobOnlyShowsItsPhase() {
        store.pairing = PAIRING
        jobStore.save(storedJob(serviceRunning = false))
        answer(SxmicSyncFixtures.request(state = SxmicRequestState.IN_PROGRESS, action = "wait"))
        val vm = viewModel()
        val visible = vm.show()
        assertEquals(0, serviceStarts)
        assertNotNull(vm.syncState.value.job)
        visible.cancel()
    }

    @Test fun aPauseStillOwedIsReportedBeforeAnythingElse() {
        store.pairing = PAIRING
        jobStore.save(storedJob(serviceRunning = false).copy(lastPause = "pc_unreachable", pauseReported = false))
        answer(SxmicSyncFixtures.request(state = SxmicRequestState.IN_PROGRESS, action = "upload"))
        val vm = viewModel()
        val visible = vm.show()
        assertEquals(
            "pause ${SxmicSyncFixtures.REQUEST_ID} pc_unreachable",
            api.calls.first { it.startsWith("pause") },
        )
        assertTrue(assertNotNull(jobStore.load()).pauseReported)
        visible.cancel()
    }

    @Test fun aStoredJobWhoseRequestEndedShowsTheFinalStateAndIsForgotten() {
        store.pairing = PAIRING
        jobStore.save(storedJob(serviceRunning = false))
        api.onRequest =
            { SxmicOutcome.Ok(SxmicSyncFixtures.request(state = SxmicRequestState.DONE, reason = "stored")) }
        answer(null)
        val vm = viewModel()
        val visible = vm.show()
        assertTrue("request ${SxmicSyncFixtures.REQUEST_ID}" in api.calls)
        assertNull(jobStore.load())
        val job = assertNotNull(vm.syncState.value.job)
        assertEquals(SxmicRequestState.DONE, job.state)
        assertEquals(R.string.sxmic_done_stored, SxmicSyncText.reason(job.state, job.reason))
        visible.cancel()
    }

    @Test fun anAcceptedRequestThisPhoneDoesNotKnowIsAdoptedAndPausedAsReboot() {
        store.pairing = PAIRING
        answer(SxmicSyncFixtures.request(state = SxmicRequestState.ACCEPTED, action = "wait"))
        val vm = viewModel()
        val visible = vm.show()
        assertEquals(SxmicSyncFixtures.JOB_ID, jobStore.load()?.jobId)
        assertTrue("pause ${SxmicSyncFixtures.REQUEST_ID} reboot" in api.calls)
        visible.cancel()
    }

    private fun storedJob(serviceRunning: Boolean) = SxmicJobState(
        deviceId = SxmicSyncFixtures.DEVICE_ID,
        requestId = SxmicSyncFixtures.REQUEST_ID,
        jobId = SxmicSyncFixtures.JOB_ID,
        kind = "transfer",
        mode = "download",
        songs = 2,
        bytes = 431_073,
        vectors = 3,
        serviceRunning = serviceRunning,
    )
}
