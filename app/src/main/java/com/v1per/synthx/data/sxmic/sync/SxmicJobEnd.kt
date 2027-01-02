package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.sxmic.SxmicPauseReason
import com.v1per.synthx.data.sxmic.SxmicRequestState
import kotlinx.coroutines.withTimeoutOrNull

/** How a job or a piece of accepted work ended, as its notification says it. */
enum class SxmicEnding {
    FINISHED,
    FAILED,

    /** Cancelled on the PC. */
    CANCELLED,

    /** The PC ended the request first: it timed out, or was cancelled there. */
    CLOSED,

    /** Android's time limit stopped work that cannot be resumed. */
    TIME_LIMIT,
}

/**
 * How long the report of a time limit may keep the service: Android allows a few seconds after `onTimeout` before it
 * ends the whole app.
 */
internal const val LIMIT_REPORT_MS = 3_000L

/**
 * Runs [start], a call that puts a service in the foreground. False when Android refuses it: from the background, or
 * once the time limit is used up.
 */
internal fun sxmicForegroundAllowed(start: () -> Unit): Boolean = try {
    start()
    true
} catch (_: IllegalStateException) {
    false
} catch (_: SecurityException) {
    false
}

/** Records in the stored job that this phone paused it, and that its computer has yet to hear so. */
internal suspend fun SxmicSession.recordPause(reason: SxmicPauseReason): SxmicJobState? = storedJob.update {
    it.copy(serviceRunning = false, lastPause = reason.wire, pauseReported = false)
}

/**
 * Android's time limit: records the pause and tells the computer, within [LIMIT_REPORT_MS], so the service may stop
 * afterwards. An unsent report stays owed and goes out when synthX next connects. Returns the paused job, if any.
 */
internal suspend fun SxmicSession.pauseAtLimit(): SxmicJobState? {
    val job = recordPause(SxmicPauseReason.FGS_TIMEOUT) ?: return null
    withTimeoutOrNull(LIMIT_REPORT_MS) { reportOwedPause() }
    return job
}

/**
 * Brings the stored [job] up to date after its run. A job its computer no longer has, or that was cancelled there, is
 * forgotten at once, which allows switching again, and so is one whose [result] is recorded: the page shows that. Any
 * other end is kept until the page has shown it.
 */
internal suspend fun SxmicSession.settle(
    job: SxmicJobState,
    outcome: SxmicRunOutcome,
    result: SxmicTransactionEntity? = null,
) {
    when {
        outcome == SxmicRunOutcome.PairingLost ->
            computers.list.value.byDevice(job.deviceId)?.let { forget(it.id, removedOnPc = true) }

        result != null || outcome == SxmicRunOutcome.JobGone -> storedJob.clear()

        sxmicEnding(outcome) == SxmicEnding.CANCELLED -> storedJob.clear()

        else -> storedJob.update { sxmicJobAfter(it, outcome) }
    }
}

/** How the job ended, or null when it only paused or goes on without this phone. */
internal fun sxmicEnding(outcome: SxmicRunOutcome): SxmicEnding? = when (outcome) {
    is SxmicRunOutcome.Finished -> when (outcome.job.state) {
        SxmicRequestState.DONE -> SxmicEnding.FINISHED
        SxmicRequestState.CANCELLED -> SxmicEnding.CANCELLED
        else -> SxmicEnding.FAILED
    }

    SxmicRunOutcome.PairingLost, SxmicRunOutcome.JobGone, is SxmicRunOutcome.Reported, is SxmicRunOutcome.Stopped ->
        SxmicEnding.FAILED

    is SxmicRunOutcome.Paused, SxmicRunOutcome.MayDisconnect, SxmicRunOutcome.PcUnreachable,
    SxmicRunOutcome.Interrupted,
    -> null
}

/**
 * The stored job after a run ended with [outcome]. A run interrupted by a restore keeps `service_running`, so the
 * page offers to resume it like after a reboot.
 */
internal fun sxmicJobAfter(state: SxmicJobState, outcome: SxmicRunOutcome): SxmicJobState = when (outcome) {
    SxmicRunOutcome.Interrupted -> state

    SxmicRunOutcome.PcUnreachable -> state.copy(
        serviceRunning = false,
        lastPause = SxmicPauseReason.PC_UNREACHABLE.wire,
        pauseReported = false,
    )

    is SxmicRunOutcome.Paused -> state.copy(
        serviceRunning = false,
        lastPause = outcome.job.reason,
        pauseReported = true,
    )

    is SxmicRunOutcome.Stopped -> state.copy(serviceRunning = false, stoppedOnError = true)

    else -> state.copy(serviceRunning = false)
}
