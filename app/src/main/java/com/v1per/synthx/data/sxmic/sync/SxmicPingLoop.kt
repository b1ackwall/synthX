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

/** What the loop does after one beat. */
internal enum class SxmicBeat {
    /** The computer answered: the next beat follows at once. */
    ANSWERED,

    /** Nobody answered, not usably, or it is not allowed: the next one waits as [SxmicRetryPace] says. */
    FAILED,

    /** There is nobody to ask: nothing runs until a wake. */
    NOTHING_TO_DO,
}

/**
 * Runs [beat] again and again in [scope] while anyone holds it. After an answer the next one follows at once, but never
 * sooner than [MIN_GAP_MS] after this one started, so a PC that does not hold pings is not pinged in a tight loop.
 * After a failure it waits longer each time, unless [steady] says that somebody is watching.
 *
 * [wake] gives up the beat in flight and starts a new one. [retrySoon] only ends a wait. Both, and the first hold,
 * start the waits from the shortest again.
 */
internal class SxmicPingLoop(
    private val scope: CoroutineScope,
    private val steady: () -> Boolean = { false },
    private val beat: suspend () -> SxmicBeat,
) {
    private val monitor = Any()
    private val holders = mutableMapOf<Int, Int>()
    private var loop: Job? = null
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val retry = Channel<Unit>(Channel.CONFLATED)
    private val pace = SxmicRetryPace()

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

    fun retrySoon() {
        retry.trySend(Unit)
    }

    private suspend fun run() {
        // Whatever asked for a beat while none ran gets the first one.
        wake.tryReceive()
        retry.tryReceive()
        pace.reset()
        while (true) {
            when (coroutineScope { beatOrWake() }) {
                SxmicBeat.ANSWERED -> {
                    retry.tryReceive()
                    pace.reset()
                }

                SxmicBeat.FAILED -> pause(pace.next(steady()))

                SxmicBeat.NOTHING_TO_DO -> pause(null)

                // Woken.
                null -> pace.reset()
            }
        }
    }

    /** Waits [millis], or without an end, for a [wake] or a [retrySoon]. */
    private suspend fun pause(millis: Long?) {
        val called = withTimeoutOrNull(millis ?: Long.MAX_VALUE) {
            select {
                wake.onReceive { }
                retry.onReceive { }
            }
        }
        if (called != null) pace.reset()
    }

    /** One beat, or null when [wake] gave it up. */
    private suspend fun CoroutineScope.beatOrWake(): SxmicBeat? {
        val gap = launch { delay(MIN_GAP_MS) }
        val current = async { beat() }
        val result = select {
            current.onAwait { it }
            wake.onReceive { null }
        }
        if (result == null) current.cancel()
        if (result == SxmicBeat.ANSWERED) {
            select {
                gap.onJoin { }
                wake.onReceive { }
            }
        }
        gap.cancel()
        return result
    }

    companion object {
        const val MIN_GAP_MS = 1_000L
    }
}
