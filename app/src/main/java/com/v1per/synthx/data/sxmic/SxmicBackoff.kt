package com.v1per.synthx.data.sxmic

import kotlin.math.roundToLong
import kotlin.random.Random

/**
 * Retry with back-off (PROTOCOL.md 10.10): 2 s doubling up to 5 minutes, ±20 % jitter, at most 8 attempts per
 * request. Only transient failures are repeated ([isTransient]); anything else is returned at once.
 */
class SxmicBackoff(
    private val random: () -> Double = Random.Default::nextDouble,
    val maxAttempts: Int = MAX_ATTEMPTS,
) {
    /** The wait before retry number [retry] (0 for the wait after the first attempt), jitter included. */
    fun delayMillis(retry: Int): Long {
        val doublings = retry.coerceIn(0, MAX_DOUBLINGS)
        val base = minOf(BASE_MS shl doublings, MAX_MS)
        val factor = 1.0 + JITTER * (random() * 2.0 - 1.0)
        return (base * factor).roundToLong()
    }

    /**
     * Runs [call] until it succeeds, fails for good, or [maxAttempts] attempts were made. [sleep] waits (a
     * coroutine delay in the app, a recorder in tests); [onTransient] sees every transient failure before its wait.
     */
    suspend fun <T> run(
        sleep: suspend (Long) -> Unit,
        transient: (SxmicFailure) -> Boolean = ::isTransient,
        onTransient: (SxmicFailure) -> Unit = {},
        call: suspend () -> SxmicOutcome<T>,
    ): SxmicOutcome<T> {
        var attempt = 0
        while (true) {
            val outcome = call()
            if (outcome !is SxmicOutcome.Failed || !transient(outcome.failure)) return outcome
            onTransient(outcome.failure)
            if (++attempt >= maxAttempts) return outcome
            sleep(delayMillis(attempt - 1))
        }
    }

    companion object {
        const val MAX_ATTEMPTS = 8
        const val BASE_MS = 2_000L
        const val MAX_MS = 300_000L
        const val JITTER = 0.2
        private const val MAX_DOUBLINGS = 20
        private const val HTTP_REQUEST_TIMEOUT = 408
        private const val HTTP_SERVER_ERROR_FROM = 500

        /**
         * Network failures, and server errors the PC marks retryable or that carry a 5xx or 408 status (a newer
         * PC's unknown code is judged by its status class and `retryable`, section 9; a 503 has no body).
         */
        fun isTransient(failure: SxmicFailure): Boolean = when (failure) {
            SxmicFailure.Unreachable -> true

            is SxmicFailure.Server ->
                failure.retryable || failure.httpStatus >= HTTP_SERVER_ERROR_FROM ||
                    failure.httpStatus == HTTP_REQUEST_TIMEOUT

            else -> false
        }

        /**
         * Only the network and the PC's own trouble (5xx, 408). A job step uses this: its retryable 409s
         * (queued, paused, lookahead full and the like) send the runner back to `GET /jobs/{job}` instead.
         */
        fun isNetworkOrServer(failure: SxmicFailure): Boolean = when (failure) {
            SxmicFailure.Unreachable -> true

            is SxmicFailure.Server ->
                failure.httpStatus >= HTTP_SERVER_ERROR_FROM ||
                    failure.httpStatus == HTTP_REQUEST_TIMEOUT

            else -> false
        }
    }
}
