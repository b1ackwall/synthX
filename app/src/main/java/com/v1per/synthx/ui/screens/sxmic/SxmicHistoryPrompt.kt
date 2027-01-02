package com.v1per.synthx.ui.screens.sxmic

import android.content.Context
import android.text.format.DateFormat
import android.text.format.DateUtils
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import com.v1per.synthx.R
import com.v1per.synthx.data.sxmic.SxmicPlayService
import com.v1per.synthx.ui.theme.Spacing
import java.util.Date

/**
 * PROTOCOL.md 7.16 and 7.17's question, counts only: "Add 3,075 plays from PC?" or "Remove 755 plays that PC added today
 * at 19:02?"; null for every other kind. Asked every time: there is no "Always allow for this PC" here.
 */
@Composable
internal fun historyPromptTitle(prompt: SxmicTransferPrompt): String? {
    val computer = prompt.computer ?: stringResource(R.string.sxmic_the_computer)
    val history = prompt.history
    val undo = prompt.undo
    return when {
        history != null ->
            pluralStringResource(R.plurals.sxmic_prompt_history_title, history.plays, history.plays, computer)

        undo != null -> {
            val rows = undo.rows.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
            val added = undo.createdAtSeconds?.let { sxmicWhen(LocalContext.current, it * MILLIS_PER_SECOND) }
            if (added != null) {
                pluralStringResource(R.plurals.sxmic_prompt_history_undo_title, rows, rows, computer, added)
            } else {
                pluralStringResource(R.plurals.sxmic_prompt_history_undo_undated, rows, rows)
            }
        }

        // Parameters this phone cannot read: Accept reports them to the PC as invalid.
        prompt.kind.isHistory -> stringResource(R.string.sxmic_kind_history)

        else -> null
    }
}

/** How many plays of each service, and what happens to the others. */
@Composable
internal fun HistoryPromptText(prompt: SxmicTransferPrompt) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        prompt.history?.let { history ->
            // An older sXmic knows Spotify plays only.
            val services = history.services ?: mapOf(SxmicPlayService.SPOTIFY.wire to history.plays)
            val parts = SxmicPlayService.entries.mapNotNull { service ->
                services[service.wire]?.let {
                    stringResource(R.string.sxmic_service_count, stringResource(sxmicServiceName(service)), it)
                }
            }
            Text(parts.joinToString(" · "))
            Text(stringResource(R.string.sxmic_prompt_history_skips))
        }
        if (prompt.undo != null) Text(stringResource(R.string.sxmic_prompt_history_undo_rest))
    }
}

@StringRes
internal fun sxmicServiceName(service: SxmicPlayService): Int = when (service) {
    SxmicPlayService.SPOTIFY -> R.string.sxmic_service_spotify
    SxmicPlayService.APPLE_MUSIC -> R.string.sxmic_service_apple_music
    SxmicPlayService.TIDAL -> R.string.sxmic_service_tidal
}

/** "today at 19:02", or "on 31 Dec 2026 at 19:02". */
internal fun sxmicWhen(context: Context, millis: Long): String {
    val time = DateFormat.getTimeFormat(context).format(Date(millis))
    if (DateUtils.isToday(millis)) return context.getString(R.string.sxmic_when_today, time)
    return context.getString(
        R.string.sxmic_when_date,
        DateFormat.getMediumDateFormat(context).format(Date(millis)),
        time,
    )
}

private const val MILLIS_PER_SECOND = 1_000L
