package com.v1per.synthx.ui.screens.sxmic

import androidx.annotation.StringRes
import com.v1per.synthx.R
import com.v1per.synthx.data.sxmic.sync.SxmicTransactionState
import com.v1per.synthx.data.sxmic.sync.SxmicTransactionType

/** The words for transactions: every state is written out, and one that ended badly says why. */
internal object SxmicTransactionText {
    private const val DEVICE_REMOVED = "device_removed"
    private const val NOT_ANSWERED = "not_answered"

    @StringRes
    fun type(type: String): Int = when (type) {
        SxmicTransactionType.LIBRARY_INFO -> R.string.sxmic_transaction_type_library_info
        SxmicTransactionType.DOWNLOAD -> R.string.sxmic_transaction_type_download
        SxmicTransactionType.STREAM -> R.string.sxmic_transaction_type_stream
        SxmicTransactionType.SEND -> R.string.sxmic_transaction_type_send
        SxmicTransactionType.ADD_PLAYS -> R.string.sxmic_transaction_type_add_plays
        SxmicTransactionType.UNDO_PLAYS -> R.string.sxmic_transaction_type_undo_plays
        else -> R.string.sxmic_transaction_type_unknown
    }

    @StringRes
    fun state(state: SxmicTransactionState): Int = when (state) {
        SxmicTransactionState.WAITING -> R.string.sxmic_transaction_waiting
        SxmicTransactionState.RUNNING -> R.string.sxmic_transaction_running
        SxmicTransactionState.PAUSED -> R.string.sxmic_transaction_paused
        SxmicTransactionState.SUCCESS -> R.string.sxmic_transaction_success
        SxmicTransactionState.PARTIAL -> R.string.sxmic_transaction_partial
        SxmicTransactionState.FAILED -> R.string.sxmic_transaction_failed
        SxmicTransactionState.CANCELLED -> R.string.sxmic_transaction_cancelled
        SxmicTransactionState.DECLINED -> R.string.sxmic_transaction_declined
        SxmicTransactionState.EXPIRED -> R.string.sxmic_transaction_expired
        SxmicTransactionState.UNCONFIRMED -> R.string.sxmic_transaction_unconfirmed
    }

    /** Why it ended without a success; null when it did not. */
    @StringRes
    fun reason(row: SxmicTransactionRow): Int? = when (row.state) {
        // A job's own numbers say how it ended; only a reason beyond them is added.
        SxmicTransactionState.FAILED, SxmicTransactionState.PARTIAL ->
            if (row.job != null && row.reason == null) null else SxmicSyncText.failure(row.reason)

        SxmicTransactionState.DECLINED -> R.string.sxmic_transaction_reason_declined

        SxmicTransactionState.EXPIRED -> if (row.reason == NOT_ANSWERED) {
            R.string.sxmic_transaction_reason_not_answered
        } else {
            R.string.sxmic_transaction_reason_not_picked_up
        }

        SxmicTransactionState.CANCELLED -> when {
            row.reason == DEVICE_REMOVED && row.cancelledHere -> R.string.sxmic_transaction_reason_removed_here
            row.reason == DEVICE_REMOVED -> R.string.sxmic_transaction_reason_removed_there
            row.cancelledHere -> R.string.sxmic_transaction_reason_cancelled_here
            else -> R.string.sxmic_transaction_reason_cancelled_there
        }

        SxmicTransactionState.UNCONFIRMED ->
            when {
                row.cancelWaiting -> R.string.sxmic_cancel_waiting
                row.type in SxmicTransactionType.PLAYS -> R.string.sxmic_plays_unconfirmed
                else -> R.string.sxmic_transaction_reason_unconfirmed
            }

        else -> null
    }

    /** A row's short result where it is a fixed text; null for a success with its number of songs. */
    @StringRes
    fun result(row: SxmicTransactionRow): Int? = when {
        row.state == SxmicTransactionState.WAITING -> R.string.sxmic_transaction_result_waiting
        row.state.isOpen -> R.string.sxmic_transaction_result_running
        else -> reason(row) ?: R.string.sxmic_transaction_result_complete.takeIf { row.songs == null }
    }

    @StringRes
    fun accepted(accepted: SxmicAccepted): Int? = when (accepted) {
        SxmicAccepted.NOT -> null
        SxmicAccepted.SOMEHOW -> R.string.sxmic_transaction_accepted
        SxmicAccepted.BY_HAND -> R.string.sxmic_transaction_accepted_user
        SxmicAccepted.ALWAYS -> R.string.sxmic_transaction_accepted_always
    }
}
