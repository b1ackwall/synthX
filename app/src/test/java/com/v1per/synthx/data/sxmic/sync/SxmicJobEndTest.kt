package com.v1per.synthx.data.sxmic.sync

import java.io.File
import com.v1per.synthx.data.sxmic.SxmicComputer
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicNextAction
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicPauseReason
import com.v1per.synthx.data.sxmic.SxmicPermissionCheck
import com.v1per.synthx.data.sxmic.SxmicProblem
import com.v1per.synthx.data.sxmic.SxmicRequestState
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures.PAIRING
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures.REQUEST_ID
import com.v1per.synthx.ui.testing.TestTimeouts
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the service leaves in the stored job as a run ends: Android's time limit, a cancel on the PC, a refusal. */
@OptIn(ExperimentalCoroutinesApi::class)
class SxmicJobEndTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm()

    @get:Rule
    val folder = TemporaryFolder()

    private val api = FakeSyncApi()
    private val stored = SxmicJobState(PAIRING.deviceId, REQUEST_ID, SxmicSyncFixtures.JOB_ID, "transfer")

    private suspend fun TestScope.session(): SxmicSession {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        return SxmicSession(
            FakeComputerStore(SxmicComputer(PAIRING)),
            SxmicJobStore(folder.root),
            FakePairingService(),
            SxmicPermissionCheck(36) { true },
            backgroundScope,
            dispatcher,
            { api },
            cancelStore = SxmicCancelStore(folder.root),
            keptPlays = SxmicKeptPlaysStore(File(folder.root, SxmicKeptPlaysStore.DIRECTORY)),
            playHistory = FakeHistoryStore(),
        ).also {
            it.load()
            it.storedJob.save(stored.copy(serviceRunning = true))
        }
    }

    @Test fun theLimitIsReportedBeforeTheServiceMayStop() = runTest {
        val session = session()
        session.pauseAtLimit()
        assertEquals(listOf("pause $REQUEST_ID fgs_timeout"), api.calls)
        val job = assertNotNull(session.storedJob.current.value)
        assertFalse(job.serviceRunning)
        assertEquals("fgs_timeout", job.lastPause)
        assertTrue(job.pauseReported)
    }

    @Test fun aPcThatDoesNotAnswerHoldsTheServiceOnlyBrieflyAndIsToldLater() = runTest {
        val session = session()
        api.whilePausing = { awaitCancellation() }
        session.pauseAtLimit()
        assertTrue(currentTime in 1_000..5_000, "Android gives a few seconds: $currentTime ms")
        assertEquals(SxmicPauseReason.FGS_TIMEOUT, session.storedJob.current.value?.owedPause)
        api.whilePausing = {}
        assertTrue(session.reportOwedPause())
        assertNull(session.storedJob.current.value?.owedPause)
    }

    @Test fun aLimitWithoutAStoredJobReportsNothing() = runTest {
        val session = session()
        session.storedJob.clear()
        assertNull(session.pauseAtLimit())
        assertEquals(emptyList(), api.calls)
    }

    @Test fun aJobCancelledOnThePcIsForgottenAtOnceAndUnlocks() = runTest {
        val session = session()
        assertEquals(SxmicLock.TRANSFER, session.lockNow())
        session.settle(stored, finished(SxmicRequestState.CANCELLED))
        assertNull(session.storedJob.current.value)
        assertNull(session.lockNow())
    }

    /** The page still has to show how it ended. */
    @Test fun aFinishedOrFailedJobIsKeptForThePage() = runTest {
        val session = session()
        for (state in listOf(SxmicRequestState.DONE, SxmicRequestState.FAILED)) {
            session.settle(stored, finished(state))
            assertEquals(false, session.storedJob.current.value?.serviceRunning, "$state")
        }
    }

    @Test fun onlyARealEndIsAnEnding() {
        assertEquals(SxmicEnding.FINISHED, sxmicEnding(finished(SxmicRequestState.DONE)))
        assertEquals(SxmicEnding.CANCELLED, sxmicEnding(finished(SxmicRequestState.CANCELLED)))
        assertEquals(SxmicEnding.FAILED, sxmicEnding(finished(SxmicRequestState.FAILED)))
        assertEquals(SxmicEnding.FAILED, sxmicEnding(SxmicRunOutcome.Stopped(SxmicFailure.TlsFailed)))
        assertEquals(SxmicEnding.FAILED, sxmicEnding(SxmicRunOutcome.Reported(SxmicProblem.PHONE_ERROR)))
        val paused = SxmicSyncFixtures.job(SxmicNextAction.Wait(5), SxmicRequestState.PAUSED)
        for (outcome in listOf(
            SxmicRunOutcome.Paused(paused),
            SxmicRunOutcome.MayDisconnect,
            SxmicRunOutcome.PcUnreachable,
            SxmicRunOutcome.Interrupted,
        )) {
            assertNull(sxmicEnding(outcome), "$outcome")
        }
    }

    /** Android refuses with an IllegalStateException subclass; other failures are bugs and stay visible. */
    @Test fun aRefusedForegroundStartIsNoCrash() {
        class Refused : IllegalStateException("Time limit already exhausted")
        assertFalse(sxmicForegroundAllowed { throw Refused() })
        assertFalse(sxmicForegroundAllowed { throw SecurityException() })
        assertTrue(sxmicForegroundAllowed {})
    }

    private fun finished(state: SxmicRequestState) =
        SxmicRunOutcome.Finished(SxmicSyncFixtures.job(SxmicNextAction.Done, state))
}
