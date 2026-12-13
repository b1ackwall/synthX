package com.v1per.synthx.ui.screens.sxmic

import com.v1per.synthx.data.sxmic.SxmicBackoff
import com.v1per.synthx.data.sxmic.SxmicPauseReason
import com.v1per.synthx.data.sxmic.SxmicRequest
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import com.v1per.synthx.data.sxmic.SxmicRequestState
import com.v1per.synthx.data.sxmic.sync.SxmicJobState
import com.v1per.synthx.data.sxmic.sync.SxmicLibraryCheckState

/** What the visible page does after a heartbeat answer (PROTOCOL.md 10.1 to 10.4). */
internal sealed interface SxmicSyncStep {
    /** Nothing open and nothing stored. */
    data object Idle : SxmicSyncStep

    /** A stored job whose request is no longer open: read its final state, show it, forget the job. */
    data class ReadFinal(val requestId: String) : SxmicSyncStep

    data class CheckLibrary(val request: SxmicRequest) : SxmicSyncStep

    /** A library check runs or has ended for this request: show it. */
    data class LibraryShown(val request: SxmicRequest) : SxmicSyncStep

    data class PickUp(val request: SxmicRequest) : SxmicSyncStep

    /** The Accept / Decline prompt. */
    data class Prompt(val request: SxmicRequest) : SxmicSyncStep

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

    /** Accepted or running with nothing for the phone to do now (queued, computing): show the phase. */
    data class Waiting(val request: SxmicRequest) : SxmicSyncStep

    /**
     * Paused for a phone reason, or stopped with a pause still owed to the PC (then the request is not paused yet
     * and resuming needs no `resume` call): "Resume transfer?".
     */
    data class OfferResume(val request: SxmicRequest, val reason: SxmicPauseReason) : SxmicSyncStep

    /** Paused by the PC (`backend_restarted`): text only, the PC's page resumes it. */
    data class PausedOnPc(val request: SxmicRequest) : SxmicSyncStep

    /** Paused for a reason this phone does not know: generic text, no button. */
    data class PausedOther(val request: SxmicRequest) : SxmicSyncStep
}

internal object SxmicSyncDecision {
    private val PHONE_ACTIONS = setOf("upload", "pull", "reconcile")

    /**
     * [request] is the open request from the last heartbeat, [stored] the persisted job, [serviceRunning] whether
     * the transfer service runs in this process, [check] the process's latest library check.
     */
    fun decide(
        request: SxmicRequest?,
        stored: SxmicJobState?,
        serviceRunning: Boolean,
        check: SxmicLibraryCheckState?,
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
            SxmicRequestKind.LIBRARY -> library(request, check)
            SxmicRequestKind.TRANSFER, SxmicRequestKind.DELIVER -> job(request, stored, serviceRunning)
            SxmicRequestKind.SONGS -> songs(request)
            SxmicRequestKind.UNKNOWN -> SxmicSyncStep.Idle
        }
    }

    private fun library(request: SxmicRequest, check: SxmicLibraryCheckState?): SxmicSyncStep {
        val open = request.state == SxmicRequestState.PENDING ||
            request.state == SxmicRequestState.PICKED_UP ||
            request.state == SxmicRequestState.IN_PROGRESS
        if (!open) return SxmicSyncStep.Idle
        val mine = check?.takeIf { it.requestId == request.id } ?: return SxmicSyncStep.CheckLibrary(request)
        val retry = mine is SxmicLibraryCheckState.Failed && mine.reported == null &&
            mine.failure?.let(SxmicBackoff::isTransient) == true
        return if (retry) SxmicSyncStep.CheckLibrary(request) else SxmicSyncStep.LibraryShown(request)
    }

    /**
     * A `songs` request has no job: pick it up, then prompt. Once accepted the send is started by the Accept
     * itself (SxmicSyncController.accept), never from a heartbeat: an accepted request seen here is either that
     * send in flight or one a dead process left behind, which the PC fails with `songs_timeout` (no silent resend).
     */
    private fun songs(request: SxmicRequest): SxmicSyncStep = when (request.state) {
        SxmicRequestState.PENDING -> SxmicSyncStep.PickUp(request)
        SxmicRequestState.PICKED_UP -> SxmicSyncStep.Prompt(request)
        else -> SxmicSyncStep.Idle
    }

    private fun job(request: SxmicRequest, stored: SxmicJobState?, serviceRunning: Boolean): SxmicSyncStep =
        when (request.state) {
            SxmicRequestState.PENDING -> SxmicSyncStep.PickUp(request)

            SxmicRequestState.PICKED_UP -> SxmicSyncStep.Prompt(request)

            SxmicRequestState.ACCEPTED, SxmicRequestState.IN_PROGRESS -> when {
                serviceRunning -> SxmicSyncStep.Running(request)

                stored == null -> SxmicSyncStep.Adopt(request)

                // Only accepted or running requests are paused `reboot` (PROTOCOL.md 10.4).
                stored.serviceRunning -> SxmicSyncStep.ReportReboot(request)

                stored.owedPause != null -> SxmicSyncStep.OfferResume(request, checkNotNull(stored.owedPause))

                stored.stoppedOnError -> SxmicSyncStep.OfferRestart(request)

                request.job?.action in PHONE_ACTIONS -> SxmicSyncStep.StartService(request)

                else -> SxmicSyncStep.Waiting(request)
            }

            SxmicRequestState.PAUSED -> when {
                serviceRunning -> SxmicSyncStep.Running(request)

                request.reason == SxmicPauseReason.BACKEND_RESTARTED -> SxmicSyncStep.PausedOnPc(request)

                else -> request.pauseReason?.let { SxmicSyncStep.OfferResume(request, it) }
                    ?: SxmicSyncStep.PausedOther(request)
            }

            // Final or unknown states are not in a heartbeat's open list.
            else -> SxmicSyncStep.Idle
        }
}
