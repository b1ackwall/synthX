package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.sxmic.SxmicAcceptedBy
import com.v1per.synthx.data.sxmic.SxmicErrorCode
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicRequest
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import com.v1per.synthx.data.sxmic.SxmicRequestState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What the user's and the automatic answers leave in the record. Neither call waits or fails. */
internal interface SxmicTransactionLog {
    fun accepted(request: SxmicRequest, by: SxmicAcceptedBy)

    fun declined(requestId: String)
}

/**
 * Follows [session] for the record of library info: a request that arrives, how a send ends, and, with every answer
 * of the computer, the transactions whose end this phone does not know. Those are asked about once the computer no
 * longer lists the request as open (PROTOCOL.md 7.19). One it has no answer for is not asked about again by this process.
 */
internal class SxmicTransactionFollower(
    private val session: SxmicSession,
    private val recorder: SxmicTransactionRecorder,
) : SxmicTransactionLog {
    private val unanswerable = mutableSetOf<String>()

    /** Counts the ends of sends: each may leave something to ask about. */
    private val ends = MutableStateFlow(0)

    /** Runs as long as [scope]. */
    fun start(scope: CoroutineScope) {
        scope.launch {
            session.work.metadataSend.collect { send ->
                if (send == null || send is SxmicMetadataSendState.Sending) return@collect
                recorder.sendEnded(send)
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
        if (request.kind != SxmicRequestKind.METADATA) return
        session.state.value.asked(request)?.let { recorder.accepted(it, by) }
    }

    override fun declined(requestId: String) = recorder.declined(requestId)

    private suspend fun onAnswer(state: SxmicSessionState) {
        val computerId = state.pairing?.computerId ?: return
        val open = state.openRequest
        if (open != null && open.kind == SxmicRequestKind.METADATA && open.state in UNANSWERED) {
            state.asked(open)?.let(recorder::received)
        }
        val sending = (session.work.metadataSend.value as? SxmicMetadataSendState.Sending)?.requestId
        for (row in recorder.unsettled(computerId)) {
            if (row.id == open?.id || row.id == sending || row.id in unanswerable) continue
            if (!settle(row.id, state)) return
        }
    }

    /** False when the computer could not be asked: its next answer tries again. */
    private suspend fun settle(id: String, state: SxmicSessionState): Boolean {
        val api = state.pairing?.let { session.apiOf(it.deviceId) } ?: return false
        when (val answer = api.transaction(id)) {
            is SxmicOutcome.Ok -> recorder.settled(answer.value, state.serverAheadMillis)

            is SxmicOutcome.Failed -> {
                if ((answer.failure as? SxmicFailure.Server)?.code != SxmicErrorCode.NOT_FOUND) return false
                unanswerable += id
                recorder.unanswered(id)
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
