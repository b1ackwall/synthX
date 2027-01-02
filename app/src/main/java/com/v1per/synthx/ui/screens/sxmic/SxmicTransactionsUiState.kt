package com.v1per.synthx.ui.screens.sxmic

import com.v1per.synthx.data.sxmic.SxmicAcceptedBy
import com.v1per.synthx.data.sxmic.sync.SxmicJobCounts
import com.v1per.synthx.data.sxmic.sync.SxmicJobEventEntity
import com.v1per.synthx.data.sxmic.sync.SxmicJobPause
import com.v1per.synthx.data.sxmic.sync.SxmicJobSongEntity
import com.v1per.synthx.data.sxmic.sync.SxmicPlayCounts
import com.v1per.synthx.data.sxmic.sync.SxmicPlaySongEntity
import com.v1per.synthx.data.sxmic.sync.SxmicServicePlays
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
    /** Cancelled on this phone, and the computer has yet to answer: not its result. */
    val cancelWaiting: Boolean = false,
    val songs: Int? = null,
    val missing: Int = 0,
    val coversSent: Int = 0,
    val coversHeld: Int = 0,
    /** Of a transfer or delivery of vectors only. */
    val job: SxmicJobCounts? = null,
    /** Of a delivery of plays or an undo only. */
    val plays: SxmicPlayCounts? = null,
)

/** What the opened delivery of plays or undo shows. */
data class SxmicPlayDetails(
    val services: List<SxmicServicePlays> = emptyList(),
    /** When it was undone, or when what it undid was added. */
    val linkedAt: Long? = null,
    /** Every song with its services, a page at a time; null while the list is closed. */
    val songs: List<Pair<String, List<SxmicPlaySongEntity>>>? = null,
    val moreSongs: Boolean = false,
)

/** What the opened transfer or delivery of vectors shows below its numbers. */
data class SxmicJobDetails(
    val events: List<SxmicJobEventEntity> = emptyList(),
    /** The failed and skipped songs. */
    val problems: List<SxmicJobSongEntity> = emptyList(),
    /** Every song, a page at a time; null while the list is closed. */
    val songs: List<SxmicJobSongEntity>? = null,
    val moreSongs: Boolean = false,
    val plays: SxmicPlayDetails = SxmicPlayDetails(),
)

/** The selected computer's transactions; [rows] is null until they are read. */
data class SxmicTransactionsUiState(
    val rows: List<SxmicTransactionRow>? = null,
    /** There are more than the page shows. */
    val more: Boolean = false,
    /** The row whose details are shown below it. */
    val opened: String? = null,
    val details: SxmicJobDetails = SxmicJobDetails(),
    val unreadable: Boolean = false,
)

internal fun SxmicTransactionEntity.toRow(): SxmicTransactionRow = SxmicTransactionRow(
    id = id,
    type = type,
    state = if (isCancelWaiting()) SxmicTransactionState.UNCONFIRMED else current,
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
    cancelWaiting = isCancelWaiting(),
    songs = songs,
    missing = missing ?: 0,
    coversSent = coversSent ?: 0,
    coversHeld = coversHeld ?: 0,
    job = job,
    plays = plays,
)

private fun SxmicTransactionEntity.isCancelWaiting() = current.isOpen && reason == SxmicJobPause.PHONE_CANCELLED

private const val MILLIS_PER_SECOND = 1_000L

/** Never below zero: the two times may come from two clocks. */
private fun SxmicTransactionEntity.seconds(): Long? {
    val from = acceptedAt ?: return null
    val to = finishedAt ?: return null
    return ((to - from) / MILLIS_PER_SECOND).coerceAtLeast(0)
}
