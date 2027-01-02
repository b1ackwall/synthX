package com.v1per.synthx.ui.screens.sxmic

import kotlin.test.assertFalse
import kotlin.test.assertTrue
import com.v1per.synthx.data.sxmic.SxmicPauseReason
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import com.v1per.synthx.data.sxmic.SxmicRequestState
import com.v1per.synthx.data.sxmic.sync.SxmicJobState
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
        alwaysAllowed: Boolean = false,
    ) = SxmicSyncDecision.decide(
        state?.let { SxmicSyncFixtures.request(kind, it, reason, action) },
        job,
        running,
        alwaysAllowed,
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

    /** synthX was closed after its last song was sent: the vectors of a job accepted here come without a question. */
    @Test fun onlyVectorsLeftGoOnWithoutAsking() {
        val died = stored.copy(serviceRunning = true)
        fun after(phase: String, action: String, job: SxmicJobState?) = SxmicSyncDecision.decide(
            SxmicSyncFixtures.request(state = SxmicRequestState.IN_PROGRESS, action = action)
                .let { it.copy(job = it.job?.copy(phase = phase)) },
            job,
            serviceRunning = false,
            alwaysAllowed = false,
        )
        for (action in listOf("pull", "reconcile")) {
            for (phase in listOf("computing", "delivering", "reconciling")) {
                assertIs<SxmicSyncStep.StartService>(after(phase, action, died), phase)
            }
        }
        assertIs<SxmicSyncStep.Waiting>(after("computing", "wait", died))
        assertIs<SxmicSyncStep.ReportReboot>(after("streaming", "pull", died), "songs are left to send")
        assertIs<SxmicSyncStep.Adopt>(after("delivering", "pull", null), "not accepted on this phone")
        val stopped = died.copy(serviceRunning = false, lastPause = "user_stop", pauseReported = false)
        assertIs<SxmicSyncStep.OfferResume>(after("delivering", "pull", stopped), "Stop still asks")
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

    @Test fun anUnknownKindIsIgnored() {
        assertEquals(SxmicSyncStep.Idle, decide(SxmicRequestState.PENDING, kind = SxmicRequestKind.UNKNOWN))
    }

    /** A `metadata` request: pickup, prompt, then nothing from a heartbeat (the accept starts the one send). */
    @Test fun aMetadataRequestIsPickedUpAndPromptedButNeverSentFromAHeartbeat() {
        val metadata = SxmicRequestKind.METADATA
        assertIs<SxmicSyncStep.PickUp>(decide(SxmicRequestState.PENDING, kind = metadata))
        assertIs<SxmicSyncStep.Prompt>(decide(SxmicRequestState.PICKED_UP, kind = metadata))
        assertEquals(SxmicSyncStep.Idle, decide(SxmicRequestState.ACCEPTED, kind = metadata))
        assertEquals(SxmicSyncStep.Idle, decide(SxmicRequestState.IN_PROGRESS, kind = metadata))
        assertEquals(SxmicSyncStep.Idle, decide(SxmicRequestState.ACCEPTED, kind = metadata, alwaysAllowed = true))
    }

    /** "Always allow for this PC" skips the prompt for metadata requests only. */
    @Test fun alwaysAllowAcceptsAMetadataRequestAtOnceAndNothingElse() {
        val metadata = SxmicRequestKind.METADATA
        assertIs<SxmicSyncStep.PickUp>(decide(SxmicRequestState.PENDING, kind = metadata, alwaysAllowed = true))
        assertIs<SxmicSyncStep.AcceptAtOnce>(
            decide(SxmicRequestState.PICKED_UP, kind = metadata, alwaysAllowed = true),
        )
        for (kind in listOf(SxmicRequestKind.TRANSFER, SxmicRequestKind.DELIVER)) {
            assertIs<SxmicSyncStep.Prompt>(decide(SxmicRequestState.PICKED_UP, kind = kind, alwaysAllowed = true))
        }
        val picked = SxmicSyncFixtures.request(metadata, SxmicRequestState.PICKED_UP)
        assertIs<SxmicSyncStep.AcceptAtOnce>(SxmicSyncDecision.afterPickup(picked, alwaysAllowed = true))
        assertIs<SxmicSyncStep.Prompt>(SxmicSyncDecision.afterPickup(picked, alwaysAllowed = false))
    }

    /**
     * A `history` or `history_undo` request is asked about every time (PROTOCOL.md 7.16, 7.17): pickup, then the
     * prompt even with "Always allow for this PC", and nothing from a heartbeat once accepted (the accept starts it).
     */
    @Test fun aHistoryRequestIsAlwaysPromptedAndNeverRunFromAHeartbeat() {
        for (kind in listOf(SxmicRequestKind.HISTORY, SxmicRequestKind.HISTORY_UNDO)) {
            for (allowed in listOf(false, true)) {
                assertIs<SxmicSyncStep.PickUp>(decide(SxmicRequestState.PENDING, kind = kind, alwaysAllowed = allowed))
                assertIs<SxmicSyncStep.Prompt>(
                    decide(SxmicRequestState.PICKED_UP, kind = kind, alwaysAllowed = allowed),
                )
                assertEquals(
                    SxmicSyncStep.Idle,
                    decide(SxmicRequestState.ACCEPTED, kind = kind, alwaysAllowed = allowed),
                )
                assertEquals(SxmicSyncStep.Idle, decide(SxmicRequestState.IN_PROGRESS, kind = kind))
            }
            val picked = SxmicSyncFixtures.request(kind, SxmicRequestState.PICKED_UP)
            assertIs<SxmicSyncStep.Prompt>(SxmicSyncDecision.afterPickup(picked, alwaysAllowed = true))
        }
    }

    /** Android's time limit alone goes on without asking, and only when this phone recorded it. */
    @Test fun theTimeLimitContinuesAndEveryOtherPauseAsks() {
        val limited = stored.copy(lastPause = "fgs_timeout", pauseReported = true)
        val step = assertIs<SxmicSyncStep.Continue>(
            decide(SxmicRequestState.PAUSED, reason = "fgs_timeout", job = limited),
        )
        assertTrue(step.paused)
        val owed = assertIs<SxmicSyncStep.Continue>(
            decide(SxmicRequestState.IN_PROGRESS, action = "upload", job = limited.copy(pauseReported = false)),
        )
        assertFalse(owed.paused, "the PC never heard of the pause")
        assertIs<SxmicSyncStep.OfferResume>(decide(SxmicRequestState.PAUSED, reason = "fgs_timeout"))
        assertIs<SxmicSyncStep.OfferResume>(
            decide(SxmicRequestState.PAUSED, reason = "user_stop", job = limited),
            "paused for another reason since",
        )
        for (reason in listOf("user_stop", "pc_unreachable", "reboot")) {
            assertIs<SxmicSyncStep.OfferResume>(
                decide(SxmicRequestState.PAUSED, reason = reason, job = stored.copy(lastPause = reason)),
            )
        }
        assertIs<SxmicSyncStep.PausedOnPc>(
            decide(SxmicRequestState.PAUSED, reason = "backend_restarted", job = limited),
        )
    }
}
