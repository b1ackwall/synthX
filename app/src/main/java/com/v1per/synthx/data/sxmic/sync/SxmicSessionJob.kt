package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.sxmic.SxmicBackoff
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicPauseReason
import com.v1per.synthx.data.sxmic.SxmicSyncApi
import kotlinx.coroutines.sync.withLock

/** The stored job, when it is the current computer's. */
internal suspend fun SxmicSession.loadJob(): SxmicJobState? {
    val deviceId = load()?.deviceId
    return storedJob.load()?.takeIf { it.deviceId == deviceId }
}

/**
 * Cancels the stored transfer, or [offered], which the current computer offers to resume, without waiting for its
 * computer: nothing of it is left here but the cancel, which waits in [SxmicSession.cancels] until that has answered.
 */
internal suspend fun SxmicSession.cancelJob(offered: String? = null) {
    val stored = storedJob.current.value?.takeIf { offered == null || it.requestId == offered }
    val requestId = stored?.requestId ?: offered ?: return
    val deviceId = stored?.deviceId ?: state.value.pairing?.deviceId ?: return
    cancels.add(SxmicWaitingCancel(deviceId, requestId))
    if (stored != null) storedJob.clear()
    jobRecord.cancelled(requestId)
    launchDetached {
        // The heartbeat tells a computer that cannot be reached now.
        if (permission.granted() && cancels.tell(deviceId) == null) pingSoon()
    }
}

/**
 * Sends the pause the stored job still owes the PC (PROTOCOL.md 7.4), if any. True once nothing is owed: the
 * pause was taken, or the PC answered it cannot be paused any more (the request ended or is paused already).
 * False when the PC could not be reached; the next answer tries again.
 */
internal suspend fun SxmicSession.reportOwedPause(): Boolean = pauseMutex.withLock {
    load()
    val job = storedJob.load() ?: return true
    val owed = job.owedPause ?: return true
    val api = apiOf(job.deviceId) ?: return false
    val outcome = api.pause(job.requestId, owed)
    val settled = when (outcome) {
        is SxmicOutcome.Ok -> true
        is SxmicOutcome.Failed -> !SxmicBackoff.isTransient(outcome.failure)
    }
    if (settled) storedJob.update { if (it.requestId == job.requestId) it.copy(pauseReported = true) else it }
    settled
}

/** The record of transactions, as the waiting cancels use it. */
internal fun SxmicSession.cancelRecord(): SxmicCancelRecord = object : SxmicCancelRecord {
    override suspend fun result(requestId: String, api: SxmicSyncApi): SxmicTransactionEntity? =
        jobRecord.ended(requestId, outcome = null, api, state.value.serverAheadMillis)

    override fun onlyPaused(requestId: String) = jobRecord.stopped(requestId, SxmicPauseReason.USER_STOP.wire)
}
