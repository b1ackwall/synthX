package com.v1per.synthx.ui.screens.sxmic

import com.v1per.synthx.R
import com.v1per.synthx.data.sxmic.SxmicErrorCode
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicPauseReason
import com.v1per.synthx.data.sxmic.SxmicRequest
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import com.v1per.synthx.data.sxmic.SxmicRequestState
import com.v1per.synthx.data.sxmic.SxmicMetadataLimits
import com.v1per.synthx.data.sxmic.SxmicSyncApi
import com.v1per.synthx.data.sxmic.sync.SxmicJobState
import com.v1per.synthx.data.sxmic.sync.SxmicLink
import com.v1per.synthx.data.sxmic.sync.SxmicHistoryRunState
import com.v1per.synthx.data.sxmic.sync.SxmicHistoryRunner
import com.v1per.synthx.data.sxmic.sync.SxmicMetadataRunner
import com.v1per.synthx.data.sxmic.sync.SxmicMetadataSendState
import com.v1per.synthx.data.sxmic.sync.SxmicSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The sXmic page's part of sync, owned by SxmicViewModel: after every heartbeat answer it applies
 * [SxmicSyncDecision] (pickup and prompt, accepting an always-allowed metadata request, starting the service,
 * reporting a reboot, offering resume, reading a final state), and it carries out the user's answers. Steps run
 * one at a time.
 *
 * A `metadata` request's accept starts its send in the session ([SxmicSession.startMetadataSend]), and a `history`
 * or `history_undo` request's its run ([SxmicSession.startHistoryRun]); the page shows no progress for either (the
 * PC shows it), only a failure.
 */
