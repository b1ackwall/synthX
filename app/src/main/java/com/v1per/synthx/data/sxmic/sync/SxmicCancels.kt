package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.sxmic.SxmicErrorCode
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicPauseReason
import com.v1per.synthx.data.sxmic.SxmicRequest
import com.v1per.synthx.data.sxmic.SxmicSyncApi
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException

/** What a computer made of a cancel. */
sealed interface SxmicCancelAnswer {
    val cancel: SxmicWaitingCancel

    /** The job is over as [request] says: cancelled, or as it had ended before. [row] is its recorded transaction. */
    data class Ended(
        override val cancel: SxmicWaitingCancel,
        val request: SxmicRequest,
        val row: SxmicTransactionEntity?,
    ) : SxmicCancelAnswer

    /** An older sXmic, which cannot be told: to it the user stopped the job. */
    data class OnlyPaused(override val cancel: SxmicWaitingCancel) : SxmicCancelAnswer

    /** The computer does not have the job. */
    data class Unknown(override val cancel: SxmicWaitingCancel) : SxmicCancelAnswer
}

/**
 * The jobs cancelled on this phone (PROTOCOL.md 10.17). A cancel counts here at once and waits, also through a restart
 * of synthX, until its computer has answered it: [tell] is the first thing said to a computer that connects. Several
 * computers can each have some waiting. Telling one twice is harmless.
 */
class SxmicCancels internal constructor(
    private val store: SxmicCancelStore,
    private val io: CoroutineDispatcher,
    private val apiOf: (deviceId: String) -> SxmicSyncApi?,
    private val record: SxmicCancelRecord,
) {
    private val _waiting = MutableStateFlow<List<SxmicWaitingCancel>>(emptyList())

    /** Cancelled here, not answered yet; empty before [load]. */
    val waiting: StateFlow<List<SxmicWaitingCancel>> = _waiting.asStateFlow()

    private val _answer = MutableStateFlow<SxmicCancelAnswer?>(null)

    /** The last answer, until [consume]. */
    val answer: StateFlow<SxmicCancelAnswer?> = _answer.asStateFlow()

    /** Answered as over in this process: an older answer of the computer may still list them as open. */
    private val over = MutableStateFlow<Set<String>>(emptySet())
    private val changes = Mutex()
    private val telling = Mutex()

    /** Reads what an earlier process left, without the cancels [keep] refuses. */
    suspend fun load(keep: (SxmicWaitingCancel) -> Boolean) = change { (store.load() + it).distinct().filter(keep) }

    suspend fun add(cancel: SxmicWaitingCancel) = change { if (cancel in it) it else it + cancel }

    /** The pairing that knows this phone as [deviceId] is gone, and its jobs with it. */
    suspend fun forget(deviceId: String) = change { all -> all.filter { it.deviceId != deviceId } }

    fun isWaitingFor(deviceId: String?): Boolean = waiting.value.any { it.deviceId == deviceId }

    /** The user cancelled [requestId] here: nothing may go on with it or offer it. */
    fun isCancelled(requestId: String): Boolean =
        requestId in over.value || waiting.value.any { it.requestId == requestId }

    fun consume(answer: SxmicCancelAnswer) = _answer.update { if (it == answer) null else it }

    /**
     * Tells the computer that knows this phone as [deviceId] about every cancel it has not answered. Returns why it
     * could not be told; what it has not answered goes on waiting.
     */
    suspend fun tell(deviceId: String): SxmicFailure? = telling.withLock {
        for (cancel in waiting.value.filter { it.deviceId == deviceId }) {
            val api = apiOf(deviceId) ?: return@withLock null
            when (val said = say(api, cancel)) {
                is SxmicOutcome.Failed -> return@withLock said.failure
                is SxmicOutcome.Ok -> settle(cancel, said.value)
            }
        }
        null
    }

    private suspend fun settle(cancel: SxmicWaitingCancel, said: SxmicCancelAnswer) = withContext(NonCancellable) {
        if (said is SxmicCancelAnswer.Ended) over.update { it + cancel.requestId }
        _answer.value = said
        change { it - cancel }
    }

    private suspend fun say(api: SxmicSyncApi, cancel: SxmicWaitingCancel): SxmicOutcome<SxmicCancelAnswer> {
        val answer = api.cancel(cancel.requestId)
        if (!answer.hasNoRecord()) return ended(api, cancel, answer)
        // The job is unknown there, or the computer runs an older sXmic without this call.
        val request = api.request(cancel.requestId)
        return when {
            request.hasNoRecord() -> SxmicOutcome.Ok(SxmicCancelAnswer.Unknown(cancel))
            request is SxmicOutcome.Ok && request.value.state.isOpen -> pause(api, cancel)
            else -> ended(api, cancel, request)
        }
    }

    private suspend fun ended(
        api: SxmicSyncApi,
        cancel: SxmicWaitingCancel,
        answer: SxmicOutcome<SxmicRequest>,
    ): SxmicOutcome<SxmicCancelAnswer> = when (answer) {
        is SxmicOutcome.Failed -> answer

        is SxmicOutcome.Ok -> if (answer.value.state.isOpen) {
            SxmicOutcome.Failed(SxmicFailure.MalformedResponse)
        } else {
            SxmicOutcome.Ok(SxmicCancelAnswer.Ended(cancel, answer.value, record.result(cancel.requestId, api)))
        }
    }

    /** To an older sXmic the job is one that the user stopped. */
    private suspend fun pause(api: SxmicSyncApi, cancel: SxmicWaitingCancel): SxmicOutcome<SxmicCancelAnswer> {
        val paused = api.pause(cancel.requestId, SxmicPauseReason.USER_STOP)
        // Refused: it is paused already, or ended this moment.
        val refused = paused is SxmicOutcome.Failed && paused.failure.let {
            it is SxmicFailure.Server &&
                (it.code == SxmicErrorCode.REQUEST_PAUSED || it.code == SxmicErrorCode.REQUEST_CLOSED)
        }
        if (paused is SxmicOutcome.Failed && !refused) return paused
        record.onlyPaused(cancel.requestId)
        return SxmicOutcome.Ok(SxmicCancelAnswer.OnlyPaused(cancel))
    }

    /** One that cannot be written still counts for as long as synthX runs. */
    private suspend fun change(edit: (List<SxmicWaitingCancel>) -> List<SxmicWaitingCancel>) = changes.withLock {
        val before = waiting.value
        withContext(io) {
            val after = edit(before)
            _waiting.value = after
            try {
                if (after != before) store.save(after)
            } catch (_: IOException) {
                // Said as [change] says.
            }
        }
    }
}

/** What [SxmicCancels] asks of the record of transactions. */
internal interface SxmicCancelRecord {
    /** Records how the job ended, as [api] says; null when that is not known or not recorded. */
    suspend fun result(requestId: String, api: SxmicSyncApi): SxmicTransactionEntity?

    fun onlyPaused(requestId: String)
}
