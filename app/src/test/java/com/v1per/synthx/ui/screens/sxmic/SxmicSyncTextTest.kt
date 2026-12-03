package com.v1per.synthx.ui.screens.sxmic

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
                "manifest_timeout", "manifest_invalid", "storage_full", "reconcile_gap", "phone_offline",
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
}
