package com.v1per.synthx.ui.screens.sxmic

import com.v1per.synthx.data.sxmic.SxmicAcceptedBy
import com.v1per.synthx.data.sxmic.sync.SxmicTransactionEntity
import com.v1per.synthx.data.sxmic.sync.SxmicTransactionState

/** How a transaction was accepted, as far as it is known. */
enum class SxmicAccepted { NOT, SOMEHOW, BY_HAND, ALWAYS }

/** One transaction as listed: counts and codes only, never a song. */
data class SxmicTransactionRow(
    val id: String,
    val type: String,
    val state: SxmicTransactionState,
    val phoneName: String,
    /** Null when the computer sent no name. */
    val computerName: String?,
    val askedAt: Long,
    val accepted: SxmicAccepted = SxmicAccepted.NOT,
    /** From accepted to finished. */
    val seconds: Long? = null,
    val reason: String? = null,
    val cancelledHere: Boolean = false,
    val songs: Int? = null,
    val missing: Int = 0,
    val coversSent: Int = 0,
    val coversHeld: Int = 0,
)

/** The selected computer's transactions; [rows] is null until they are read. */
data class SxmicTransactionsUiState(
    val rows: List<SxmicTransactionRow>? = null,
    /** There are more than the page shows. */
    val more: Boolean = false,
    /** The row whose details are shown below it. */
    val opened: String? = null,
    val unreadable: Boolean = false,
)

internal fun SxmicTransactionEntity.toRow(): SxmicTransactionRow = SxmicTransactionRow(
    id = id,
    type = type,
    state = current,
    phoneName = phoneName,
    computerName = computerName,
    askedAt = askedAt,
    accepted = when {
        acceptedBy == SxmicAcceptedBy.USER.wire -> SxmicAccepted.BY_HAND
        acceptedBy == SxmicAcceptedBy.ALWAYS.wire -> SxmicAccepted.ALWAYS
        acceptedAt != null || current == SxmicTransactionState.SUCCESS -> SxmicAccepted.SOMEHOW
        else -> SxmicAccepted.NOT
    },
    seconds = seconds(),
    reason = reason,
    cancelledHere = cancelledBy == "phone",
    songs = songs,
    missing = missing ?: 0,
    coversSent = coversSent ?: 0,
    coversHeld = coversHeld ?: 0,
)

private const val MILLIS_PER_SECOND = 1_000L

/** Never below zero: the two times may come from two clocks. */
private fun SxmicTransactionEntity.seconds(): Long? {
    val from = acceptedAt ?: return null
    val to = finishedAt ?: return null
    return ((to - from) / MILLIS_PER_SECOND).coerceAtLeast(0)
}
