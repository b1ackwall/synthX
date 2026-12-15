package com.v1per.synthx.ui.screens.sxmic

import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import com.v1per.synthx.R
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import com.v1per.synthx.data.sxmic.SxmicTransferMode
import com.v1per.synthx.ui.components.SynthXAlertDialog
import com.v1per.synthx.ui.components.SynthXButtonWidth
import com.v1per.synthx.ui.components.SynthXPrimaryButton
import com.v1per.synthx.ui.components.SynthXSecondaryButton
import com.v1per.synthx.ui.theme.Background
import com.v1per.synthx.ui.theme.Spacing
import com.v1per.synthx.ui.theme.TextPrimary
import com.v1per.synthx.ui.theme.TextTertiary

/**
 * The one Accept / Decline prompt of a transfer, deliver, metadata, history or history_undo request (PROTOCOL.md
 * 7.3, 7.16, 7.17 and 10.11): the mode, the song count and the size, the number of results, what the library
 * information holds and how many songs it covers with an "Always allow for this PC" checkbox, or the plays a delivery
 * adds or an undo removes (asked every time, no checkbox). Accept is Primary, Decline Secondary. Dismissing it only
 * hides it: the page keeps an Answer request button.
 */
@Composable
internal fun SxmicTransferDialog(
    prompt: SxmicTransferPrompt?,
    visible: Boolean,
    busy: Boolean,
    alwaysAllow: Boolean,
    onAlwaysAllowChange: (Boolean) -> Unit,
    onAccept: () -> Unit,
    onDecline: () -> Unit,
    onDismiss: () -> Unit,
) {
    if (prompt == null || !visible) return
    val deliver = prompt.kind == SxmicRequestKind.DELIVER
    val metadata = prompt.kind == SxmicRequestKind.METADATA
    val history = historyPromptTitle(prompt.kind)
    SynthXAlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(
                    when {
                        metadata -> R.string.sxmic_prompt_metadata_title
                        history != null -> history
                        deliver -> R.string.sxmic_prompt_deliver_title
                        else -> R.string.sxmic_prompt_transfer_title
                    },
                ),
            )
        },
        text = {
            if (metadata) {
                MetadataPromptText(prompt.ownSongs, alwaysAllow, enabled = !busy, onAlwaysAllowChange)
            } else if (history != null) {
                HistoryPromptText(prompt)
            } else {
                PromptText(prompt, deliver)
            }
        },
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

/**
 * PROTOCOL.md 10.11's text, with the phone's own song count, and the "Always allow for this PC" checkbox. It says
 * covers are sent as stored and never says that file names stay on the phone.
 */
@Composable
private fun MetadataPromptText(
    ownSongs: Int?,
    alwaysAllow: Boolean,
    enabled: Boolean,
    onAlwaysAllowChange: (Boolean) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        Text(
            if (ownSongs != null) {
                pluralStringResource(R.plurals.sxmic_prompt_metadata, ownSongs, ownSongs)
            } else {
                stringResource(R.string.sxmic_prompt_metadata_uncounted)
            },
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .toggleable(
                    value = alwaysAllow,
                    enabled = enabled,
                    role = Role.Checkbox,
                    onValueChange = onAlwaysAllowChange,
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
        ) {
            // The row is the toggle; the box only shows its state. Off the Accent, which is reserved elsewhere.
            Checkbox(
                checked = alwaysAllow,
                onCheckedChange = null,
                enabled = enabled,
                colors = CheckboxDefaults.colors(
                    checkedColor = TextPrimary,
                    uncheckedColor = TextTertiary,
                    checkmarkColor = Background,
                ),
            )
            Text(stringResource(R.string.sxmic_prompt_always_allow))
        }
    }
}
