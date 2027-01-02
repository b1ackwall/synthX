package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.sxmic.SxmicMetadataSummary
import com.v1per.synthx.data.sxmic.SxmicProblem
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import com.v1per.synthx.ui.testing.TestTimeouts
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The accepted library sends, deliveries of plays and undos: what runs, how each ends, and Android's time limit. */
@OptIn(ExperimentalCoroutinesApi::class)
class SxmicAcceptedWorkTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm()

    private val scope = CoroutineScope(UnconfinedTestDispatcher())
    private val work = SxmicAcceptedWork(scope)
    private val plays = SxmicWork("r_plays", SxmicRequestKind.HISTORY, "d_1")
    private val library = SxmicWork("r_library", SxmicRequestKind.METADATA, "d_1")

    @After fun tearDown() = scope.cancel()

    @Test fun workIsListedWhileItRunsAndItsEndCanBeReadOnceItIsNot() {
        val release = CompletableDeferred<Unit>()
        work.startMetadataSend("r_library", "d_1") {
            release.await()
            SxmicMetadataSendState.Done("r_library", SxmicMetadataSummary(3, 0, 0, 3))
        }
        assertEquals(listOf(library), work.running.value)
        assertNull(work.ending(library))
        release.complete(Unit)
        assertEquals(emptyList(), work.running.value)
        assertEquals(SxmicEnding.FINISHED, work.ending(library))
        assertFalse(work.startMetadataSend("r_library") { error("a request is sent once") })
    }

    @Test fun everyEndHasItsNotice() {
        val ends = mapOf(
            SxmicHistoryRunState.Added("r_plays", 1, 0) to SxmicEnding.FINISHED,
            SxmicHistoryRunState.Removed("r_plays", 1) to SxmicEnding.FINISHED,
            SxmicHistoryRunState.Failed("r_plays", SxmicProblem.PHONE_ERROR) to SxmicEnding.FAILED,
            SxmicHistoryRunState.Unknown("r_plays") to SxmicEnding.FAILED,
            SxmicHistoryRunState.Closed("r_plays") to SxmicEnding.CLOSED,
        )
        for ((end, ending) in ends) {
            val fresh = SxmicAcceptedWork(scope)
            fresh.startHistoryRun("r_plays", deviceId = "d_1") { end }
            assertEquals(ending, fresh.ending(plays), "$end")
        }
    }

    /** The limit ends the work, says so, and lets the same kind be asked for again once the old run has let go. */
    @Test fun theTimeLimitStopsWorkForGood() {
        val undone = CompletableDeferred<Unit>()
        val log = mutableListOf<String>()
        work.startHistoryRun("r_plays", deviceId = "d_1") {
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) { undone.await() }
                log += "first let go"
            }
        }
        work.stopAtLimit()
        assertEquals(emptyList(), work.running.value)
        assertEquals(SxmicEnding.TIME_LIMIT, work.ending(plays))
        assertTrue(
            work.startHistoryRun("r_again") {
                log += "second runs"
                SxmicHistoryRunState.Added("r_again", 1, 0)
            },
        )
        assertIs<SxmicHistoryRunState.Running>(work.historyRun.value, "waits for the first")
        undone.complete(Unit)
        assertEquals(listOf("first let go", "second runs"), log)
        assertIs<SxmicHistoryRunState.Added>(work.historyRun.value)
    }
}
