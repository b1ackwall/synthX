package com.v1per.synthx.ui.screens.sxmic

import android.text.format.Formatter
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import com.v1per.synthx.R
import com.v1per.synthx.ui.screens.librarymanagement.SectionHeader
import com.v1per.synthx.ui.theme.Hairline
import com.v1per.synthx.ui.theme.Spacing
import com.v1per.synthx.ui.theme.Strokes
import com.v1per.synthx.ui.theme.TextSecondary

/**
 * The sync section: the open request or the last one's final state, the phase, songs and bytes done, results
 * received, the pause or failure text, and the buttons that apply. Text only, counts only.
 *
 * Stop pauses a running transfer so it can go on later. Cancel transfer ends it on this phone, running or paused,
 * whether or not the computer answers.
 */
@Composable
internal fun SxmicJobSection(state: SxmicSyncUiState, actions: SxmicSyncActions) {
    val job = state.job
    if (job == null && state.prompt == null && state.error == null && !state.stored &&
        state.cancelNotice == null
    ) {
        return
    }
    HorizontalDivider(thickness = Strokes.Hairline, color = Hairline)
    SectionHeader(title = stringResource(R.string.sxmic_section_sync))
    state.error?.let { SxmicStatusLine(stringResource(it), SxmicTone.Failure) }
    when (state.cancelNotice) {
        SxmicCancelNotice.WAITING -> R.string.sxmic_cancel_waiting
        SxmicCancelNotice.LISTED_THERE -> R.string.sxmic_transfer_cancelled
        null -> null
    }?.let { SxmicStatusLine(stringResource(it), SxmicTone.Normal) }
    state.prompt?.let { PromptLines(it, state, actions.prompt) }
    job?.let { JobLines(it) }
    when {
        job?.running == true -> SxmicSecondaryAction(stringResource(R.string.sxmic_action_stop), actions.onStop)

        state.resume != null && !state.resumeDialogVisible -> {
            if (state.resume.reason == null) {
                SxmicStatusLine(stringResource(R.string.sxmic_stopped_on_error), SxmicTone.Failure)
            }
            SxmicSecondaryAction(
                stringResource(R.string.sxmic_action_resume_transfer),
                actions.onReopenResume,
                enabled = !state.busy,
            )
        }
    }
    if ((state.stored && job?.isOver != true) || state.resume != null) {
        SxmicSecondaryAction(stringResource(R.string.sxmic_action_cancel_transfer), actions.onCancel)
    }
}

/** The request that waits for an answer. The page asks only while the popup does not. */
@Composable
private fun PromptLines(prompt: SxmicTransferPrompt, state: SxmicSyncUiState, actions: SxmicPromptActions) {
    if (state.promptDialogVisible) {
        SxmicStatusLine(stringResource(SxmicSyncText.kind(prompt.kind)), SxmicTone.Primary)
        SxmicStatusLine(stringResource(R.string.sxmic_state_picked_up), SxmicTone.Normal)
        return
    }
    SxmicStatusLine(sxmicPromptTitle(prompt), SxmicTone.Primary)
    Column(Modifier.padding(horizontal = Spacing.HorizontalPadding, vertical = Spacing.xs)) {
        CompositionLocalProvider(
            LocalContentColor provides TextSecondary,
            LocalTextStyle provides MaterialTheme.typography.bodyMedium,
        ) {
            SxmicPromptBody(prompt, state.alwaysAllow, enabled = !state.busy, actions.onAlwaysAllowChange)
        }
    }
    state.promptError?.let { SxmicStatusLine(stringResource(it), SxmicTone.Failure) }
    SxmicPrimaryAction(stringResource(R.string.sxmic_action_accept), actions.onAccept, enabled = !state.busy)
    SxmicSecondaryAction(stringResource(R.string.sxmic_action_decline), actions.onDecline, enabled = !state.busy)
}

@Composable
private fun JobLines(job: SxmicJobView) {
    val context = LocalContext.current
    SxmicStatusLine(stringResource(SxmicSyncText.kind(job.kind)), SxmicTone.Primary)
    val tone = if (SxmicSyncText.isFailure(job.state)) SxmicTone.Failure else SxmicTone.Normal
    SxmicStatusLine(stringResource(SxmicSyncText.state(job)), tone)
    if (job.end != null) return EndLines(job.end, tone)
    SxmicSyncText.reason(job.state, job.reason)?.let { SxmicStatusLine(stringResource(it), tone) }
    if (!job.state.isOpen) return
    if (job.reconnecting) SxmicStatusLine(stringResource(R.string.sxmic_reconnecting), SxmicTone.Normal)
    val position = job.queuePosition
    if (position != null && position > 0) {
        SxmicStatusLine(
            pluralStringResource(R.plurals.sxmic_phase_queued_position, position, position),
            SxmicTone.Normal,
        )
    } else {
        val pause = SxmicSyncText.computePause(job)
        // The pause takes the place of the phase, except for "All songs received. You can disconnect."
        if (pause == null || job.phase == PHASE_COMPUTING) {
            SxmicSyncText.phase(job.phase)?.let { SxmicStatusLine(stringResource(it), SxmicTone.Normal) }
        }
        pause?.let { SxmicStatusLine(stringResource(it), SxmicTone.Normal) }
    }
    if (job.songsTotal > 0) {
        SxmicStatusLine(
            pluralStringResource(
                R.plurals.sxmic_progress_songs,
                job.songsTotal.toQuantity(),
                job.songsDone,
                job.songsTotal,
            ),
            SxmicTone.Normal,
        )
        SxmicStatusLine(
            stringResource(
                R.string.sxmic_progress_bytes,
                Formatter.formatShortFileSize(context, job.bytesDone),
                Formatter.formatShortFileSize(context, job.bytesTotal),
            ),
            SxmicTone.Normal,
        )
        if (job.bytesTotal > 0) SxmicProgressBar(job.bytesDone.toFloat() / job.bytesTotal)
    }
    if (job.vectorsTotal > 0) {
        SxmicStatusLine(
            pluralStringResource(
                R.plurals.sxmic_progress_vectors,
                job.vectorsTotal.toQuantity(),
                job.vectorsAcked,
                job.vectorsTotal,
            ),
            SxmicTone.Normal,
        )
        if (job.songsTotal == 0L) SxmicProgressBar(job.vectorsAcked.toFloat() / job.vectorsTotal)
    }
}

/** What the transaction says below its state. */
@Composable
private fun EndLines(end: SxmicTransactionRow, tone: SxmicTone) {
    SxmicStatusLine(sxmicResultText(end), SxmicTone.Normal)
    SxmicTransactionText.reason(end)?.let { SxmicStatusLine(stringResource(it), tone) }
}

/** RestoreScreen's determinate bar: TextSecondary on a Hairline track, small shape, no stop indicator. */
@Composable
private fun SxmicProgressBar(fraction: Float) {
    LinearProgressIndicator(
        progress = { fraction.coerceIn(0f, 1f) },
        modifier = Modifier
            .padding(horizontal = Spacing.HorizontalPadding, vertical = Spacing.sm)
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small),
        color = TextSecondary,
        trackColor = Hairline,
        drawStopIndicator = {},
    )
}

private const val PHASE_COMPUTING = "computing"

private fun Long.toQuantity(): Int = coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
