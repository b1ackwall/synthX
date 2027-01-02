package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.sxmic.SxmicAcceptedBy
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicRequest
import com.v1per.synthx.data.sxmic.SxmicRequestState
import com.v1per.synthx.data.sxmic.TransactionWire
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What the user's and the automatic answers leave in the record. Neither call waits or fails. */
internal interface SxmicTransactionLog {
    fun accepted(request: SxmicRequest, by: SxmicAcceptedBy)

    fun declined(requestId: String)
}

/**
 * Follows [session] for the record of library info, of jobs and of delivered plays: a request that arrives, how a send
 * or a delivery ends, what stops a job, and, with every answer of the computer, how the open job stands while this phone does nothing for it, and the
 * transactions whose end this phone does not know. Those are asked about once the computer no longer lists the request
 * as open (PROTOCOL.md 7.19). One it has no answer for is not asked about again by this process.
 */
internal class SxmicTransactionFollower(
    private val session: SxmicSession,
    private val recorder: SxmicTransactionRecorder,
    private val jobs: SxmicJobRecorder,
    private val plays: SxmicPlayRecorder,
) : SxmicTransactionLog {
    private val unanswerable = mutableSetOf<String>()

    /** Counts the ends of sends and of job runs: each may leave something to ask about. */
    private val ends = MutableStateFlow(0)

    /** Runs as long as [scope]. */
    fun start(scope: CoroutineScope) {
        session.jobRecord.target = jobs
        scope.launch {
            session.storedJob.current.collect { job ->
                val reason = job?.lastPause ?: return@collect
                if (!job.serviceRunning) jobs.paused(job.requestId, reason)
            }
        }
        scope.launch {
            session.serviceRunning.drop(1).filter { !it }.collect { ends.update { it + 1 } }
        }
        scope.launch {
            session.work.metadataSend.collect { send ->
                if (send == null || send is SxmicMetadataSendState.Sending) return@collect
                recorder.sendEnded(send)
                ends.update { it + 1 }
            }
        }
        scope.launch {
            session.plays.ends.collect { known ->
                if (known.isEmpty()) return@collect
                known.values.forEach(plays::ended)
                ends.update { it + 1 }
            }
        }
        scope.launch {
            combine(session.state, ends, ::Pair)
                .filter { (state, _) -> state.link == SxmicLink.CONNECTED }
                .distinctUntilChangedBy { (state, ended) -> Triple(state.pairing?.deviceId, state.answers, ended) }
                .collect { (state, _) -> onAnswer(state) }
        }
    }

    override fun accepted(request: SxmicRequest, by: SxmicAcceptedBy) {
        if (SxmicTransactionType.of(request) == null) return
        session.state.value.asked(request)?.let { recorder.accepted(it, by) }
    }

    override fun declined(requestId: String) = recorder.declined(requestId)

    private suspend fun onAnswer(state: SxmicSessionState) {
        val computerId = state.pairing?.computerId ?: return
        val open = state.openRequest
        if (open != null && open.state in UNANSWERED) state.asked(open)?.let(recorder::received)
        val sending = (session.work.metadataSend.value as? SxmicMetadataSendState.Sending)?.requestId
        val running = session.storedJob.current.value?.requestId.takeIf { session.serviceRunning.value }
        for (row in recorder.unsettled(computerId)) {
            if (row.id == sending || row.id == running) continue
            // Under way here, or cut off and not looked into yet: the computer knows less.
            if (row.type in SxmicTransactionType.PLAYS && session.plays.isKept(row.id)) continue
            // Told first; its computer answers before anything else is asked.
            if (session.cancels.waiting.value.any { it.requestId == row.id && it.deviceId == state.pairing.deviceId }) {
                continue
            }
            if (row.id == open?.id) {
                val listed = open.state !in UNANSWERED && !session.cancels.isCancelled(open.id)
                if (row.type in SxmicTransactionType.JOBS && listed) mirror(open, state)
            } else if (row.id !in unanswerable && !settle(row, state)) {
                return
            }
        }
    }

    /** An open job that this phone does nothing for now: it stands as its computer says. */
    private suspend fun mirror(open: SxmicRequest, state: SxmicSessionState) {
        val api = state.pairing?.let { session.apiOf(it.deviceId) } ?: return
        val answer = if (open.id in unanswerable) null else api.transaction(open.id)
        if (answer is SxmicOutcome.Ok && stoppedMeanwhile(open.id, answer.value)) return
        when {
            answer is SxmicOutcome.Ok -> jobs.mirrored(SxmicWholeTransaction(answer.value, emptyList()))

            answer == null || answer.hasNoRecord() -> {
                unanswerable += open.id
                jobs.mirrored(open.id, open.state, open.reason)
            }
        }
    }

    /** This phone stopped the job, and the computer answered before it heard of that. */
    private fun stoppedMeanwhile(id: String, answer: TransactionWire): Boolean {
        val record = session.jobRecord
        if (record.stopped == id) {
            if (answer.state != SxmicTransactionState.PAUSED.wire) return true
            record.stopped = null
        }
        val stored = session.storedJob.current.value?.takeIf { it.requestId == id }?.lastPause
        return stored != null && answer.reason != stored
    }

    /** False when the computer could not be asked: its next answer tries again. */
    private suspend fun settle(row: SxmicTransactionEntity, state: SxmicSessionState): Boolean {
        val api = state.pairing?.let { session.apiOf(it.deviceId) } ?: return false
        when (val answer = api.wholeTransaction(row.id)) {
            is SxmicOutcome.Ok -> if (row.type in SxmicTransactionType.JOBS) {
                jobs.settled(answer.value, state.serverAheadMillis)
            } else {
                recorder.settled(answer.value.wire, state.serverAheadMillis)
            }

            is SxmicOutcome.Failed -> {
                if (!answer.hasNoRecord()) return false
                unanswerable += row.id
                recorder.unanswered(row.id)
            }
        }
        return true
    }

    private fun SxmicSessionState.asked(request: SxmicRequest): SxmicAsked? = pairing?.let {
        SxmicAsked(
            computerId = it.computerId,
            computerName = session.computers.list.value.byId(it.computerId)?.name,
            phoneName = it.deviceName,
            request = request,
            aheadMillis = serverAheadMillis,
        )
    }

    private companion object {
        /** The states of a request that waits for this phone. */
        val UNANSWERED = setOf(SxmicRequestState.PENDING, SxmicRequestState.PICKED_UP)
    }
}
