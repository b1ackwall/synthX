package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.sxmic.SxmicRequestKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** One accepted request without a stored job. [deviceId] is this phone's ID with the computer that asked. */
data class SxmicWork(val requestId: String, val kind: SxmicRequestKind, val deviceId: String?)

/**
 * The accepted library sends, deliveries of plays and undos. Each runs in the process scope ([scope]), at most once per
 * request and process, so neither leaving the page nor the service's end cuts one in half; SxmicSyncService stays in the
 * foreground while [running] holds any, which keeps Android from freezing them. None can be resumed: one that stops is
 * asked for again on the PC. What became of a stopped delivery or undo is kept in [SxmicPlayResults].
 */
class SxmicAcceptedWork internal constructor(private val scope: CoroutineScope) {
    private val monitor = Any()
    private var metadataJob: Job? = null
    private var historyJob: Job? = null

    private val _running = MutableStateFlow<List<SxmicWork>>(emptyList())

    /** What runs now. Something leaves the list once its end can be read ([ending]). */
    val running: StateFlow<List<SxmicWork>> = _running.asStateFlow()

    private val _metadataSend = MutableStateFlow<SxmicMetadataSendState?>(null)

    /** The latest library information send of this process, running or finished. Counts only. */
    val metadataSend: StateFlow<SxmicMetadataSendState?> = _metadataSend.asStateFlow()

    private val _historyRun = MutableStateFlow<SxmicHistoryRunState?>(null)

    /** The latest delivery of plays or undo of this process, running or finished. Counts only. */
    val historyRun: StateFlow<SxmicHistoryRunState?> = _historyRun.asStateFlow()

    /**
     * Sends the library information of the accepted `metadata` request [requestId]. False when a send runs, or this
     * request was already sent (a resend is the user's to ask for on the PC).
     */
    fun startMetadataSend(
        requestId: String,
        deviceId: String? = null,
        send: suspend () -> SxmicMetadataSendState,
    ): Boolean = synchronized(monitor) {
        if (metadataJob?.isActive == true || _metadataSend.value?.requestId == requestId) return false
        _metadataSend.value = SxmicMetadataSendState.Sending(requestId)
        val work = SxmicWork(requestId, SxmicRequestKind.METADATA, deviceId)
        metadataJob = start(work, metadataJob, _metadataSend, send)
        true
    }

    /** Runs the accepted `history` or `history_undo` request [requestId], like [startMetadataSend]. */
    fun startHistoryRun(
        requestId: String,
        kind: SxmicRequestKind = SxmicRequestKind.HISTORY,
        deviceId: String? = null,
        run: suspend () -> SxmicHistoryRunState,
    ): Boolean = synchronized(monitor) {
        if (historyJob?.isActive == true || _historyRun.value?.requestId == requestId) return false
        _historyRun.value = SxmicHistoryRunState.Running(requestId)
        historyJob = start(SxmicWork(requestId, kind, deviceId), historyJob, _historyRun, run)
        true
    }

    /**
     * Android's time limit: everything running is cancelled and says so. A delivery of plays or an undo is one database
     * transaction, so it is written whole or not at all.
     */
    fun stopAtLimit(): Unit = synchronized(monitor) {
        for (work in _running.value) {
            if (work.kind == SxmicRequestKind.METADATA) {
                _metadataSend.value = SxmicMetadataSendState.TimeLimit(work.requestId)
                metadataJob?.cancel()
            } else {
                _historyRun.value = SxmicHistoryRunState.TimeLimit(work.requestId)
                historyJob?.cancel()
            }
        }
        _running.value = emptyList()
    }

    /** How [work] ended, or null while it runs or when a later one took its place. */
    fun ending(work: SxmicWork): SxmicEnding? {
        val send = _metadataSend.value?.takeIf { it.requestId == work.requestId }
        val run = _historyRun.value?.takeIf { it.requestId == work.requestId }
        return if (work.kind == SxmicRequestKind.METADATA) send?.ending() else run?.ending()
    }

    private fun <S> start(work: SxmicWork, last: Job?, state: MutableStateFlow<S?>, run: suspend () -> S): Job {
        _running.update { it + work }
        return scope.launch {
            // One stopped by the time limit may still be undoing its transaction.
            last?.join()
            val end = run()
            synchronized(monitor) {
                if (work in _running.value) {
                    state.value = end
                    _running.update { it - work }
                }
            }
        }
    }
}

private fun SxmicMetadataSendState.ending(): SxmicEnding? = when (this) {
    is SxmicMetadataSendState.Sending -> null
    is SxmicMetadataSendState.Done -> SxmicEnding.FINISHED
    is SxmicMetadataSendState.Failed -> SxmicEnding.FAILED
    is SxmicMetadataSendState.Closed -> SxmicEnding.CLOSED
    is SxmicMetadataSendState.TimeLimit -> SxmicEnding.TIME_LIMIT
}

private fun SxmicHistoryRunState.ending(): SxmicEnding? = when (this) {
    is SxmicHistoryRunState.Running -> null
    is SxmicHistoryRunState.Added, is SxmicHistoryRunState.Removed -> SxmicEnding.FINISHED
    is SxmicHistoryRunState.Failed, is SxmicHistoryRunState.Unknown -> SxmicEnding.FAILED
    is SxmicHistoryRunState.Closed -> SxmicEnding.CLOSED
    is SxmicHistoryRunState.TimeLimit -> SxmicEnding.TIME_LIMIT
}
