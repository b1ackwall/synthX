package com.v1per.synthx.ui.screens.sxmic

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.v1per.synthx.R
import com.v1per.synthx.data.sxmic.SxmicPlayService
import com.v1per.synthx.data.sxmic.sync.SxmicPlaySongEntity
import com.v1per.synthx.data.sxmic.sync.SxmicLine
import com.v1per.synthx.ui.theme.TextPrimary

/** The details of a delivery of plays or an undo: its numbers per service, the other of the two, then every song. */
@Composable
internal fun SxmicPlayTransactionDetails(
    row: SxmicTransactionRow,
    details: SxmicPlayDetails,
    actions: SxmicTransactionActions,
) {
    SxmicPlayTransactionText.nothingDone(row)?.let { SxmicSmallText(stringResource(it)) }
    if (row.plays?.added != null) SxmicPlayTransactionText.result(row)?.let { SxmicSmallText(it.text()) }
    SxmicPlayService.entries.forEach { service ->
        val plays = details.services.firstOrNull { it.service == service.wire } ?: return@forEach
        SxmicPlayTransactionText.service(plays, stringResource(sxmicServiceName(service)))
            ?.let { SxmicSmallText(it.text()) }
    }
    (details.linkedAt ?: row.plays?.deliveredAt)?.let {
        SxmicSmallText(stringResource(SxmicPlayTransactionText.link(row), sxmicWhen(LocalContext.current, it)))
    }
    if (details.services.isEmpty()) return
    val songs = details.songs
    if (songs == null) {
        SxmicSecondaryAction(stringResource(R.string.sxmic_job_songs_show), onClick = actions.onToggleSongs)
        return
    }
    songs.forEach { (id, rows) -> key(id) { PlaySong(rows) } }
    if (details.moreSongs) {
        SxmicSecondaryAction(stringResource(R.string.sxmic_transactions_more), onClick = actions.onMoreSongs)
    }
    SxmicSecondaryAction(stringResource(R.string.sxmic_job_songs_hide), onClick = actions.onToggleSongs)
}

@Composable
private fun PlaySong(rows: List<SxmicPlaySongEntity>) {
    Column {
        val song = rows.first()
        Text(
            text = listOfNotNull(song.title, song.artist?.ifBlank { null }).joinToString(" · ")
                .ifBlank { stringResource(R.string.sxmic_job_song_unknown) },
            style = MaterialTheme.typography.bodyMedium,
            color = TextPrimary,
        )
        val parts = SxmicPlayService.entries.mapNotNull { service ->
            val plays = rows.firstOrNull { it.service == service.wire } ?: return@mapNotNull null
            SxmicPlayTransactionText.service(plays, stringResource(sxmicServiceName(service)))
        }
        SxmicSmallText(parts.map { it.text() }.joinToString(" · "))
    }
}
