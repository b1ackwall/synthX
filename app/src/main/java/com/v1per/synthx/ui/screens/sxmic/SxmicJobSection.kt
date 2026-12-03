package com.v1per.synthx.ui.screens.sxmic

import android.text.format.Formatter
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import com.v1per.synthx.R
import com.v1per.synthx.data.sxmic.sync.SxmicLibraryCheckState
import com.v1per.synthx.ui.screens.librarymanagement.SectionHeader
import com.v1per.synthx.ui.theme.Hairline
import com.v1per.synthx.ui.theme.Spacing
import com.v1per.synthx.ui.theme.Strokes
import com.v1per.synthx.ui.theme.TextSecondary

/**
 * The sync section: the open request or the last one's final state, the phase, songs and bytes done, results
 * received, the pause or failure text, and the buttons that apply (Stop, Resume transfer, Answer request). Text
 * only, counts only.
 */
@Composable
internal fun SxmicJobSection(state: SxmicSyncUiState, onStop: () -> Unit, onResume: () -> Unit, onAnswer: () -> Unit) {
    val job = state.job
    val library = state.library
    if (job == null && library == null && state.prompt == null && state.error == null) return
    HorizontalDivider(thickness = Strokes.Hairline, color = Hairline)
    SectionHeader(title = stringResource(R.string.sxmic_section_sync))
    state.error?.let { SxmicStatusLine(stringResource(it), SxmicTone.Failure) }
    library?.let { LibraryLines(it) }
    state.prompt?.let { prompt ->
        SxmicStatusLine(stringResource(SxmicSyncText.kind(prompt.kind)), SxmicTone.Primary)
        SxmicStatusLine(stringResource(R.string.sxmic_state_picked_up), SxmicTone.Normal)
        if (!state.promptDialogVisible) {
            SxmicSecondaryAction(stringResource(R.string.sxmic_action_review_request), onAnswer, enabled = !state.busy)
        }
    }
    job?.let { JobLines(it) }
    when {
        job?.running == true -> SxmicSecondaryAction(stringResource(R.string.sxmic_action_stop), onStop)

        state.resume != null && !state.resumeDialogVisible -> {
            if (state.resume.reason == null) {
                SxmicStatusLine(stringResource(R.string.sxmic_stopped_on_error), SxmicTone.Failure)
            }
            SxmicSecondaryAction(
                stringResource(R.string.sxmic_action_resume_transfer),
                onResume,
                enabled = !state.busy,
            )
        }
    }
}

@Composable
private fun JobLines(job: SxmicJobView) {
    val context = LocalContext.current
    SxmicStatusLine(stringResource(SxmicSyncText.kind(job.kind)), SxmicTone.Primary)
    val tone = if (SxmicSyncText.isFailure(job.state)) SxmicTone.Failure else SxmicTone.Normal
    SxmicStatusLine(stringResource(SxmicSyncText.state(job.state)), tone)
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
        SxmicSyncText.phase(job.phase)?.let { SxmicStatusLine(stringResource(it), SxmicTone.Normal) }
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

@Composable
private fun LibraryLines(check: SxmicLibraryCheckState) {
    SxmicStatusLine(stringResource(R.string.sxmic_kind_library), SxmicTone.Primary)
    when (check) {
        is SxmicLibraryCheckState.Preparing ->
            SxmicStatusLine(stringResource(R.string.sxmic_library_preparing), SxmicTone.Normal)

        is SxmicLibraryCheckState.Sending -> {
            SxmicStatusLine(
                pluralStringResource(R.plurals.sxmic_library_sending, check.total, check.sent, check.total),
                SxmicTone.Normal,
            )
            if (check.total > 0) SxmicProgressBar(check.sent.toFloat() / check.total)
        }

        is SxmicLibraryCheckState.Done -> SxmicStatusLine(
            pluralStringResource(R.plurals.sxmic_library_done, check.summary.entries, check.summary.entries),
            SxmicTone.Normal,
        )

        is SxmicLibraryCheckState.Closed ->
            SxmicStatusLine(stringResource(R.string.sxmic_library_closed), SxmicTone.Normal)

        is SxmicLibraryCheckState.Failed -> {
            SxmicStatusLine(stringResource(R.string.sxmic_library_failed), SxmicTone.Failure)
            check.reported?.let { SxmicStatusLine(stringResource(SxmicSyncText.failure(it.wire)), SxmicTone.Failure) }
            check.failure?.let { SxmicStatusLine(stringResource(SxmicErrorText.forFailure(it)), SxmicTone.Failure) }
        }
    }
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

private fun Long.toQuantity(): Int = coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
