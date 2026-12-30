package com.v1per.synthx.data.sxmic

import com.v1per.synthx.ui.testing.TestTimeouts
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** PROTOCOL.md 10.10: 2 s doubling to 5 minutes, ±20 % jitter, at most 8 tries, only transient failures. */
class SxmicBackoffTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm()

    @Test fun theWaitsDoubleUpToFiveMinutes() {
        val middle = SxmicBackoff(random = { 0.5 })
        assertEquals(
            listOf(2_000L, 4_000, 8_000, 16_000, 32_000, 64_000, 128_000, 256_000, 300_000, 300_000),
            (0..9).map(middle::delayMillis),
        )
    }

    @Test fun jitterStaysWithinTwentyPercent() {
        assertEquals(1_600L, SxmicBackoff(random = { 0.0 }).delayMillis(0))
        assertEquals(240_000L, SxmicBackoff(random = { 0.0 }).delayMillis(12))
        val random = Random(42)
        val backoff = SxmicBackoff(random = random::nextDouble)
        repeat(10_000) {
            val retry = it % 10
            val base = minOf(2_000L shl retry, 300_000L)
            val wait = backoff.delayMillis(retry)
            assertTrue(wait in (base * 0.8).toLong()..(base * 1.2).toLong(), "$wait for $retry")
        }
    }

    @Test fun atMostEightTriesAndOnlyForTransientFailures() = runBlocking {
        val sleeps = mutableListOf<Long>()
        var calls = 0
        val outcome = SxmicBackoff(random = { 0.5 }).run(sleep = { sleeps += it }) {
            calls++
            SxmicOutcome.Failed(SxmicFailure.Unreachable)
        }
        assertEquals(SxmicOutcome.Failed(SxmicFailure.Unreachable), outcome)
        assertEquals(8, calls)
        assertEquals(7, sleeps.size)

        calls = 0
        SxmicBackoff().run(sleep = { error("no wait") }) {
            calls++
            SxmicOutcome.Failed(SxmicFailure.Server(SxmicErrorCode.BAD_REQUEST, 400, false))
        }
        assertEquals(1, calls)
    }

    @Test fun transientMeansNetworkRetryable5xxOr408() {
        assertTrue(SxmicBackoff.isTransient(SxmicFailure.Unreachable))
        assertTrue(SxmicBackoff.isTransient(SxmicFailure.Server(SxmicErrorCode.JOB_QUEUED, 409, true)))
        assertTrue(SxmicBackoff.isTransient(SxmicFailure.Server(SxmicErrorCode.UNKNOWN, 503, false)))
        assertTrue(SxmicBackoff.isTransient(SxmicFailure.Server(SxmicErrorCode.REQUEST_TIMEOUT, 408, false)))
        assertTrue(!SxmicBackoff.isTransient(SxmicFailure.IdentityChanged()))
        assertTrue(!SxmicBackoff.isTransient(SxmicFailure.Server(SxmicErrorCode.NOT_REQUESTED, 409, false)))
        assertTrue(!SxmicBackoff.isNetworkOrServer(SxmicFailure.Server(SxmicErrorCode.JOB_QUEUED, 409, true)))
        assertTrue(SxmicBackoff.isNetworkOrServer(SxmicFailure.Server(SxmicErrorCode.INTERNAL_ERROR, 500, true)))
    }
}
