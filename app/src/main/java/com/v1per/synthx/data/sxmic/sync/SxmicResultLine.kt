package com.v1per.synthx.data.sxmic.sync

import android.content.res.Resources
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import com.v1per.synthx.R

/** A text with its numbers, before it is read from the resources: a string, or the plural for [quantity]. */
data class SxmicLine(val text: Int, val arguments: List<Any>, val quantity: Int?) {
    constructor(
        @StringRes text: Int,
        vararg arguments: Any,
    ) : this(text = text, arguments = arguments.toList(), quantity = null)

    fun read(resources: Resources): String {
        val values = arguments.toTypedArray()
        return quantity?.let { resources.getQuantityString(text, it, *values) } ?: resources.getString(text, *values)
    }

    companion object {
        fun counted(@PluralsRes text: Int, quantity: Int, vararg arguments: Any) =
            SxmicLine(text = text, arguments = arguments.toList(), quantity = quantity)
    }
}

/** How a transfer or delivery ended, in words, for its notification; null for what has no numbers to say. */
internal fun sxmicResultLine(row: SxmicTransactionEntity): SxmicLine? {
    val counts = row.job ?: return null
    return when (row.current) {
        SxmicTransactionState.SUCCESS -> SxmicLine.counted(
            R.plurals.sxmic_notice_success,
            counts.onPhone,
            counts.onPhone,
        )

        SxmicTransactionState.PARTIAL -> SxmicLine.counted(
            R.plurals.sxmic_notice_partial,
            counts.wanted,
            counts.onPhone,
            counts.wanted,
        )

        SxmicTransactionState.FAILED -> SxmicLine(
            if (row.type ==
                SxmicTransactionType.SEND
            ) {
                R.string.sxmic_notice_none_sent
            } else {
                R.string.sxmic_notice_none_computed
            },
        )

        SxmicTransactionState.CANCELLED -> SxmicLine.counted(
            R.plurals.sxmic_notice_cancelled,
            counts.wanted,
            counts.onPhone,
            counts.wanted,
        )

        else -> null
    }
}
