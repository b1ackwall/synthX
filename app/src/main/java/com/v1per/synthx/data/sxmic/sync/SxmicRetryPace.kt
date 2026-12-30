package com.v1per.synthx.data.sxmic.sync

/** How long the heartbeat waits after each failure in a row: 3 s, then twice as long each time, up to 60 s. */
internal class SxmicRetryPace {
    private var failures = 0

    /** The next failure is the first again. */
    fun reset() {
        failures = 0
    }

    /** The wait after one more failure; [steady] keeps it at the first step. */
    fun next(steady: Boolean): Long {
        if (steady) {
            failures = 0
            return FIRST_MS
        }
        val wait = (FIRST_MS shl failures).coerceAtMost(LONGEST_MS)
        if (wait < LONGEST_MS) failures++
        return wait
    }

    companion object {
        const val FIRST_MS = 3_000L
        const val LONGEST_MS = 60_000L
    }
}
