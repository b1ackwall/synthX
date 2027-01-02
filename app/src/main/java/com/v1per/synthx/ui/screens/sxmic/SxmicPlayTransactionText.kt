package com.v1per.synthx.ui.screens.sxmic

import androidx.annotation.StringRes
import com.v1per.synthx.R
import com.v1per.synthx.data.sxmic.sync.SxmicLine
import com.v1per.synthx.data.sxmic.sync.SxmicPlaySongEntity
import com.v1per.synthx.data.sxmic.sync.SxmicServicePlays
import com.v1per.synthx.data.sxmic.sync.SxmicTransactionState
import com.v1per.synthx.data.sxmic.sync.SxmicTransactionType

/** The words for recorded deliveries of plays and their undos; the numbers are this phone's own. */
internal object SxmicPlayTransactionText {
    private fun isUndo(row: SxmicTransactionRow) = row.type == SxmicTransactionType.UNDO_PLAYS

    /** A row's short result while it runs and after a success; null when its state says it, or without numbers. */
    fun result(row: SxmicTransactionRow): SxmicLine? {
        val counts = row.plays ?: return null
        val added = counts.added
        val removed = counts.removed
        return when (row.state) {
            SxmicTransactionState.RUNNING -> SxmicLine.counted(
                if (isUndo(row)) R.plurals.sxmic_plays_removing else R.plurals.sxmic_plays_adding,
                counts.asked,
                counts.asked,
            )

            SxmicTransactionState.SUCCESS -> when {
                added == null || removed == null -> null

                isUndo(row) && removed == 0 -> SxmicLine(R.string.sxmic_plays_already_undone)

                isUndo(row) -> SxmicLine.counted(R.plurals.sxmic_plays_removed, removed, removed)

                (counts.present ?: 0) > 0 ->
                    SxmicLine.counted(R.plurals.sxmic_plays_added_present, added, added, counts.present ?: 0)

                else -> SxmicLine.counted(R.plurals.sxmic_plays_added, added, added)
            }

            else -> null
        }
    }

    /** Said only of an end that is certain: nothing is written of a delivery that is not a success. */
    @StringRes
    fun nothingDone(row: SxmicTransactionRow): Int? = when {
        row.type !in SxmicTransactionType.PLAYS -> null
        !row.state.isOver || row.state == SxmicTransactionState.SUCCESS -> null
        isUndo(row) -> R.string.sxmic_plays_none_removed
        else -> R.string.sxmic_plays_none_added
    }

    /** One service's part, its name being the first argument; null when it has none. */
    fun service(plays: SxmicServicePlays, name: String): SxmicLine? = with(plays) {
        when {
            removed > 0 -> SxmicLine.counted(R.plurals.sxmic_plays_service_removed, removed, name, removed)

            added > 0 && present > 0 -> SxmicLine.counted(
                R.plurals.sxmic_plays_service_added_present,
                added,
                name,
                added,
                present,
            )

            added > 0 -> SxmicLine.counted(R.plurals.sxmic_plays_service_added, added, name, added)

            present > 0 -> SxmicLine.counted(R.plurals.sxmic_plays_service_present, present, name, present)

            else -> null
        }
    }

    fun service(song: SxmicPlaySongEntity, name: String): SxmicLine? =
        service(SxmicServicePlays(song.service, song.added, song.present, song.removed), name)

    /** The other transaction of the same delivery; its time is the argument. */
    @StringRes
    fun link(row: SxmicTransactionRow): Int =
        if (isUndo(row)) R.string.sxmic_plays_undoes else R.string.sxmic_plays_undone
}
