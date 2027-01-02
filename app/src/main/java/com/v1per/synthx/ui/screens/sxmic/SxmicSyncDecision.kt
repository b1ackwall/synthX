package com.v1per.synthx.ui.screens.sxmic

import com.v1per.synthx.data.sxmic.SxmicPauseReason
import com.v1per.synthx.data.sxmic.SxmicRequest
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import com.v1per.synthx.data.sxmic.SxmicRequestState
import com.v1per.synthx.data.sxmic.sync.SxmicJobState

/** What synthX does, on any page, after a heartbeat answer (PROTOCOL.md 10.1 to 10.4). */
internal sealed interface SxmicSyncStep {
    /** Nothing open and nothing stored. */
    data object Idle : SxmicSyncStep

    /** A stored job whose request is no longer open: read its final state, show it, forget the job. */
    data class ReadFinal(val requestId: String) : SxmicSyncStep

    data class PickUp(val request: SxmicRequest) : SxmicSyncStep

    /** The Accept / Decline prompt. */
    data class Prompt(val request: SxmicRequest) : SxmicSyncStep

    /** A picked-up `metadata` request from a PC the user chose "Always allow for this PC" for: accept, no prompt. */
    data class AcceptAtOnce(val request: SxmicRequest) : SxmicSyncStep

    /** Accepted or running on the PC, but this phone has no job stored: store it, then handle it as a reboot. */
    data class Adopt(val request: SxmicRequest) : SxmicSyncStep

    /** The service was running when the process ended (reboot, force stop, crash, restore): pause `reboot`. */
    data class ReportReboot(val request: SxmicRequest) : SxmicSyncStep

    /** The service stopped after repeated failures: offer to start it again (no resume call). */
    data class OfferRestart(val request: SxmicRequest) : SxmicSyncStep

    /** The job has phone work (upload, pull, reconcile) and no service runs: start it. */
    data class StartService(val request: SxmicRequest) : SxmicSyncStep

    /** The service runs in this process: show its progress. */
    data class Running(val request: SxmicRequest) : SxmicSyncStep

    /** Nothing to do or to offer here: the page shows what the PC says of [request]. */
    sealed interface Shown : SxmicSyncStep {
        val request: SxmicRequest
    }

    /** Accepted or running with nothing for the phone to do now (queued, computing): show the phase. */
    data class Waiting(override val request: SxmicRequest) : Shown

    /**
     * Paused for a phone reason, or stopped with a pause still owed to the PC (then the request is not paused yet
     * and resuming needs no `resume` call): "Resume transfer?".
     */
    data class OfferResume(val request: SxmicRequest, val reason: SxmicPauseReason) : SxmicSyncStep

    /**
     * Android's time limit stopped the transfer: it goes on without asking. [paused] is false when the PC has not heard
     * of the pause.
     */
    data class Continue(val request: SxmicRequest, val paused: Boolean) : SxmicSyncStep

    /** Paused by the PC (`backend_restarted`): text only, the PC's page resumes it. */
    data class PausedOnPc(override val request: SxmicRequest) : Shown

    /** Paused for a reason this phone does not know: generic text, no button. */
    data class PausedOther(override val request: SxmicRequest) : Shown
}

internal object SxmicSyncDecision {
    private val PHONE_ACTIONS = setOf("upload", "pull", "reconcile")

    /** The job asks for no song any more. */
    private val PHASES_AFTER_SONGS = setOf("computing", "delivering", "reconciling")

    /**
     * True when the PC took this phone's pause but [answered] still says the job runs: it was sent before the pause.
     * Taken as it is, it would start the service again right after the user stopped it.
     */
    fun isOutdated(answered: SxmicRequest, stored: SxmicJobState?, serviceRunning: Boolean): Boolean =
        stored?.requestId == answered.id && stored.lastPause != null && stored.pauseReported && !serviceRunning &&
            (answered.state == SxmicRequestState.ACCEPTED || answered.state == SxmicRequestState.IN_PROGRESS)

    /**
     * [request] is the open request from the last heartbeat, [stored] the persisted job, [serviceRunning] whether
     * the transfer service runs in this process, [alwaysAllowed] whether metadata requests of this pairing are
     * accepted without a prompt.
     */
    fun decide(
        request: SxmicRequest?,
        stored: SxmicJobState?,
        serviceRunning: Boolean,
        alwaysAllowed: Boolean,
    ): SxmicSyncStep {
        if (request ==
            null
        ) {
            return if (stored != null &&
                !serviceRunning
            ) {
                SxmicSyncStep.ReadFinal(stored.requestId)
            } else {
                SxmicSyncStep.Idle
            }
        }
        if (stored != null && stored.requestId != request.id && !serviceRunning) {
            // The stored job ended while this phone was away; a new request is open now.
            return SxmicSyncStep.ReadFinal(stored.requestId)
        }
        return when (request.kind) {
            SxmicRequestKind.METADATA -> metadata(request, alwaysAllowed)
            SxmicRequestKind.TRANSFER, SxmicRequestKind.DELIVER -> job(request, stored, serviceRunning)
            SxmicRequestKind.HISTORY, SxmicRequestKind.HISTORY_UNDO -> history(request)
            SxmicRequestKind.LIBRARY_CHECK, SxmicRequestKind.UNKNOWN -> SxmicSyncStep.Idle
        }
    }

