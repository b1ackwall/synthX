package com.v1per.synthx.ui.screens.sxmic

import com.v1per.synthx.data.sxmic.SxmicErrorCode
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicLibrarySummary
import com.v1per.synthx.data.sxmic.SxmicPauseReason
import com.v1per.synthx.data.sxmic.SxmicProblem
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import com.v1per.synthx.data.sxmic.SxmicRequestState
import com.v1per.synthx.data.sxmic.sync.SxmicJobState
import com.v1per.synthx.data.sxmic.sync.SxmicLibraryCheckState
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures.REQUEST_ID
import com.v1per.synthx.ui.testing.TestTimeouts
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** The page's decision table (PROTOCOL.md 10.1 to 10.4), case by case, including the reboot rule. */
class SxmicSyncDecisionTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm()

    private val stored = SxmicJobState(SxmicSyncFixtures.DEVICE_ID, REQUEST_ID, SxmicSyncFixtures.JOB_ID, "transfer")

    private fun decide(
        state: SxmicRequestState? = null,
        kind: SxmicRequestKind = SxmicRequestKind.TRANSFER,
        reason: String? = null,
        action: String? = null,
        job: SxmicJobState? = null,
        running: Boolean = false,
        check: SxmicLibraryCheckState? = null,
    ) = SxmicSyncDecision.decide(
        state?.let { SxmicSyncFixtures.request(kind, it, reason, action) },
        job,
        running,
        check,
    )

    @Test fun nothingOpen() {
        assertEquals(SxmicSyncStep.Idle, decide())
        assertEquals(SxmicSyncStep.ReadFinal(REQUEST_ID), decide(job = stored))
        assertEquals(SxmicSyncStep.Idle, decide(job = stored, running = true), "the service still owns it")
    }

    @Test fun aNewRequestWhileAnOldJobIsStoredReadsTheOldOneFirst() {
        val old = stored.copy(requestId = "r_AAAAAAAAAAAA")
        assertEquals(SxmicSyncStep.ReadFinal("r_AAAAAAAAAAAA"), decide(SxmicRequestState.PENDING, job = old))
    }

    @Test fun aTransferIsPickedUpThenPrompted() {
        assertIs<SxmicSyncStep.PickUp>(decide(SxmicRequestState.PENDING))
        assertIs<SxmicSyncStep.Prompt>(decide(SxmicRequestState.PICKED_UP))
        assertIs<SxmicSyncStep.Prompt>(decide(SxmicRequestState.PICKED_UP, kind = SxmicRequestKind.DELIVER))
    }

    @Test fun anAcceptedJob() {
        for (state in listOf(SxmicRequestState.ACCEPTED, SxmicRequestState.IN_PROGRESS)) {
            assertIs<SxmicSyncStep.Running>(decide(state, job = stored, running = true))
            assertIs<SxmicSyncStep.Adopt>(decide(state))
            assertIs<SxmicSyncStep.StartService>(decide(state, action = "upload", job = stored))
            assertIs<SxmicSyncStep.StartService>(decide(state, action = "pull", job = stored))
            assertIs<SxmicSyncStep.StartService>(decide(state, action = "reconcile", job = stored))
            assertIs<SxmicSyncStep.Waiting>(decide(state, action = "wait", job = stored))
            assertIs<SxmicSyncStep.Waiting>(decide(state, job = stored), "queued: no job action yet")
            assertIs<SxmicSyncStep.OfferRestart>(
                decide(state, action = "upload", job = stored.copy(stoppedOnError = true)),
            )
        }
    }

    /** A job stored as running with no service in this process: the process died during it (10.4). */
    @Test fun theRebootRule() {
        val died = stored.copy(serviceRunning = true)
        assertIs<SxmicSyncStep.ReportReboot>(decide(SxmicRequestState.IN_PROGRESS, action = "upload", job = died))
        assertIs<SxmicSyncStep.ReportReboot>(decide(SxmicRequestState.ACCEPTED, job = died))
        assertIs<SxmicSyncStep.Running>(decide(SxmicRequestState.IN_PROGRESS, job = died, running = true))
        // Already paused on the PC: nothing to report, the pause reason decides.
        assertEquals(
            SxmicSyncStep.OfferResume(
                SxmicSyncFixtures.request(state = SxmicRequestState.PAUSED, reason = "user_stop"),
                SxmicPauseReason.USER_STOP,
            ),
            decide(SxmicRequestState.PAUSED, reason = "user_stop", job = died),
        )
    }

    @Test fun anOwedPauseOffersResumeBeforeTheRequestIsPaused() {
        val owed = stored.copy(lastPause = "pc_unreachable", pauseReported = false)
        val step =
            assertIs<SxmicSyncStep.OfferResume>(decide(SxmicRequestState.IN_PROGRESS, action = "upload", job = owed))
        assertEquals(SxmicPauseReason.PC_UNREACHABLE, step.reason)
        assertIs<SxmicSyncStep.StartService>(
            decide(SxmicRequestState.IN_PROGRESS, action = "upload", job = owed.copy(pauseReported = true)),
        )
    }

    @Test fun pausedRequests() {
        for (reason in SxmicPauseReason.entries) {
            assertEquals(
                reason,
                assertIs<SxmicSyncStep.OfferResume>(decide(SxmicRequestState.PAUSED, reason = reason.wire)).reason,
            )
        }
        assertIs<SxmicSyncStep.PausedOnPc>(decide(SxmicRequestState.PAUSED, reason = "backend_restarted"))
        assertIs<SxmicSyncStep.PausedOther>(decide(SxmicRequestState.PAUSED, reason = "solar_flare"))
        assertIs<SxmicSyncStep.PausedOther>(decide(SxmicRequestState.PAUSED))
        assertIs<SxmicSyncStep.Running>(decide(SxmicRequestState.PAUSED, reason = "user_stop", running = true))
    }

    @Test fun libraryChecks() {
        val library = SxmicRequestKind.LIBRARY
        for (state in listOf(SxmicRequestState.PENDING, SxmicRequestState.PICKED_UP, SxmicRequestState.IN_PROGRESS)) {
            assertIs<SxmicSyncStep.CheckLibrary>(decide(state, kind = library))
        }
        assertIs<SxmicSyncStep.LibraryShown>(
            decide(
                SxmicRequestState.IN_PROGRESS,
                kind = library,
                check = SxmicLibraryCheckState.Sending(REQUEST_ID, 1, 2),
            ),
        )
        assertIs<SxmicSyncStep.LibraryShown>(
            decide(
                SxmicRequestState.IN_PROGRESS,
                kind = library,
                check = SxmicLibraryCheckState.Done(REQUEST_ID, SxmicLibrarySummary(1, 0, 0, 1, 0)),
            ),
        )
        assertIs<SxmicSyncStep.CheckLibrary>(
            decide(
                SxmicRequestState.PICKED_UP,
                kind = library,
                check = SxmicLibraryCheckState.Done("r_AAAAAAAAAAAA", SxmicLibrarySummary(1, 0, 0, 1, 0)),
            ),
            "another request's check does not count",
        )
        val unreachable = SxmicLibraryCheckState.Failed(REQUEST_ID, SxmicFailure.Unreachable, null)
        assertIs<SxmicSyncStep.CheckLibrary>(
            decide(SxmicRequestState.PICKED_UP, kind = library, check = unreachable),
            "a network failure is tried again",
        )
        val reported = SxmicLibraryCheckState.Failed(REQUEST_ID, null, SxmicProblem.PHONE_ERROR)
        assertIs<SxmicSyncStep.LibraryShown>(decide(SxmicRequestState.PICKED_UP, kind = library, check = reported))
        val refused = SxmicLibraryCheckState.Failed(
            REQUEST_ID,
            SxmicFailure.Server(SxmicErrorCode.BAD_REQUEST, 400, false),
            null,
        )
        assertIs<SxmicSyncStep.LibraryShown>(decide(SxmicRequestState.PICKED_UP, kind = library, check = refused))
        assertEquals(SxmicSyncStep.Idle, decide(SxmicRequestState.PAUSED, kind = library))
    }

    @Test fun anUnknownKindIsIgnored() {
        assertEquals(SxmicSyncStep.Idle, decide(SxmicRequestState.PENDING, kind = SxmicRequestKind.UNKNOWN))
    }

    /** A `songs` request: pickup, prompt, then nothing from a heartbeat (the Accept starts the one send). */
    @Test fun aSongsRequestIsPickedUpAndPromptedButNeverSentFromAHeartbeat() {
        val songs = SxmicRequestKind.SONGS
        assertIs<SxmicSyncStep.PickUp>(decide(SxmicRequestState.PENDING, kind = songs))
        assertIs<SxmicSyncStep.Prompt>(decide(SxmicRequestState.PICKED_UP, kind = songs))
        assertEquals(SxmicSyncStep.Idle, decide(SxmicRequestState.ACCEPTED, kind = songs))
        assertEquals(SxmicSyncStep.Idle, decide(SxmicRequestState.IN_PROGRESS, kind = songs))
    }
}
