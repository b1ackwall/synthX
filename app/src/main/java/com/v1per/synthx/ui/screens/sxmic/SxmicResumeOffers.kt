package com.v1per.synthx.ui.screens.sxmic

import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicPauseReason
import com.v1per.synthx.data.sxmic.SxmicRequest
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import com.v1per.synthx.data.sxmic.sync.SxmicSession
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/** "Resume transfer?": offers it once per visit to the page, and carries out the answer. */
internal class SxmicResumeOffers(
    private val session: SxmicSession,
    private val state: MutableStateFlow<SxmicSyncUiState>,
    private val card: SxmicJobCard,
    private val starter: SxmicJobStarter,
) {
    private var shownFor: String? = null

    /** The request behind the offer. */
    private var offered: SxmicRequest? = null

    /** The page is entered: an offer is shown again, at once only when the computer is there to take it. */
    fun pageEntered(connected: Boolean) {
        val offer = state.value.resume?.takeIf { connected }
        shownFor = offer?.requestId
        state.update { it.copy(resumeDialogVisible = offer != null) }
    }

    fun forget() {
        shownFor = null
        offered = null
    }

    fun forgetRequest() {
        offered = null
    }

    fun offer(request: SxmicRequest, reason: SxmicPauseReason?, paused: Boolean) {
        if (card.isCancelled(request.id)) return
        val offer = SxmicResumeOffer(request.id, reason, paused)
        val first = shownFor != request.id
        shownFor = request.id
        offered = request
        state.update { it.copy(resume = offer, resumeDialogVisible = it.resumeDialogVisible || first) }
    }

    /** False when the PC, which knows this phone as [deviceId], did not take the resume. */
    suspend fun resume(offer: SxmicResumeOffer, deviceId: String?): Boolean {
        val api = session.api() ?: return false
        if (offer.paused) {
            val resumed = api.resume(offer.requestId)
            if (resumed is SxmicOutcome.Failed) {
                state.update { it.copy(error = SxmicErrorText.forFailure(resumed.failure)) }
                return false
            }
        }
        // A pause still owed is dropped: the job goes on instead.
        val job = session.storedJob.update {
            it.copy(stoppedOnError = false, lastPause = null, pauseReported = true)
        } ?: offered?.takeIf { it.id == offer.requestId }?.let { request ->
            // Cancelled here earlier, or left by another install: this phone holds it again from now on.
            request.job?.let { starter.remember(request, it.id, deviceId, serviceRunning = false) }
        }
        state.update { it.copy(resume = null) }
        starter.start(job?.kind?.let(SxmicRequestKind::fromWire) ?: SxmicRequestKind.TRANSFER)
        return true
    }
}
