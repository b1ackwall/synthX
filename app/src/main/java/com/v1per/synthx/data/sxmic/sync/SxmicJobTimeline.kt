package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.sxmic.SxmicJob
import com.v1per.synthx.data.sxmic.SxmicNextAction
import com.v1per.synthx.data.sxmic.SxmicPauseReason
import com.v1per.synthx.data.sxmic.SxmicRequestState

/** What a job's timeline can say; the steps are in their order. */
enum class SxmicJobEvent(val wire: String, val isStep: Boolean = false) {
    ACCEPTED("accepted"),
    SENDING_SONGS("receiving", isStep = true),
    SONGS_SENT("received", isStep = true),
    COMPUTING("computing", isStep = true),
    COMPUTED("computed", isStep = true),
    RECEIVING_VECTORS("sending", isStep = true),
    VECTORS_RECEIVED("sent", isStep = true),
    PAUSED("paused"),
    RESUMED("resumed"),
    ENDED("ended"),
    ;

    companion object {
        fun fromWire(value: String): SxmicJobEvent? = entries.firstOrNull { it.wire == value }
    }
}

/** What can interrupt a job besides [SxmicPauseReason]; the computer uses the same words. */
internal object SxmicJobPause {
    const val CONNECTION_LOST = "connection_lost"
    const val WAITING_FOR_PHONE = "waiting_phone"
    const val COMPUTE_PAUSED = "compute_paused"
    const val QUEUED = "queued"

    /** This phone gave up after repeated problems; the page offers to start it again. */
    const val PROBLEM = "problem"

    /** The user cancelled the job here and its computer has yet to answer; the real result takes its place. */
    const val PHONE_CANCELLED = "phone_cancelled"
}

/** A job at this moment: its counts, whether anything moves, and what interrupts it, the most important first. */
internal data class SxmicJobSituation(
    val counts: SxmicJobCounts,
    val moving: Boolean = false,
    val pauses: List<String> = emptyList(),
) {
    val state: SxmicTransactionState
        get() = if (pauses.isNotEmpty() && !moving) SxmicTransactionState.PAUSED else SxmicTransactionState.RUNNING

    /** Why it is paused; while it runs, only that computing is paused meanwhile. */
    val reason: String?
        get() = if (state == SxmicTransactionState.PAUSED) {
            pauses.first()
        } else {
            SxmicJobPause.COMPUTE_PAUSED.takeIf { it in pauses }
        }

    /** The steps the counts show as reached. */
    val steps: List<SxmicJobEvent>
        get() = with(counts) {
            val tried = computed + failed
            val arrived = toReceive > 0 && received + skipped + unsent >= toReceive
            val done = vectors == onPhone && tried >= toCompute
            listOf(
                SxmicJobEvent.SENDING_SONGS to (toReceive > 0 && SxmicJobPause.QUEUED !in pauses),
                SxmicJobEvent.SONGS_SENT to arrived,
                SxmicJobEvent.COMPUTING to (tried > 0),
                SxmicJobEvent.COMPUTED to (tried > 0 && arrived && tried >= toCompute),
                SxmicJobEvent.RECEIVING_VECTORS to (onPhone > 0),
                SxmicJobEvent.VECTORS_RECEIVED to (onPhone > 0 && done),
            ).filter { (_, reached) -> reached }.map { (step, _) -> step }
        }

    companion object {
        /** What [job] says, with [before] holding the songs this phone left out. */
        fun of(job: SxmicJob, before: SxmicJobCounts, lost: Boolean, leftOutBytes: Long = 0): SxmicJobSituation {
            val computing = job.computeDone + job.computeFailed < job.computeSongs
            val queued = job.phase == PHASE_QUEUED || (job.queuePosition ?: 0) > 0
            val waits = job.next is SxmicNextAction.Wait
            val pauses = buildList {
                if (job.state == SxmicRequestState.PAUSED) add(job.reason ?: SxmicJobPause.PROBLEM)
                if (lost) add(SxmicJobPause.CONNECTION_LOST)
                if (queued) add(SxmicJobPause.QUEUED)
                if (job.computePaused && computing) add(SxmicJobPause.COMPUTE_PAUSED)
            }
            val stopped = lost || job.state == SxmicRequestState.PAUSED
            return SxmicJobSituation(before.after(job, leftOutBytes), moving = !stopped && !waits, pauses = pauses)
        }

        private const val PHASE_QUEUED = "queued"
    }
}

/** How a job that ended by itself counts when its computer, an older sXmic, keeps no record. */
internal fun sxmicJobResult(type: String, delivered: Boolean, counts: SxmicJobCounts): SxmicTransactionState {
    val complete = delivered && counts.onPhone >= counts.vectors && counts.failed == 0 && counts.unsent == 0
    return when {
        complete -> SxmicTransactionState.SUCCESS
        counts.onPhone > 0 -> SxmicTransactionState.PARTIAL
        counts.computed > 0 && type != SxmicTransactionType.SEND -> SxmicTransactionState.PARTIAL
        else -> SxmicTransactionState.FAILED
    }
}

/** The same interruption again this soon is counted on its first line instead of listed again. */
internal const val SXMIC_REPEAT_MS = 5 * 60 * 1_000L

/** [before] with what is new at [now]: what goes on again, the steps reached, then what interrupts the job. */
internal fun sxmicTimeline(
    id: String,
    before: List<SxmicJobEventEntity>,
    situation: SxmicJobSituation,
    now: Long,
): List<SxmicJobEventEntity> {
    val events = before.toMutableList()
    fun add(event: SxmicJobEvent, reason: String? = null) {
        events += SxmicJobEventEntity(id, (events.lastOrNull()?.position ?: -1) + 1, now, event.wire, reason)
    }
    for (reason in openPauses(events)) if (reason !in situation.pauses) add(SxmicJobEvent.RESUMED, reason)
    val logged = events.map { it.event }.toSet()
    situation.steps.filter { it.wire !in logged }.forEach(::add)
    for (reason in situation.pauses) {
        if (reason !in openPauses(events) && !continuesPause(events, reason, now)) add(SxmicJobEvent.PAUSED, reason)
    }
    return events
}

/** The interruptions that have not been followed by their end. */
internal fun openPauses(events: List<SxmicJobEventEntity>): List<String> {
    val open = mutableListOf<String>()
    for (event in events) {
        val reason = event.reason ?: continue
        if (event.event == SxmicJobEvent.PAUSED.wire) open += reason
        if (event.event == SxmicJobEvent.RESUMED.wire) open -= reason
    }
    return open
}

/** A connection that was back for a short time only: its first line goes on, and counts it. */
private fun continuesPause(events: MutableList<SxmicJobEventEntity>, reason: String, now: Long): Boolean {
    if (reason != SxmicJobPause.CONNECTION_LOST) return false
    val back = events.lastOrNull { it.event == SxmicJobEvent.RESUMED.wire && it.reason == reason } ?: return false
    if (now - back.at > SXMIC_REPEAT_MS) return false
    events -= back
    val first = events.indexOfLast { it.event == SxmicJobEvent.PAUSED.wire && it.reason == reason }
    events[first] = events[first].copy(times = events[first].times + 1)
    return true
}
