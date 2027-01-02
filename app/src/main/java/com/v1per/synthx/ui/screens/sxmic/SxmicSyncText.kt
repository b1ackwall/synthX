package com.v1per.synthx.ui.screens.sxmic

import androidx.annotation.StringRes
import com.v1per.synthx.R
import com.v1per.synthx.data.sxmic.SxmicPauseReason
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import com.v1per.synthx.data.sxmic.SxmicRequestState
import com.v1per.synthx.data.sxmic.sync.SxmicHistoryRunState
import com.v1per.synthx.data.sxmic.sync.SxmicMetadataSendState

/**
 * Text for every request state, pause, failure and end reason, and job phase (PROTOCOL.md 7.3 and 7.7). A value
 * this app does not know gets generic text; unknown phases get none.
 */
internal object SxmicSyncText {
    @StringRes
    fun kind(kind: SxmicRequestKind): Int = when (kind) {
        SxmicRequestKind.METADATA -> R.string.sxmic_kind_metadata

        SxmicRequestKind.DELIVER -> R.string.sxmic_kind_deliver

        SxmicRequestKind.HISTORY -> R.string.sxmic_kind_history

        SxmicRequestKind.HISTORY_UNDO -> R.string.sxmic_kind_history_undo

        // A library check is never shown.
        SxmicRequestKind.TRANSFER, SxmicRequestKind.LIBRARY_CHECK, SxmicRequestKind.UNKNOWN ->
            R.string.sxmic_kind_transfer
    }

    /** The one word for where [job] stands; once it is over, the transaction's. */
    @StringRes
    fun state(job: SxmicJobView): Int = when {
        job.end != null -> SxmicTransactionText.state(job.end.state)
        job.state == SxmicRequestState.CANCELLED -> R.string.sxmic_transaction_cancelled
        job.state == SxmicRequestState.FAILED -> R.string.sxmic_transaction_failed
        job.state == SxmicRequestState.EXPIRED -> R.string.sxmic_transaction_expired
        else -> state(job.state)
    }

    @StringRes
    fun state(state: SxmicRequestState): Int = when (state) {
        SxmicRequestState.PENDING -> R.string.sxmic_state_pending
        SxmicRequestState.PICKED_UP -> R.string.sxmic_state_picked_up
        SxmicRequestState.ACCEPTED -> R.string.sxmic_state_accepted
        SxmicRequestState.IN_PROGRESS -> R.string.sxmic_state_in_progress
        SxmicRequestState.PAUSED -> R.string.sxmic_state_paused
        SxmicRequestState.DONE -> R.string.sxmic_state_done
        SxmicRequestState.FAILED -> R.string.sxmic_state_failed
        SxmicRequestState.EXPIRED -> R.string.sxmic_state_expired
        SxmicRequestState.CANCELLED -> R.string.sxmic_state_cancelled
        SxmicRequestState.UNKNOWN -> R.string.sxmic_state_unknown
    }

    /** The line under the state that explains its reason, or null when the state has none. */
    @StringRes
    fun reason(state: SxmicRequestState, reason: String?): Int? = when (state) {
        SxmicRequestState.PAUSED -> pause(reason)

        SxmicRequestState.FAILED -> failure(reason)

        SxmicRequestState.DONE -> if (reason == REASON_STORED) R.string.sxmic_done_stored else null

        SxmicRequestState.EXPIRED -> when (reason) {
            "not_picked_up" -> R.string.sxmic_expired_not_picked_up
            "not_answered" -> R.string.sxmic_expired_not_answered
            else -> null
        }

        SxmicRequestState.CANCELLED -> when (reason) {
            "declined" -> R.string.sxmic_cancelled_declined
            "phone_cancelled" -> R.string.sxmic_transaction_reason_cancelled_here
            "pc_cancelled" -> R.string.sxmic_cancelled_pc_cancelled
            "device_removed" -> R.string.sxmic_cancelled_device_removed
            else -> null
        }

        else -> null
    }