    /**
     * A `metadata` request has no job: pick it up, then prompt, or accept at once when the user chose "Always allow
     * for this PC". Once accepted the send is started by the accept itself (SxmicSyncController), never from a
     * heartbeat: an accepted request seen here is either that send in flight or one a dead process left behind,
     * which the PC fails with `metadata_timeout` (no silent resend).
     */
    private fun metadata(request: SxmicRequest, alwaysAllowed: Boolean): SxmicSyncStep = when (request.state) {
        SxmicRequestState.PENDING -> SxmicSyncStep.PickUp(request)
        SxmicRequestState.PICKED_UP -> afterPickup(request, alwaysAllowed)
        else -> SxmicSyncStep.Idle
    }

    /**
     * A `history` or `history_undo` request has no job and is asked about every time (PROTOCOL.md 7.16 and 7.17):
     * pick it up, then prompt. "Always allow for this PC" never covers it. Once accepted, its run is started by the
     * accept itself (SxmicSyncController), never from a heartbeat, like a metadata send.
     */
    private fun history(request: SxmicRequest): SxmicSyncStep = when (request.state) {
        SxmicRequestState.PENDING -> SxmicSyncStep.PickUp(request)
        SxmicRequestState.PICKED_UP -> SxmicSyncStep.Prompt(request)
        else -> SxmicSyncStep.Idle
    }

    /** What follows a successful pickup: the prompt, or for an always-allowed metadata request the accept. */
    fun afterPickup(request: SxmicRequest, alwaysAllowed: Boolean): SxmicSyncStep =
        if (request.kind == SxmicRequestKind.METADATA && alwaysAllowed) {
            SxmicSyncStep.AcceptAtOnce(request)
        } else {
            SxmicSyncStep.Prompt(request)
        }

    /** The user accepted this job here and nothing but its vectors is to come: they are received without asking. */
    private fun onlyVectorsLeft(request: SxmicRequest): Boolean = request.job?.phase in PHASES_AFTER_SONGS

    private fun job(request: SxmicRequest, stored: SxmicJobState?, serviceRunning: Boolean): SxmicSyncStep =
        when (request.state) {
            SxmicRequestState.PENDING -> SxmicSyncStep.PickUp(request)

            SxmicRequestState.PICKED_UP -> SxmicSyncStep.Prompt(request)

            SxmicRequestState.ACCEPTED, SxmicRequestState.IN_PROGRESS -> when {
                serviceRunning -> SxmicSyncStep.Running(request)

                stored == null -> SxmicSyncStep.Adopt(request)

                // Only accepted or running requests are paused `reboot` (PROTOCOL.md 10.4).
                stored.serviceRunning && !onlyVectorsLeft(request) -> SxmicSyncStep.ReportReboot(request)

                stored.owedPause == SxmicPauseReason.FGS_TIMEOUT -> SxmicSyncStep.Continue(request, paused = false)

                stored.owedPause != null -> SxmicSyncStep.OfferResume(request, checkNotNull(stored.owedPause))

                stored.stoppedOnError -> SxmicSyncStep.OfferRestart(request)

                request.job?.action in PHONE_ACTIONS -> SxmicSyncStep.StartService(request)

                else -> SxmicSyncStep.Waiting(request)
            }

            SxmicRequestState.PAUSED -> when {
                serviceRunning -> SxmicSyncStep.Running(request)

                request.reason == SxmicPauseReason.BACKEND_RESTARTED -> SxmicSyncStep.PausedOnPc(request)

                // Only this phone's own record of the limit counts, never the PC's word alone.
                request.pauseReason == SxmicPauseReason.FGS_TIMEOUT &&
                    stored?.lastPause == SxmicPauseReason.FGS_TIMEOUT.wire ->
                    SxmicSyncStep.Continue(request, paused = true)

                else -> request.pauseReason?.let { SxmicSyncStep.OfferResume(request, it) }
                    ?: SxmicSyncStep.PausedOther(request)
            }

            // Final or unknown states are not in a heartbeat's open list.
            else -> SxmicSyncStep.Idle
        }
}
