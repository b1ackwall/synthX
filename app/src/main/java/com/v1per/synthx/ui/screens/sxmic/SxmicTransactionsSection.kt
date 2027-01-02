package com.v1per.synthx.ui.screens.sxmic

import android.content.Context
import android.text.format.DateFormat
import android.text.format.DateUtils
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import com.v1per.synthx.R
import com.v1per.synthx.ui.screens.librarymanagement.SectionHeader
import com.v1per.synthx.ui.theme.Hairline
import com.v1per.synthx.ui.theme.Spacing
import com.v1per.synthx.ui.theme.Strokes
import com.v1per.synthx.ui.theme.TextPrimary
import com.v1per.synthx.ui.theme.TextSecondary
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** What the list of transactions can do. */
internal class SxmicTransactionActions(
    val onToggle: (String) -> Unit,
    val onShowMore: () -> Unit,
    /** Shows or hides every song of the opened job, and shows more of them. */
    val onToggleSongs: () -> Unit,
    val onMoreSongs: () -> Unit,
)

/** The selected computer's transactions. A tap on a row opens its details directly below it; another closes them. */
@Composable
internal fun SxmicTransactionsSection(state: SxmicTransactionsUiState, actions: SxmicTransactionActions) {
    HorizontalDivider(thickness = Strokes.Hairline, color = Hairline)
    SectionHeader(title = stringResource(R.string.sxmic_section_transactions))
    if (state.unreadable) SxmicStatusLine(stringResource(R.string.sxmic_transactions_unreadable), SxmicTone.Failure)
    val rows = state.rows ?: return
    if (rows.isEmpty()) SxmicStatusLine(stringResource(R.string.sxmic_transactions_none), SxmicTone.Normal)
    rows.forEach { row ->
        key(row.id) {
            val open = row.id == state.opened
            TransactionRow(row, open = open, onToggle = { actions.onToggle(row.id) })
            if (open) TransactionDetails(row, state.details, actions)
        }
    }
    if (state.more) {
        SxmicSecondaryAction(text = stringResource(R.string.sxmic_transactions_more), onClick = actions.onShowMore)
    }
}

@Composable
private fun TransactionRow(row: SxmicTransactionRow, open: Boolean, onToggle: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = ripple(color = TextSecondary),
                onClickLabel = stringResource(
                    if (open) R.string.sxmic_transaction_close else R.string.sxmic_transaction_open,
                ),
                role = Role.Button,
                onClick = onToggle,
            )
            .padding(horizontal = Spacing.HorizontalPadding, vertical = Spacing.sm),
    ) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(
                text = stringResource(SxmicTransactionText.type(row.type)),
                style = MaterialTheme.typography.bodyLarge,
                color = TextPrimary,
            )
            Text(
                text = stringResource(SxmicTransactionText.state(row.state)),
                style = MaterialTheme.typography.bodyLarge,
                color = TextPrimary,
            )
        }
        SxmicSmallText("${sxmicMoment(LocalContext.current, row.askedAt)} · ${sxmicResultText(row)}")
    }
}

@Composable
internal fun sxmicResultText(row: SxmicTransactionRow): String {
    val text =
        (SxmicJobTransactionText.result(row) ?: SxmicPlayTransactionText.result(row))?.text() ?: libraryResult(row)
    val paused = SxmicJobTransactionText.isComputingPaused(row)
    return if (paused) stringResource(R.string.sxmic_job_compute_paused, text) else text
}

@Composable
private fun libraryResult(row: SxmicTransactionRow): String =
    SxmicTransactionText.result(row)?.let { stringResource(it) }
        ?: pluralStringResource(R.plurals.sxmic_transaction_result_songs, row.songs ?: 0, row.songs ?: 0)

@Composable
private fun TransactionDetails(row: SxmicTransactionRow, details: SxmicJobDetails, actions: SxmicTransactionActions) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = Spacing.xl, end = Spacing.HorizontalPadding, bottom = Spacing.sm),
        verticalArrangement = Arrangement.spacedBy(Spacing.xs),
    ) {
        SxmicSmallText(
            stringResource(
                R.string.sxmic_transaction_title,
                stringResource(SxmicTransactionText.type(row.type)),
                row.phoneName,
                row.computerName ?: stringResource(R.string.sxmic_the_computer),
            ),
        )
        SxmicSmallText(timesText(row))
        SxmicTransactionText.reason(row)?.let { SxmicSmallText(stringResource(it)) }
        if (row.job != null) SxmicJobTransactionDetails(row, details, actions)
        if (row.plays != null) SxmicPlayTransactionDetails(row, details.plays, actions)
        row.songs?.let { songs ->
            SxmicSmallText(
                if (row.missing > 0) {
                    pluralStringResource(R.plurals.sxmic_transaction_songs_missing, row.missing, songs, row.missing)
                } else {
                    stringResource(R.string.sxmic_transaction_songs, songs)
                },
            )
            SxmicSmallText(
                pluralStringResource(
                    R.plurals.sxmic_transaction_covers,
                    row.coversSent,
                    row.coversSent,
                    row.coversHeld,
                ),
            )
            SxmicSmallText(stringResource(R.string.sxmic_transaction_changes))
        }
    }
}

/** "Asked 14:10:02 · Accepted automatically · Took 5 s". */
@Composable
private fun timesText(row: SxmicTransactionRow): String = listOfNotNull(
    stringResource(R.string.sxmic_transaction_asked, sxmicMoment(LocalContext.current, row.askedAt)),
    SxmicTransactionText.accepted(row.accepted)?.let { stringResource(it) },
    row.seconds?.let { seconds ->
        if (seconds < 1) {
            stringResource(R.string.sxmic_transaction_took_no_time)
        } else {
            stringResource(R.string.sxmic_transaction_took, duration(seconds))
        }
    },
).joinToString(" · ")

@Composable
private fun duration(seconds: Long): String = if (seconds < SECONDS_PER_MINUTE) {
    stringResource(R.string.sxmic_transaction_seconds, seconds)
} else {
    stringResource(R.string.sxmic_transaction_minutes, (seconds + SECONDS_PER_MINUTE / 2) / SECONDS_PER_MINUTE)
}

@Composable
internal fun SxmicSmallText(text: String) {
    Text(text = text, style = MaterialTheme.typography.bodySmall, color = TextSecondary)
}

/** The local time with its seconds, and the date as well unless it is today. */
internal fun sxmicMoment(context: Context, millis: Long): String {
    val locale = context.resources.configuration.locales[0]
    val skeleton = if (DateFormat.is24HourFormat(context)) "Hms" else "hms"
    val pattern = DateFormat.getBestDateTimePattern(
        locale,
        if (DateUtils.isToday(millis)) skeleton else "yMMMd$skeleton",
    )
    return DateTimeFormatter.ofPattern(
        pattern,
        locale,
    ).format(Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()))
}

private const val SECONDS_PER_MINUTE = 60L
