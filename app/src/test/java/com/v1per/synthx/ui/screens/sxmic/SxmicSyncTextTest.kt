package com.v1per.synthx.ui.screens.sxmic

import com.v1per.synthx.data.sxmic.sync.SxmicMetadataSendState
import com.v1per.synthx.data.sxmic.sync.SxmicHistoryRunState
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import com.v1per.synthx.R
import com.v1per.synthx.data.sxmic.SxmicProblem
import com.v1per.synthx.data.sxmic.SxmicRequestState
import com.v1per.synthx.ui.testing.TestTimeouts
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

/** Every state and reason of PROTOCOL.md 7.3 has its own text; unknown ones fall back to a generic line. */
class SxmicSyncTextTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm()

    @Test fun everyStateHasItsOwnText() {
        val texts = SxmicRequestState.entries.map(SxmicSyncText::state)
        assertEquals(texts.size, texts.toSet().size)
    }

    @Test fun everyReasonOfTheSpecHasItsOwnText() {
        val reasons = mapOf(
            SxmicRequestState.PAUSED to
                listOf("fgs_timeout", "pc_unreachable", "user_stop", "reboot", "backend_restarted"),
            SxmicRequestState.DONE to listOf("stored"),
            SxmicRequestState.FAILED to listOf(
                "metadata_timeout", "metadata_invalid", "storage_full", "reconcile_gap", "phone_offline",
                "phone_storage_full", "phone_permission", "phone_library_unavailable", "phone_error",
            ),
            SxmicRequestState.EXPIRED to listOf("not_picked_up", "not_answered"),
            SxmicRequestState.CANCELLED to listOf("declined", "pc_cancelled", "device_removed"),
        )
        val all = mutableListOf<Int>()
        for ((state, list) in reasons) {
            for (reason in list) {
                val text = SxmicSyncText.reason(state, reason)
                assertNotEquals(null, text, "$state $reason")
                all += text!!
            }
        }
        assertEquals(all.size, all.toSet().size, "one text per reason")
        assertEquals(R.string.sxmic_pause_unknown, SxmicSyncText.reason(SxmicRequestState.PAUSED, "new_reason"))
        assertEquals(R.string.sxmic_failed_unknown, SxmicSyncText.reason(SxmicRequestState.FAILED, "new_reason"))
        assertNull(SxmicSyncText.reason(SxmicRequestState.DONE, null))
        assertNull(SxmicSyncText.reason(SxmicRequestState.IN_PROGRESS, null))
    }

    @Test fun everyProblemThePhoneReportsHasItsText() {
        for (problem in SxmicProblem.entries) {
            assertNotEquals(
                R.string.sxmic_failed_unknown,
                SxmicSyncText.failure(problem.wire),
                problem.wire,
            )
        }
    }

    @Test fun everyPhaseHasItsTextAndAnUnknownOneNone() {
        val phases = listOf("queued", "uploading", "streaming", "computing", "delivering", "reconciling", "finished")
        assertEquals(phases.size, phases.mapNotNull(SxmicSyncText::phase).toSet().size)
        assertNull(SxmicSyncText.phase("teleporting"))
    }

    @Test fun aPauseOfComputingSaysWhetherSongsAreStillSent() {
        val job = SxmicJobView("r_1", SxmicRequestKind.TRANSFER, SxmicRequestState.IN_PROGRESS, computePaused = true)
        assertEquals(R.string.sxmic_paused_sending, SxmicSyncText.computePause(job.copy(sendingSongs = true)))
        assertEquals(R.string.sxmic_paused_waiting, SxmicSyncText.computePause(job))
        assertNull(SxmicSyncText.computePause(job.copy(computePaused = false, sendingSongs = true)))
        assertNull(SxmicSyncText.computePause(job.copy(state = SxmicRequestState.DONE)))
    }

    @Test fun workThatTheTimeLimitStoppedSaysToStartItAgain() {
        assertEquals(R.string.sxmic_work_time_limit, SxmicSyncText.failure(SxmicMetadataSendState.TimeLimit("r_1")))
        assertEquals(R.string.sxmic_history_time_limit, SxmicSyncText.failure(SxmicHistoryRunState.TimeLimit("r_1")))
        // "Nothing was changed" is said only when that is certain.
        val failed = SxmicHistoryRunState.Failed("r_1", SxmicProblem.HISTORY_WRITE_FAILED)
        assertEquals(R.string.sxmic_history_failed, SxmicSyncText.failure(failed))
        assertEquals(R.string.sxmic_history_unknown, SxmicSyncText.failure(SxmicHistoryRunState.Unknown("r_1")))
        assertNull(SxmicSyncText.failure(SxmicHistoryRunState.Added("r_1", 3, 0)))
        val untold = SxmicHistoryRunState.Added("r_1", 3, 0, told = false)
        assertEquals(R.string.sxmic_history_untold, SxmicSyncText.failure(untold))
        assertNull(SxmicSyncText.failure(SxmicMetadataSendState.Closed("r_1")))
    }
}
