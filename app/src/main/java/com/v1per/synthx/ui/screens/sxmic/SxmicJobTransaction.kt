package com.v1per.synthx.ui.screens.sxmic

import android.text.format.Formatter
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import com.v1per.synthx.R
import com.v1per.synthx.data.sxmic.sync.SxmicJobEventEntity
import com.v1per.synthx.data.sxmic.sync.SxmicJobSongEntity
import com.v1per.synthx.data.sxmic.sync.SxmicLine
import com.v1per.synthx.ui.theme.TextPrimary

/** The details of a transfer or delivery: how far it got, its timeline, the songs with a problem, then every song. */
@Composable
internal fun SxmicJobTransactionDetails(
    row: SxmicTransactionRow,
    details: SxmicJobDetails,
    actions: SxmicTransactionActions,
) {
    val size = Formatter.formatShortFileSize(LocalContext.current, row.job?.receivedBytes ?: 0)
    SxmicJobTransactionText.facts(row, size).forEach { SxmicSmallText(it.text()) }
    if (details.events.isNotEmpty()) {
        Heading(stringResource(R.string.sxmic_job_timeline))
        details.events.forEach { TimelineLine(it) }
    }
    val (problems, skipped) = details.problems.partition(SxmicJobTransactionText::isProblem)
    SongList(R.string.sxmic_job_problems, problems, row)
    SongList(R.string.sxmic_job_skipped, skipped, row)
    if (details.events.isEmpty()) return
    val songs = details.songs
    if (songs == null) {
        SxmicSecondaryAction(stringResource(R.string.sxmic_job_songs_show), onClick = actions.onToggleSongs)
        return
    }
    Heading(stringResource(R.string.sxmic_job_songs))
    songs.forEach { key(it.songId) { SongLine(it, row) } }
    if (details.moreSongs) {
        SxmicSecondaryAction(stringResource(R.string.sxmic_transactions_more), onClick = actions.onMoreSongs)
    }
    SxmicSecondaryAction(stringResource(R.string.sxmic_job_songs_hide), onClick = actions.onToggleSongs)
}

@Composable
internal fun SxmicLine.text(): String {
    val values = arguments.toTypedArray()
    return quantity?.let { pluralStringResource(text, it, *values) } ?: stringResource(text, *values)
}

@Composable
private fun TimelineLine(event: SxmicJobEventEntity) {
    val text = stringResource(SxmicJobTransactionText.event(event) ?: return)
    val said = if (event.times > 1) {
        pluralStringResource(R.plurals.sxmic_job_event_times, event.times, text, event.times)
    } else {
        text
    }
    SxmicSmallText("${sxmicMoment(LocalContext.current, event.at)}  $said")
}

@Composable
private fun SongList(title: Int, songs: List<SxmicJobSongEntity>, row: SxmicTransactionRow) {
    if (songs.isEmpty()) return
    Heading(stringResource(title, songs.size))
    songs.forEach { key(it.songId) { SongLine(it, row) } }
}

@Composable
private fun SongLine(song: SxmicJobSongEntity, row: SxmicTransactionRow) {
    Column {
        val name = listOfNotNull(song.title, song.artist?.ifBlank { null }).joinToString(" · ")
        Text(
            text = name.ifBlank { stringResource(R.string.sxmic_job_song_unknown) },
            style = MaterialTheme.typography.bodyMedium,
            color = TextPrimary,
        )
        SxmicSmallText(stringResource(SxmicJobTransactionText.song(song, over = row.state.isOver)))
    }
}

@Composable
private fun Heading(text: String) {
    Text(text = text, style = MaterialTheme.typography.labelLarge, color = TextPrimary)
}
