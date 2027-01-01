package com.v1per.synthx.data.sxmic.sync

/** What a transaction is about. Only library info is recorded yet. */
internal object SxmicTransactionType {
    const val LIBRARY_INFO = "library_info"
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

    /** Library information is all or nothing. */
    private val NEVER = mapOf(
        SxmicTransactionType.LIBRARY_INFO to setOf(SxmicTransactionState.PAUSED, SxmicTransactionState.PARTIAL),
    )

    fun mayChange(type: String, before: SxmicTransactionState, after: SxmicTransactionState): Boolean =
        after in CHANGES[before].orEmpty() && after !in NEVER[type].orEmpty()
}
