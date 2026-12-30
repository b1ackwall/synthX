package com.v1per.synthx.data.sxmic.sync

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

/** A holder's claim on the heartbeat. Release it exactly once. */
fun interface SxmicHold {
    fun release()
}

/**
 * Runs [beat] again and again in [scope] while anyone holds it. [beat] returns the seconds to wait before the next one:
 * 0 after an answer, and then the next follows at once, but never sooner than [MIN_GAP_MS] after this one started, so a
 * PC that does not hold pings is not pinged in a tight loop. [wake] gives up the beat in flight and starts a new one.
 */
internal class SxmicPingLoop(private val scope: CoroutineScope, private val beat: suspend () -> Int) {
    private val monitor = Any()
    private val holders = mutableMapOf<Int, Int>()
    private var loop: Job? = null
    private val wake = Channel<Unit>(Channel.CONFLATED)

    /** Claims the loop for a holder of [kind]; it starts with the first and stops when the last one releases. */
    fun acquire(kind: Int): SxmicHold {
        synchronized(monitor) {
            holders[kind] = holderCount(kind) + 1
            if (loop?.isActive != true) loop = scope.launch { run() }
        }
        var released = false
        return SxmicHold {
            synchronized(monitor) {
                check(!released) { "sXmic heartbeat hold released twice" }
                released = true
                holders[kind] = holderCount(kind) - 1
                if (holders.values.sum() == 0) {
                    loop?.cancel()
                    loop = null
                }
            }
        }
    }

    fun holderCount(kind: Int): Int = synchronized(monitor) { holders[kind] ?: 0 }

    fun wake() {
        wake.trySend(Unit)
    }

    private suspend fun run() {
        // Whatever asked for a beat while none ran gets the first one.
        wake.tryReceive()
        while (true) {
            val waitMs = coroutineScope { beatOrWake() }
            if (waitMs > 0) withTimeoutOrNull(waitMs) { wake.receive() }
        }
    }

    /** One beat, given up when [wake] is called meanwhile; returns the milliseconds to wait before the next. */
    private suspend fun CoroutineScope.beatOrWake(): Long {
        val gap = launch { delay(MIN_GAP_MS) }
        val current = async { beat() }
        val seconds = select {
            current.onAwait { it }
            wake.onReceive { null }
        }
        if (seconds == null) {
            current.cancel()
            gap.cancel()
            return 0
        }
        if (seconds == 0) {
            select {
                gap.onJoin { }
                wake.onReceive { }
            }
        }
        gap.cancel()
        return seconds * MILLIS_PER_SECOND
    }

    companion object {
        const val MIN_GAP_MS = 1_000L
        private const val MILLIS_PER_SECOND = 1_000L
    }
}