internal class SxmicSyncController(
    private val session: SxmicSession,
    private val scope: CoroutineScope,
    private val startService: () -> Boolean,
    private val stopService: () -> Unit,
    private val metadataRunner: (SxmicSyncApi) -> SxmicMetadataRunner,
    /** Runs an accepted `history` or `history_undo` request. */
    private val historyRunner: (SxmicSyncApi) -> SxmicHistoryRunner,
    /** The number of songs a `metadata` request would send now; null when the database cannot be read. */
    private val songCount: suspend (SxmicMetadataLimits) -> Int?,
) {
    private val _state = MutableStateFlow(SxmicSyncUiState())
    val state: StateFlow<SxmicSyncUiState> = _state.asStateFlow()

    private val mutex = Mutex()
    private var promptShownFor: String? = null
    private var resumeShownFor: String? = null
    private var runningKind = SxmicRequestKind.TRANSFER
    private var songCountFor: Pair<String, Int?>? = null
    private var metadataFailureShownFor: String? = null
    private var historyFailureShownFor: String? = null

    /** Runs while the page is visible: reacts to heartbeat answers, the service's progress and metadata sends. */
    suspend fun runWhileVisible(): Unit = coroutineScope {
        launch {
            session.jobProgress.collect { progress ->
                if (progress != null) _state.update { it.copy(job = progress.toJobView(runningKind)) }
            }
        }
        launch { session.metadataSend.collect(::onMetadataSend) }
        launch { session.historyRun.collect(::onHistoryRun) }
        // A service that stops changes what the page offers: ask the PC again instead of waiting a whole interval.
        launch { session.serviceRunning.drop(1).filter { !it }.collect { session.pingSoon() } }
        session.state
            .filter { it.link == SxmicLink.CONNECTED }
            .map { it.answers }
            .distinctUntilChanged()
            .collect { mutex.withLock { onAnswer() } }
    }

    private suspend fun onAnswer() {
        val api = session.api() ?: return
        val owed = session.loadJob()?.owedPause
        // A pause the PC has not heard about goes first; the next answer shows the paused request.
        if (owed != null && session.reportOwedPause()) {
            session.pingSoon()
            return
        }
        val stored = session.loadJob()
        val request = session.state.value.openRequest
        val step = SxmicSyncDecision.decide(
            request,
            stored,
            session.serviceRunning.value,
            session.metadataAlwaysAllowed(),
        )
        if (step !is SxmicSyncStep.Prompt && step !is SxmicSyncStep.PickUp) {
            _state.update { it.copy(prompt = null, promptDialogVisible = false) }
        }
        if (step !is SxmicSyncStep.OfferResume && step !is SxmicSyncStep.OfferRestart) {
            _state.update { it.copy(resume = null, resumeDialogVisible = false) }
        }
        apply(step, api, stored)
    }

    private suspend fun apply(step: SxmicSyncStep, api: SxmicSyncApi, stored: SxmicJobState?) {
        when (step) {
            SxmicSyncStep.Idle -> Unit

            is SxmicSyncStep.ReadFinal -> readFinal(api, step.requestId)

            is SxmicSyncStep.PickUp -> when (val picked = api.pickup(step.request.id)) {
                is SxmicOutcome.Ok ->
                    apply(SxmicSyncDecision.afterPickup(picked.value, session.metadataAlwaysAllowed()), api, stored)

                is SxmicOutcome.Failed -> showError(picked.failure)
            }

            is SxmicSyncStep.Prompt -> showPrompt(step.request)

            is SxmicSyncStep.AcceptAtOnce -> {
                _state.update { it.copy(prompt = null, promptDialogVisible = false) }
                acceptRequest(api, step.request.id)
            }

            is SxmicSyncStep.Adopt -> {
                val saved = step.request.job?.let { remember(step.request, it.id, serviceRunning = true) }
                if (saved != null) reportReboot(step.request) else showWaiting(api, step.request)
            }

            is SxmicSyncStep.ReportReboot -> reportReboot(step.request)

            is SxmicSyncStep.OfferRestart -> {
                showWaiting(api, step.request)
                offerResume(SxmicResumeOffer(step.request.id, reason = null, paused = false))
            }

            is SxmicSyncStep.StartService -> {
                showWaiting(api, step.request)
                start(step.request.kind)
            }

            is SxmicSyncStep.Running -> runningKind = step.request.kind

            is SxmicSyncStep.Waiting, is SxmicSyncStep.PausedOnPc, is SxmicSyncStep.PausedOther ->
                showWaiting(api, requestOf(step))

            is SxmicSyncStep.OfferResume -> {
                showWaiting(api, step.request)
                val paused = step.request.state == SxmicRequestState.PAUSED && stored?.owedPause == null
                offerResume(SxmicResumeOffer(step.request.id, step.reason, paused))
            }
        }
    }

    private fun requestOf(step: SxmicSyncStep): SxmicRequest = when (step) {
        is SxmicSyncStep.Waiting -> step.request
        is SxmicSyncStep.PausedOnPc -> step.request
        is SxmicSyncStep.PausedOther -> step.request
        else -> error("No request in $step")
    }

    /** The job's counts from the PC (the service is not running here, so nobody else asks). */
    private suspend fun showWaiting(api: SxmicSyncApi, request: SxmicRequest) {
        val jobId = request.job?.id
        val view = when (val job = jobId?.let { api.job(it) }) {
            is SxmicOutcome.Ok -> job.value.toJobView(request.kind).copy(reason = request.reason)
            else -> request.toJobView()
        }
        _state.update { it.copy(job = view) }
    }

    private suspend fun readFinal(api: SxmicSyncApi, requestId: String) {
        when (val answer = api.request(requestId)) {
            is SxmicOutcome.Ok -> {
                session.clearJob()
                _state.update { it.copy(job = answer.value.toJobView()) }
                session.pingSoon()
            }

            is SxmicOutcome.Failed -> {
                val failure = answer.failure
                if (failure is SxmicFailure.Server && failure.code == SxmicErrorCode.NOT_FOUND) {
                    session.clearJob()
                    session.pingSoon()
                }
            }
        }
    }

    private suspend fun reportReboot(request: SxmicRequest) {
        session.updateJob {
            it.copy(serviceRunning = false, lastPause = SxmicPauseReason.REBOOT.wire, pauseReported = false)
        }
        session.reportOwedPause()
        _state.update { it.copy(job = request.toJobView()) }
        session.pingSoon()
    }

    private suspend fun showPrompt(request: SxmicRequest) {
        val first = promptShownFor != request.id
        promptShownFor = request.id
        val ownSongs = if (request.kind == SxmicRequestKind.METADATA) songCountOf(request) else null
        _state.update {
            it.copy(
                prompt = request.toPrompt(ownSongs),
                promptDialogVisible = it.promptDialogVisible || first,
                // A new request starts with the box unticked.
                alwaysAllow = if (first) false else it.alwaysAllow,
                job = null,
            )
        }
    }

    /** The phone's own song count for a `metadata` prompt, read once per request. */
    private suspend fun songCountOf(request: SxmicRequest): Int? {
        songCountFor?.takeIf { it.first == request.id }?.let { return it.second }
        val count = songCount(request.metadataLimits ?: SxmicMetadataLimits.DEFAULT)
        songCountFor = request.id to count
        return count
    }

    /** A failed send is the one thing the page shows of it; the user asks again on the PC. */
    private fun onMetadataSend(send: SxmicMetadataSendState?) {
        if (send !is SxmicMetadataSendState.Failed || metadataFailureShownFor == send.requestId) return
        metadataFailureShownFor = send.requestId
        _state.update { it.copy(error = R.string.sxmic_metadata_failed) }
    }

    /** Like a metadata send, a delivery of plays shows on this page only when it fails; the PC shows its receipt. */
    private fun onHistoryRun(run: SxmicHistoryRunState?) {
        if (run !is SxmicHistoryRunState.Failed || historyFailureShownFor == run.requestId) return
        historyFailureShownFor = run.requestId
        _state.update { it.copy(error = R.string.sxmic_history_failed) }
    }

    private fun offerResume(offer: SxmicResumeOffer) {
        val first = resumeShownFor != offer.requestId
        resumeShownFor = offer.requestId
        _state.update { it.copy(resume = offer, resumeDialogVisible = it.resumeDialogVisible || first) }
    }

    private suspend fun remember(request: SxmicRequest, jobId: String, serviceRunning: Boolean): SxmicJobState? {
        val deviceId = session.load()?.deviceId ?: return null
        val state = SxmicJobState(
            deviceId = deviceId,
            requestId = request.id,
            jobId = jobId,
            kind = request.kind.wire,
            mode = request.mode?.wire,
            songs = request.songs,
            bytes = request.bytes,
            vectors = request.vectors,
            serviceRunning = serviceRunning,
        )
        return try {
            session.saveJob(state)
            state
        } catch (_: java.io.IOException) {
            null
        }
    }

    private fun start(kind: SxmicRequestKind) {
        runningKind = kind
        if (!startService()) _state.update { it.copy(error = R.string.sxmic_sync_error_service) }
    }

    /** Accepts; with "Always allow for this PC" ticked on a metadata prompt, the choice is stored first. */
    fun accept() = answer { api, prompt ->
        if (prompt.kind == SxmicRequestKind.METADATA && _state.value.alwaysAllow && !session.allowMetadataAlways()) {
            _state.update { it.copy(error = R.string.sxmic_sync_error_save) }
        }
        acceptRequest(api, prompt.requestId)
    }

    private suspend fun acceptRequest(api: SxmicSyncApi, requestId: String) {
        when (val accepted = api.accept(requestId)) {
            is SxmicOutcome.Failed -> showError(accepted.failure)

            is SxmicOutcome.Ok -> {
                val request = accepted.value
                _state.update { it.copy(prompt = null, promptDialogVisible = false) }
                val jobId = request.job?.id
                if (request.kind == SxmicRequestKind.METADATA) {
                    // The accepted request carries the limits; the send outlives the page.
                    session.startMetadataSend(request.id) { metadataRunner(api).run(request) }
                } else if (request.kind.isHistory) {
                    // The accepted request carries the delivery's parameters; the run outlives the page.
                    session.startHistoryRun(request.id) { historyRunner(api).run(request) }
                } else if (jobId != null && remember(request, jobId, serviceRunning = false) != null) {
                    _state.update { it.copy(job = request.toJobView()) }
                    start(request.kind)
                } else if (jobId != null) {
                    _state.update { it.copy(error = R.string.sxmic_sync_error_save) }
                }
            }
        }
    }

    fun decline() = answer { api, prompt ->
        when (val declined = api.decline(prompt.requestId)) {
            is SxmicOutcome.Ok -> _state.update { it.copy(prompt = null, promptDialogVisible = false) }
            is SxmicOutcome.Failed -> showError(declined.failure)
        }
    }

    private fun answer(block: suspend (SxmicSyncApi, SxmicTransferPrompt) -> Unit) {
        val prompt = _state.value.prompt ?: return
        if (_state.value.busy) return
        _state.update { it.copy(busy = true, error = null, promptDialogVisible = false) }
        scope.launch {
            try {
                mutex.withLock { session.api()?.let { block(it, prompt) } }
            } finally {
                _state.update { it.copy(busy = false) }
                session.pingSoon()
            }
        }
    }

    fun resume() {
        val offer = _state.value.resume ?: return
        if (_state.value.busy) return
        _state.update { it.copy(busy = true, error = null, resumeDialogVisible = false) }
        scope.launch {
            try {
                mutex.withLock { resumeLocked(offer) }
            } finally {
                _state.update { it.copy(busy = false) }
                session.pingSoon()
            }
        }
    }

    private suspend fun resumeLocked(offer: SxmicResumeOffer) {
        val api = session.api() ?: return
        if (offer.paused) {
            val resumed = api.resume(offer.requestId)
            if (resumed is SxmicOutcome.Failed) return showError(resumed.failure)
        }
        // A pause still owed is dropped: the job goes on instead.
        val job = session.updateJob { it.copy(stoppedOnError = false, pauseReported = true) }
        _state.update { it.copy(resume = null) }
        start(job?.kind?.let(SxmicRequestKind::fromWire) ?: SxmicRequestKind.TRANSFER)
    }

    fun stop() = stopService()

    fun dismissPrompt() = _state.update { it.copy(promptDialogVisible = false) }

    fun setAlwaysAllow(checked: Boolean) = _state.update { it.copy(alwaysAllow = checked) }

    fun reopenPrompt() = _state.update { it.copy(promptDialogVisible = it.prompt != null) }

    fun dismissResume() = _state.update { it.copy(resumeDialogVisible = false) }

    fun reopenResume() = _state.update { it.copy(resumeDialogVisible = it.resume != null) }

    private fun showError(failure: SxmicFailure) {
        _state.update { it.copy(error = SxmicErrorText.forFailure(failure)) }
    }
}
