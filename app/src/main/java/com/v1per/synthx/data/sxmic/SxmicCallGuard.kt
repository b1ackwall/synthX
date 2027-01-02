package com.v1per.synthx.data.sxmic

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs one blocking call so that it ends promptly however it is stopped: cancelling the coroutine, or no progress
 * for [stallMs] (a stalled upload), disconnects the call's connection from a watchdog coroutine. Non-upload calls
 * are bounded by their own connect and read timeouts long before the stall limit.
 */
internal object SxmicCallGuard {
    private const val CHECK_EVERY_MS = 1_000L

    suspend fun <T> run(stallMs: Long, block: (SxmicCallControl) -> T): T = coroutineScope {
        val control = SxmicCallControl()
        val finished = AtomicBoolean(false)
        val watchdog = launch {
            try {
                while (true) {
                    delay(CHECK_EVERY_MS)
                    if (control.idleMillis() > stallMs) {
                        control.abort()
                        break
                    }
                }
            } finally {
                // Cancelled before the call ended: close its connection so a blocked write or read returns.
                if (!finished.get()) control.abort()
            }
        }
        try {
            runInterruptible { control.runAsWorker { block(control) } }
        } finally {
            finished.set(true)
            watchdog.cancel()
        }
    }
}
