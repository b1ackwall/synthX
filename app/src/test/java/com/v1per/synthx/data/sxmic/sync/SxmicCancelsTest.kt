package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.sxmic.SxmicErrorCode
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicRequestState
import com.v1per.synthx.data.sxmic.SxmicSyncApi
import com.v1per.synthx.ui.testing.TestTimeouts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The cancels that wait for their computer: kept through a restart, told once, and answered with the real end. */
class SxmicCancelsTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm()

    @get:Rule
    val folder = TemporaryFolder()

    private val api = FakeSyncApi()
    private val asked = mutableListOf<String>()
    private val paused = mutableListOf<String>()
    private val notFound = SxmicOutcome.Failed(SxmicFailure.Server(SxmicErrorCode.NOT_FOUND, 404, false))
    private val offline = SxmicOutcome.Failed(SxmicFailure.Unreachable)

    private fun cancels() = SxmicCancels(
        SxmicCancelStore(folder.root),
        Dispatchers.Unconfined,
        apiOf = {
            asked += it
            api
        },
        record = object : SxmicCancelRecord {
            override suspend fun result(requestId: String, api: SxmicSyncApi): SxmicTransactionEntity? = null

            override fun onlyPaused(requestId: String) {
                paused += requestId
            }
        },
    )

    private fun after(block: suspend SxmicCancels.() -> Unit): SxmicCancels =
        cancels().also { runBlocking { it.block() } }

    @Test fun aCancelOutlivesTheProcessUntilItIsAnswered() {
        after { add(HERE) }
        api.onCancel = { offline }
        val again = after { load { true } }
        assertEquals(listOf(HERE), again.waiting.value)
        assertTrue(again.isWaitingFor(HERE.deviceId))
        assertEquals(SxmicFailure.Unreachable, runBlocking { again.tell(HERE.deviceId) })
        assertEquals(listOf(HERE), SxmicCancelStore(folder.root).load(), "nobody has heard of it")
        api.onCancel = { ended(SxmicRequestState.CANCELLED) }
        assertNull(runBlocking { again.tell(HERE.deviceId) })
        assertEquals(emptyList(), again.waiting.value)
        assertEquals(emptyList(), after { load { true } }.waiting.value)
        assertTrue(again.isCancelled(HERE.requestId), "an older answer may still list it")
    }

    @Test fun twoComputersAreEachToldOfTheirOwn() {
        val cancels = after {
            add(HERE)
            add(THERE)
            add(THERE)
        }
        runBlocking { cancels.tell(THERE.deviceId) }
        assertEquals(listOf(THERE.deviceId), asked)
        assertEquals(listOf("cancel ${THERE.requestId}"), api.calls)
        assertEquals(listOf(HERE), cancels.waiting.value)
        assertFalse(cancels.isWaitingFor(THERE.deviceId))
    }

    @Test fun aJobThatHadEndedOtherwiseIsAnsweredWithThatEnd() {
        api.onCancel = { ended(SxmicRequestState.DONE) }
        val cancels = after {
            add(HERE)
            tell(HERE.deviceId)
        }
        val answer = assertIs<SxmicCancelAnswer.Ended>(cancels.answer.value)
        assertEquals(SxmicRequestState.DONE, answer.request.state)
        cancels.consume(answer)
        assertNull(cancels.answer.value)
    }

    @Test fun onlyAnEndSettlesACancel() {
        val server = SxmicOutcome.Failed(SxmicFailure.Server(SxmicErrorCode.INTERNAL_ERROR, 500, true))
        for (said in listOf(offline, server, ended(SxmicRequestState.IN_PROGRESS))) {
            api.onCancel = { said }
            val cancels = after {
                add(HERE)
                tell(HERE.deviceId)
            }
            assertEquals(listOf(HERE), cancels.waiting.value, "$said")
            assertNull(cancels.answer.value)
        }
    }

    /** An older sXmic has no such call: it is told, as before, that the user stopped the job. */
    @Test fun anOlderSxmicIsToldOfAStop() {
        api.onCancel = { notFound }
        api.onRequest = { ended(SxmicRequestState.IN_PROGRESS) }
        val cancels = after {
            add(HERE)
            tell(HERE.deviceId)
        }
        assertEquals("pause ${HERE.requestId} user_stop", api.calls.last())
        assertIs<SxmicCancelAnswer.OnlyPaused>(cancels.answer.value)
        assertEquals(listOf(HERE.requestId), paused)
        assertEquals(emptyList(), cancels.waiting.value)
        assertFalse(cancels.isCancelled(HERE.requestId), "the computer may offer it again")
    }

    @Test fun anOlderSxmicThatCannotPauseItNowIsAskedAgainLater() {
        api.onCancel = { notFound }
        api.onRequest = { ended(SxmicRequestState.IN_PROGRESS) }
        api.onPause = { offline }
        val cancels = after {
            add(HERE)
            tell(HERE.deviceId)
        }
        assertEquals(listOf(HERE), cancels.waiting.value)
        api.onPause = { SxmicOutcome.Failed(SxmicFailure.Server(SxmicErrorCode.REQUEST_PAUSED, 409, true)) }
        runBlocking { cancels.tell(HERE.deviceId) }
        assertEquals(emptyList(), cancels.waiting.value, "it is paused already")
    }

    @Test fun aJobTheComputerDoesNotHaveIsDropped() {
        api.onCancel = { notFound }
        api.onRequest = { notFound }
        val cancels = after {
            add(HERE)
            tell(HERE.deviceId)
        }
        assertIs<SxmicCancelAnswer.Unknown>(cancels.answer.value)
        assertEquals(emptyList(), cancels.waiting.value)
    }

    @Test fun aPairingTakesItsCancelsAlong() {
        val cancels = after {
            add(HERE)
            add(THERE)
            forget(HERE.deviceId)
        }
        assertEquals(listOf(THERE), cancels.waiting.value)
        assertEquals(listOf(), after { load { it.deviceId != THERE.deviceId } }.waiting.value)
    }

    @Test fun aDamagedFileCountsAsEmpty() {
        for (text in listOf("{", "", """{"version":9,"cancels":[]}""")) {
            File(folder.root, SxmicCancelStore.FILE_NAME).writeText(text)
            assertEquals(emptyList(), SxmicCancelStore(folder.root).load(), text)
        }
    }

    private fun ended(state: SxmicRequestState) = SxmicOutcome.Ok(SxmicSyncFixtures.request(state = state))

    private companion object {
        val HERE = SxmicWaitingCancel(SxmicSyncFixtures.DEVICE_ID, SxmicSyncFixtures.REQUEST_ID)
        val THERE = SxmicWaitingCancel("d_LaptopLapt0", "r_OtherOther12")
    }
}
