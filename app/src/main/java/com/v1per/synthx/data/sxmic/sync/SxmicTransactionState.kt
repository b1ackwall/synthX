package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.sxmic.SxmicRequest
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import com.v1per.synthx.data.sxmic.SxmicTransferMode

/** What a transaction is about (PROTOCOL.md 7.19). */
internal object SxmicTransactionType {
    const val LIBRARY_INFO = "library_info"
    const val DOWNLOAD = "download_compute"
    const val STREAM = "stream_compute"
    const val SEND = "send_to_phone"
    const val ADD_PLAYS = "add_plays"
    const val UNDO_PLAYS = "undo_plays"

    /** Those with a result per song and a timeline. */
    val JOBS = setOf(DOWNLOAD, STREAM, SEND)

    /** Those whose end this phone knows better than the computer. */
    val PLAYS = setOf(ADD_PLAYS, UNDO_PLAYS)

    /** The type of a request, or null when its kind is not recorded. */
    fun of(request: SxmicRequest): String? = when (request.kind) {
        SxmicRequestKind.METADATA -> LIBRARY_INFO
        SxmicRequestKind.TRANSFER -> if (request.mode == SxmicTransferMode.STREAM) STREAM else DOWNLOAD
        SxmicRequestKind.DELIVER -> SEND
        SxmicRequestKind.HISTORY -> ADD_PLAYS
        SxmicRequestKind.HISTORY_UNDO -> UNDO_PLAYS
        else -> null
    }
}

/** Where a transaction stands; [wire] is what is stored and what a computer answers (PROTOCOL.md 7.19). */
enum class SxmicTransactionState(val wire: String, val isOpen: Boolean = false) {
    WAITING("waiting", isOpen = true),
    RUNNING("running", isOpen = true),
    PAUSED("paused", isOpen = true),
    SUCCESS("success"),
    PARTIAL("partial"),
    FAILED("failed"),
    CANCELLED("cancelled"),
    DECLINED("declined"),
    EXPIRED("expired"),

    /** This phone did its part and does not know how it ended on the computer. Not over: the real result may come. */
    UNCONFIRMED("unconfirmed"),
    ;

    /** Never changes again. */
    val isOver: Boolean get() = !isOpen && this != UNCONFIRMED

    companion object {
        fun fromWire(value: String?): SxmicTransactionState? = entries.firstOrNull { it.wire == value }
    }
}

/** The only changes of state allowed; [SxmicTransactionEntity.movedTo] alone applies them. */
internal object SxmicTransactionRules {
    private val OVER = SxmicTransactionState.entries.filter { it.isOver }.toSet()

    private val CHANGES: Map<SxmicTransactionState, Set<SxmicTransactionState>> = mapOf(
        SxmicTransactionState.WAITING to setOf(
            SxmicTransactionState.RUNNING,
            SxmicTransactionState.FAILED,
            SxmicTransactionState.CANCELLED,
            SxmicTransactionState.DECLINED,
            SxmicTransactionState.EXPIRED,
            SxmicTransactionState.UNCONFIRMED,
        ),
        SxmicTransactionState.RUNNING to setOf(
            SxmicTransactionState.PAUSED,
            SxmicTransactionState.SUCCESS,
            SxmicTransactionState.PARTIAL,
            SxmicTransactionState.FAILED,
            SxmicTransactionState.CANCELLED,
            SxmicTransactionState.UNCONFIRMED,
        ),
        SxmicTransactionState.PAUSED to setOf(
            SxmicTransactionState.RUNNING,
            SxmicTransactionState.SUCCESS,
            SxmicTransactionState.PARTIAL,
            SxmicTransactionState.FAILED,
            SxmicTransactionState.CANCELLED,
            SxmicTransactionState.UNCONFIRMED,
        ),
        SxmicTransactionState.UNCONFIRMED to OVER,
    )

    /** Library information, a delivery of plays and an undo are all or nothing. */
    private val NEVER = (SxmicTransactionType.PLAYS + SxmicTransactionType.LIBRARY_INFO)
        .associateWith { setOf(SxmicTransactionState.PAUSED, SxmicTransactionState.PARTIAL) }

    fun mayChange(type: String, before: SxmicTransactionState, after: SxmicTransactionState): Boolean =
        after in CHANGES[before].orEmpty() && after !in NEVER[type].orEmpty()
}
