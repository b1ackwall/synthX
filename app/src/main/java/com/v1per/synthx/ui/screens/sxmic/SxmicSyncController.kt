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
 * one at a time. [cancel] alone waits for nothing: it works while the computer does not answer.
 *
 * Everything here belongs to the session's current computer and starts afresh when that changes.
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
    /** Ends the service and forgets its job. */
    private val cancelService: () -> Unit,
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

    /** This phone's ID with the current computer, as the running step uses it. */
    private var deviceId: String? = null

    /** The computer [state] is about. */
    private var shownDevice: String? = null

    /** The request behind the resume offer. */
    private var offered: SxmicRequest? = null

    /** The request the user cancelled here; until the page is entered again its computer's reminders are ignored. */
    @Volatile private var cancelled: String? = null

    /** Runs while the page is visible: reacts to heartbeat answers, the service's progress and metadata sends. */
    suspend fun runWhileVisible(): Unit = coroutineScope {
        launch {
            session.jobProgress.collect { progress ->
                if (progress != null) showJob(progress.toJobView(runningKind))
            }
        }
        launch { session.metadataSend.collect(::onMetadataSend) }
        launch { session.historyRun.collect(::onHistoryRun) }
        // A service that stops changes what the page offers: ask the PC again instead of waiting a whole interval.
        launch {
            session.serviceRunning.drop(1).filter { !it }.collect {
                showStopped()
                session.pingSoon()
                // A pause is offered for resuming now: the PC may hold the next heartbeat, having nothing new to say.
                val paused = session.storedJob.current.value?.lastPause != null
                if (paused && session.state.value.link == SxmicLink.CONNECTED) mutex.withLock { onAnswer() }
            }
        }
        launch { session.storedJob.current.collect(::onStoredJob) }
        launch {
            session.state.map { it.pairing?.deviceId }.distinctUntilChanged().collect {
                mutex.withLock { followComputer() }
            }
        }
        session.state
            .filter { it.link == SxmicLink.CONNECTED }
            .map { it.answers }
            .distinctUntilChanged()
            .collect { mutex.withLock { onAnswer() } }
    }

    /** Once another computer is current, nothing shown, asked or cancelled for the last one is left. */
    private fun followComputer() {
        deviceId = session.state.value.pairing?.deviceId
        if (deviceId == shownDevice) return
        shownDevice = deviceId
        promptShownFor = null
        resumeShownFor = null
        offered = null
        cancelled = null
        _state.value = SxmicSyncUiState(job = session.jobProgress.value?.toJobView(runningKind))
        onStoredJob(session.storedJob.current.value)
    }

    /** The stored job is shown from what this phone knows until its computer says more. */
    private fun onStoredJob(job: SxmicJobState?) {
        val known = job?.toJobView(serviceRunning = session.serviceRunning.value)
        _state.update { it.copy(stored = job != null, job = it.job ?: known) }
    }

    /** The service ended, perhaps with no computer to say what follows: the section must not still say it runs. */
    private fun showStopped() {
        val stored = session.storedJob.current.value?.toJobView(serviceRunning = false)
        _state.update {
            val job = it.job ?: return@update it
            it.copy(
                job = if (stored?.requestId == job.requestId) {
                    job.copy(state = stored.state, reason = stored.reason, running = false, reconnecting = false)
                } else {
                    job.copy(running = false, reconnecting = false)
                },
            )
        }
    }

    private fun showJob(job: SxmicJobView) {
        if (job.requestId != cancelled) _state.update { it.copy(job = job) }
    }

    private suspend fun onAnswer() {
        followComputer()
        val api = session.api() ?: return
        // A pause the PC has not heard about goes first.
        if (session.loadJob()?.owedPause != null) session.reportOwedPause()
        val stored = session.loadJob()
        val answered = session.state.value.openRequest
        val request = if (isOutdated(answered, stored)) {
            (api.request(checkNotNull(answered).id) as? SxmicOutcome.Ok)?.value ?: return
        } else {
            answered
        }
        if (request != null && request.id == cancelled) return keepCancelled(api, request)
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

    /**
     * True when the PC took this phone's pause but the answer still says the job runs: it was sent before the pause.
     * Taken as it is, it would start the service again right after the user stopped it.
     */
    private fun isOutdated(answered: SxmicRequest?, stored: SxmicJobState?): Boolean =
        answered != null && stored?.requestId == answered.id && stored.lastPause != null && stored.pauseReported &&
            !session.serviceRunning.value &&
            (answered.state == SxmicRequestState.ACCEPTED || answered.state == SxmicRequestState.IN_PROGRESS)

    /** A computer that missed the cancel still counts on this phone: it is told that the user stopped. */
    private suspend fun keepCancelled(api: SxmicSyncApi, request: SxmicRequest) {
        if (request.state == SxmicRequestState.ACCEPTED || request.state == SxmicRequestState.IN_PROGRESS) {
            api.pause(request.id, SxmicPauseReason.USER_STOP)
        }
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
                offerResume(step.request, reason = null, paused = false)
            }

            is SxmicSyncStep.StartService -> {
                showWaiting(api, step.request)
                if (session.storedJob.current.value != null) start(step.request.kind)
            }

            is SxmicSyncStep.Running -> runningKind = step.request.kind

            is SxmicSyncStep.Waiting, is SxmicSyncStep.PausedOnPc, is SxmicSyncStep.PausedOther ->
                showWaiting(api, requestOf(step))

            is SxmicSyncStep.OfferResume -> {
                showWaiting(api, step.request)
                val paused = step.request.state == SxmicRequestState.PAUSED && stored?.owedPause == null
                offerResume(step.request, step.reason, paused)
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
        showJob(view)
    }

    private suspend fun readFinal(api: SxmicSyncApi, requestId: String) {
        when (val answer = api.request(requestId)) {
            is SxmicOutcome.Ok -> {
                session.storedJob.clear()
                _state.update { it.copy(job = answer.value.toJobView()) }
                session.pingSoon()
            }

            is SxmicOutcome.Failed -> {
                val failure = answer.failure
                if (failure is SxmicFailure.Server && failure.code == SxmicErrorCode.NOT_FOUND) {
                    session.storedJob.clear()
                    session.pingSoon()
                }
            }
        }
    }

    private suspend fun reportReboot(request: SxmicRequest) {
        session.storedJob.update {
            it.copy(serviceRunning = false, lastPause = SxmicPauseReason.REBOOT.wire, pauseReported = false)
        }
        showJob(request.toJobView())
        // Once the PC has the pause, its request says so and resuming is offered.
        if (session.reportOwedPause()) onAnswer() else session.pingSoon()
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
                cancelled = false,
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

    private fun offerResume(request: SxmicRequest, reason: SxmicPauseReason?, paused: Boolean) {
        if (request.id == cancelled) return
        val offer = SxmicResumeOffer(request.id, reason, paused)
        val first = resumeShownFor != request.id
        resumeShownFor = request.id
        offered = request
        _state.update { it.copy(resume = offer, resumeDialogVisible = it.resumeDialogVisible || first) }
    }

    private suspend fun remember(request: SxmicRequest, jobId: String, serviceRunning: Boolean): SxmicJobState? {
        val device = deviceId?.takeIf { request.id != cancelled } ?: return null
        val state = SxmicJobState(
            deviceId = device,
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
            session.storedJob.save(state)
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

    private suspend fun acceptRequest(api: SxmicSyncApi, requestId: String): Unit = session.whileAnswering {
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
                    showJob(request.toJobView())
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
                mutex.withLock {
                    followComputer()
                    session.api()?.let { block(it, prompt) }
                }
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
                mutex.withLock { session.whileAnswering { resumeLocked(offer) } }
            } finally {
                _state.update { it.copy(busy = false) }
                session.pingSoon()
            }
        }
    }

    private suspend fun resumeLocked(offer: SxmicResumeOffer) {
        followComputer()
        val api = session.api() ?: return
        if (offer.paused) {
            val resumed = api.resume(offer.requestId)
            if (resumed is SxmicOutcome.Failed) return showError(resumed.failure)
        }
        // A pause still owed is dropped: the job goes on instead.
        val job = session.storedJob.update {
            it.copy(stoppedOnError = false, lastPause = null, pauseReported = true)
        } ?: offered?.takeIf { it.id == offer.requestId }?.let { request ->
            // Cancelled here earlier, or left by another install: this phone holds it again from now on.
            request.job?.let { remember(request, it.id, serviceRunning = false) }
        }
        _state.update { it.copy(resume = null) }
        start(job?.kind?.let(SxmicRequestKind::fromWire) ?: SxmicRequestKind.TRANSFER)
    }

    fun stop() = stopService()

    /**
     * Forgets the transfer on this phone at once. Its computer hears of it when it can be reached; if it offers the
     * transfer again on a later visit, the user can resume or cancel it there and then.
     */
    fun cancel() {
        val requestId = session.storedJob.current.value?.requestId ?: _state.value.resume?.requestId ?: return
        cancelled = requestId
        offered = null
        _state.update {
            it.copy(job = null, resume = null, resumeDialogVisible = false, error = null, cancelled = true)
        }
        if (session.serviceRunning.value) cancelService()
        scope.launch { session.cancelJob() }
    }

    fun dismissPrompt() = _state.update { it.copy(promptDialogVisible = false) }

    fun setAlwaysAllow(checked: Boolean) = _state.update { it.copy(alwaysAllow = checked) }

    fun reopenPrompt() = _state.update { it.copy(promptDialogVisible = it.prompt != null) }

    fun dismissResume() = _state.update { it.copy(resumeDialogVisible = false) }

    fun reopenResume() = _state.update { it.copy(resumeDialogVisible = it.resume != null) }

    private fun showError(failure: SxmicFailure) {
        _state.update { it.copy(error = SxmicErrorText.forFailure(failure)) }
    }
}
