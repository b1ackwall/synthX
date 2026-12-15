package com.v1per.synthx.ui.screens.sxmic

import androidx.annotation.StringRes
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.pluralStringResource
import com.v1per.synthx.R
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import java.text.DateFormat
import java.util.Date

/** The prompt's title for a `history` or `history_undo` request; null for every other kind. */
@StringRes
internal fun historyPromptTitle(kind: SxmicRequestKind): Int? = when (kind) {
    SxmicRequestKind.HISTORY -> R.string.sxmic_prompt_history_title
    SxmicRequestKind.HISTORY_UNDO -> R.string.sxmic_prompt_history_undo_title
    else -> null
}

/**
 * PROTOCOL.md 7.16 and 7.17's question, counts only: "Add N Spotify plays to M songs?" or "Remove N imported plays
 * (delivery of <date>)?". Asked every time: there is no "Always allow for this PC" here.
 */
@Composable
internal fun HistoryPromptText(prompt: SxmicTransferPrompt) {
    val history = prompt.history
    val undo = prompt.undo
    when {
        history != null -> Text(
            pluralStringResource(
                R.plurals.sxmic_prompt_history,
                history.plays,
                history.plays,
                pluralStringResource(R.plurals.sxmic_prompt_history_songs, history.songs, history.songs),
            ),
        )

        undo != null -> {
            val rows = undo.rows.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
            val date = undo.createdAtSeconds?.let {
                DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(it * MILLIS_PER_SECOND))
            }
            Text(
                if (date != null) {
                    pluralStringResource(R.plurals.sxmic_prompt_history_undo_dated, rows, rows, date)
                } else {
                    pluralStringResource(R.plurals.sxmic_prompt_history_undo, rows, rows)
                },
            )
        }

        // Parameters this phone cannot read: Accept reports them to the PC as invalid.
        else -> Text(pluralStringResource(R.plurals.sxmic_prompt_history_undo, 0, 0))
    }
}

private const val MILLIS_PER_SECOND = 1_000L