    @StringRes
    fun pause(reason: String?): Int = when {
        reason == SxmicPauseReason.BACKEND_RESTARTED -> R.string.sxmic_pause_backend_restarted

        reason == STOPPED_ON_ERROR -> R.string.sxmic_stopped_on_error

        else -> when (SxmicPauseReason.fromWire(reason)) {
            SxmicPauseReason.FGS_TIMEOUT -> R.string.sxmic_pause_fgs_timeout
            SxmicPauseReason.PC_UNREACHABLE -> R.string.sxmic_pause_pc_unreachable
            SxmicPauseReason.USER_STOP -> R.string.sxmic_pause_user_stop
            SxmicPauseReason.REBOOT -> R.string.sxmic_pause_reboot
            null -> R.string.sxmic_pause_unknown
        }
    }

    @StringRes
    fun failure(reason: String?): Int = when (reason) {
        "metadata_timeout" -> R.string.sxmic_failed_metadata_timeout
        "metadata_invalid" -> R.string.sxmic_failed_metadata_invalid
        "backend_restarted" -> R.string.sxmic_failed_backend_restarted
        "history_timeout" -> R.string.sxmic_failed_history_timeout
        "history_invalid" -> R.string.sxmic_failed_history_invalid
        "history_write_failed" -> R.string.sxmic_failed_history_write_failed
        "storage_full" -> R.string.sxmic_failed_storage_full
        "reconcile_gap" -> R.string.sxmic_failed_reconcile_gap
        "phone_offline" -> R.string.sxmic_failed_phone_offline
        "phone_storage_full" -> R.string.sxmic_failed_phone_storage_full
        "phone_permission" -> R.string.sxmic_failed_phone_permission
        "phone_library_unavailable" -> R.string.sxmic_failed_phone_library_unavailable
        "phone_error" -> R.string.sxmic_failed_phone_error
        else -> R.string.sxmic_failed_unknown
    }

    /** What the page says of a library send that did not end well, else null. */
    @StringRes
    fun failure(send: SxmicMetadataSendState?): Int? = when (send) {
        is SxmicMetadataSendState.Failed -> R.string.sxmic_metadata_failed
        is SxmicMetadataSendState.TimeLimit -> R.string.sxmic_work_time_limit
        else -> null
    }

    /** The same for a delivery of plays or an undo, and what the computer has yet to hear. */
    @StringRes
    fun failure(run: SxmicHistoryRunState?): Int? = when (run) {
        is SxmicHistoryRunState.Failed -> R.string.sxmic_history_failed
        is SxmicHistoryRunState.Unknown -> R.string.sxmic_history_unknown
        is SxmicHistoryRunState.TimeLimit -> R.string.sxmic_history_time_limit
        is SxmicHistoryRunState.Added -> R.string.sxmic_history_untold.takeUnless { run.told }
        is SxmicHistoryRunState.Removed -> R.string.sxmic_history_untold.takeUnless { run.told }
        else -> null
    }

    /** The phase line; null for a phase this app does not know (the state line still shows). */
    @StringRes
    fun phase(phase: String?): Int? = when (phase) {
        "queued" -> R.string.sxmic_phase_queued
        "uploading" -> R.string.sxmic_phase_uploading
        "streaming" -> R.string.sxmic_phase_streaming
        "computing" -> R.string.sxmic_phase_computing
        "delivering" -> R.string.sxmic_phase_delivering
        "reconciling" -> R.string.sxmic_phase_reconciling
        "finished" -> R.string.sxmic_phase_finished
        else -> null
    }

    /** What a pause of computing on the PC means for this phone now, or null when it is not paused. */
    @StringRes
    fun computePause(job: SxmicJobView): Int? = when {
        !job.computePaused || !job.state.isOpen || job.state == SxmicRequestState.PAUSED -> null
        job.sendingSongs -> R.string.sxmic_paused_sending
        else -> R.string.sxmic_paused_waiting
    }

    /** Failure tone for the states that end badly, so their text uses Error. */
    fun isFailure(state: SxmicRequestState): Boolean =
        state == SxmicRequestState.FAILED || state == SxmicRequestState.UNKNOWN

    /** This phone's own reason for a stored job whose service gave up; never sent or received. */
    const val STOPPED_ON_ERROR = "stopped_on_error"
    private const val REASON_STORED = "stored"
}
