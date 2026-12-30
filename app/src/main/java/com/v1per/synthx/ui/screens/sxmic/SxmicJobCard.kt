package com.v1per.synthx.ui.screens.sxmic

import com.v1per.synthx.data.sxmic.SxmicErrorCode
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicRequest
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import com.v1per.synthx.data.sxmic.SxmicSyncApi
import com.v1per.synthx.data.sxmic.sync.SxmicJobProgress
import com.v1per.synthx.data.sxmic.sync.SxmicJobState
import com.v1per.synthx.data.sxmic.sync.SxmicSession
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * What the page says of the transfer ([SxmicSyncUiState.job]): from the running service, from what this phone stored,
 * or from its computer, and how it ended.
 */
internal class SxmicJobCard(private val session: SxmicSession, private val state: MutableStateFlow<SxmicSyncUiState>) {
    /** The kind of the transfer the service runs; its progress does not say it. */
    var runningKind = SxmicRequestKind.TRANSFER

    /** The request the user cancelled here; until the page is entered again its computer's reminders are ignored. */
    @Volatile var cancelled: String? = null

    /** A transfer that ended unseen, cancelled on the PC perhaps: the next answer's turn reads how. */
    private var endedUnseen: String? = null

    /** The stored job is shown from what this phone knows until its computer says more. */
    fun showStored(job: SxmicJobState?) {
        val known = job?.toJobView(serviceRunning = session.serviceRunning.value)
        state.update { it.copy(stored = job != null, job = it.job ?: known) }
    }

    /** The service ended, perhaps with no computer to say what follows: the section must not still say it runs. */
    fun showStopped() {
        val job = state.value.job ?: return
        val stored = session.storedJob.current.value?.toJobView(serviceRunning = false)
            ?.takeIf { it.requestId == job.requestId }
        val unseen = stored == null && job.running && job.state.isOpen
        if (unseen) endedUnseen = job.requestId
        val known = if (stored == null) job else job.copy(state = stored.state, reason = stored.reason)
        state.update { it.copy(job = known.copy(running = false, reconnecting = false).takeUnless { unseen }) }
    }

    fun show(job: SxmicJobView) {
        if (job.requestId != cancelled) state.update { it.copy(job = job) }
    }

    fun showProgress(progress: SxmicJobProgress) = show(progress.toJobView(runningKind))

    /** The job's counts from the PC (the service is not running here, so nobody else asks). */
    suspend fun showWaiting(api: SxmicSyncApi, request: SxmicRequest) {
        val jobId = request.job?.id
        val view = when (val job = jobId?.let { api.job(it) }) {
            is SxmicOutcome.Ok -> job.value.toJobView(request.kind).copy(reason = request.reason)
            else -> request.toJobView()
        }
        show(view)
    }

    /** Reads how a transfer ended that did so while nobody looked, if one did. */
    suspend fun readUnseenEnd(api: SxmicSyncApi) {
        endedUnseen?.let { readFinal(api, it) }
        endedUnseen = null
    }

    suspend fun readFinal(api: SxmicSyncApi, requestId: String) {
        when (val answer = api.request(requestId)) {
            is SxmicOutcome.Ok -> {
                // Not final: the answer that no longer named it was an old one.
                if (answer.value.state.isOpen) return
                session.storedJob.clear()
                state.update { it.copy(job = answer.value.toJobView()) }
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
}
