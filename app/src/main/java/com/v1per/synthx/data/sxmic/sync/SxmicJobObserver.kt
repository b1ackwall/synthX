package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.sxmic.SxmicErrorCode
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicJob
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicSyncApi
import com.v1per.synthx.data.sxmic.TransactionReasonWire
import com.v1per.synthx.data.sxmic.TransactionWire
import kotlinx.coroutines.withTimeoutOrNull

/** What one song of a job reached. */
internal data class SxmicSongResult(
    val songId: String,
    val step: SxmicSongStep,
    val reason: String? = null,
    val size: Long? = null,
)

/** Hears what a running job does, for the record of transactions. No call waits or fails. */
internal interface SxmicJobObserver {
    /** The computer described the job; [lost] while it does not answer. */
    fun progress(job: SxmicJob, lost: Boolean = false)

    fun songs(requestId: String, results: List<SxmicSongResult>)
}

internal object SxmicNoJobObserver : SxmicJobObserver {
    override fun progress(job: SxmicJob, lost: Boolean) = Unit

    override fun songs(requestId: String, results: List<SxmicSongResult>) = Unit
}

/** The session's way to the record: whatever records jobs in this process sets [target]. */
internal class SxmicJobRecord(
    /** The user cancelled the job here: what its run still reports is no news. */
    private val isCancelled: (requestId: String) -> Boolean = { false },
) : SxmicJobObserver {
    @Volatile var target: SxmicJobRecorder? = null

    /** The last job that ended in this process, as recorded. */
    @Volatile var lastEnd: SxmicTransactionEntity? = null
        private set

    /** The job the user stopped here, until its computer has heard of it. */
    @Volatile var stopped: String? = null

    override fun progress(job: SxmicJob, lost: Boolean) {
        if (!isCancelled(job.requestId)) target?.progress(job, lost)
    }

    override fun songs(requestId: String, results: List<SxmicSongResult>) {
        target?.songs(requestId, results)
    }

    /** The user forgot the job here; to its computer it is one the user stopped. */
    fun stopped(requestId: String, reason: String) {
        stopped = requestId
        target?.paused(requestId, reason)
    }

    /** The user cancelled the job here; its computer has yet to answer. */
    fun cancelled(requestId: String) {
        target?.paused(requestId, SxmicJobPause.PHONE_CANCELLED)
    }

    /**
     * The run of a job ended; without [outcome] its computer says so. Returns its transaction once that is over; null
     * when it is not, or is not recorded.
     */
    suspend fun ended(
        requestId: String,
        outcome: SxmicRunOutcome?,
        api: SxmicSyncApi,
        aheadMillis: Long,
    ): SxmicTransactionEntity? {
        val recorder = target ?: return null
        return withTimeoutOrNull(END_LIMIT_MS) {
            val answer = if (outcome == null || outcome is SxmicRunOutcome.Finished ||
                outcome is SxmicRunOutcome.Reported
            ) {
                api.wholeTransaction(requestId)
            } else {
                null
            }
            recorder.ended(requestId, outcome, answer, aheadMillis)?.also { lastEnd = it }
        }
    }

    private companion object {
        /** How long the end of a job may keep the service; the next answer of the computer settles the rest. */
        const val END_LIMIT_MS = 5_000L
    }
}

/** What the computer recorded of a request, with every reason it has for a song without a vector. */
internal data class SxmicWholeTransaction(val wire: TransactionWire, val reasons: List<TransactionReasonWire>)

private const val MAX_REASON_PAGES = 500

/** Reads the computer's record of [requestId], page by page. */
internal suspend fun SxmicSyncApi.wholeTransaction(requestId: String): SxmicOutcome<SxmicWholeTransaction> {
    val first = when (val answer = transaction(requestId)) {
        is SxmicOutcome.Ok -> answer.value
        is SxmicOutcome.Failed -> return answer
    }
    val reasons = first.reasons.toMutableList()
    var after = first.reasonsAfter
    var pages = 1
    while (after != null && pages++ < MAX_REASON_PAGES) {
        when (val page = transaction(requestId, after)) {
            is SxmicOutcome.Ok -> {
                reasons += page.value.reasons
                after = page.value.reasonsAfter?.takeIf { it > checkNotNull(after) }
            }

            is SxmicOutcome.Failed -> return page
        }
    }
    return SxmicOutcome.Ok(SxmicWholeTransaction(first, reasons))
}

/** The computer keeps no record of the request: it is an older sXmic, or the record is another phone's. */
internal fun SxmicOutcome<*>.hasNoRecord(): Boolean = this is SxmicOutcome.Failed &&
    (failure as? SxmicFailure.Server)?.code == SxmicErrorCode.NOT_FOUND
