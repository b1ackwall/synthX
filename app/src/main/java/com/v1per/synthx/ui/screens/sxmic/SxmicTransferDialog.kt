package com.v1per.synthx.ui.screens.sxmic

import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import com.v1per.synthx.R
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import com.v1per.synthx.data.sxmic.SxmicTransferMode
import com.v1per.synthx.ui.components.SynthXAlertDialog
import com.v1per.synthx.ui.components.SynthXButtonWidth
import com.v1per.synthx.ui.components.SynthXPrimaryButton
import com.v1per.synthx.ui.components.SynthXSecondaryButton
import com.v1per.synthx.ui.theme.Spacing

/**
 * The one Accept / Decline prompt of a transfer or deliver request (PROTOCOL.md 7.3): the mode, the song count and
 * the size, or the number of results. Accept is Primary, Decline Secondary. Dismissing it only hides it: the page
 * keeps an Answer request button.
 */
@Composable
internal fun SxmicTransferDialog(
    prompt: SxmicTransferPrompt?,
    visible: Boolean,
    busy: Boolean,
    onAccept: () -> Unit,
    onDecline: () -> Unit,
    onDismiss: () -> Unit,
) {
    if (prompt == null || !visible) return
    val deliver = prompt.kind == SxmicRequestKind.DELIVER
    SynthXAlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(
                    if (deliver) R.string.sxmic_prompt_deliver_title else R.string.sxmic_prompt_transfer_title,
                ),
            )
        },
        text = { PromptText(prompt, deliver) },
        confirmButton = {
            SynthXPrimaryButton(onClick = onAccept, width = SynthXButtonWidth.Dialog, enabled = !busy) {
                Text(stringResource(R.string.sxmic_action_accept))
            }
        },
        dismissButton = {
            SynthXSecondaryButton(onClick = onDecline, width = SynthXButtonWidth.Dialog, enabled = !busy) {
                Text(stringResource(R.string.sxmic_action_decline))
            }
        },
    )
}

@Composable
private fun PromptText(prompt: SxmicTransferPrompt, deliver: Boolean) {
    val context = LocalContext.current
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        if (!deliver) {
            val songs = prompt.songs.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
            val size = Formatter.formatShortFileSize(context, prompt.bytes)
            val text = if (prompt.mode == SxmicTransferMode.STREAM) {
                R.plurals.sxmic_prompt_transfer_stream
            } else {
                R.plurals.sxmic_prompt_transfer_download
            }
            Text(pluralStringResource(text, songs, songs, size))
        }
        if (prompt.vectors > 0 || deliver) {
            val vectors = prompt.vectors.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
            Text(pluralStringResource(R.plurals.sxmic_prompt_vectors, vectors, vectors))
        }
    }
}
