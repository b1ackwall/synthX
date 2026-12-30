package com.v1per.synthx.ui.screens.sxmic

import android.text.format.Formatter
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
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
import com.v1per.synthx.ui.theme.Error
import com.v1per.synthx.ui.theme.Spacing
import com.v1per.synthx.ui.theme.TextPrimary
import com.v1per.synthx.ui.theme.TextTertiary

/** What answering a prompt can do, in the popup and on the page. */
internal data class SxmicPromptActions(
    val onAccept: () -> Unit,
    val onDecline: () -> Unit,
    val onAlwaysAllowChange: (Boolean) -> Unit,
)

/**
 * The popup for a transfer, deliver, metadata, history or history_undo request (PROTOCOL.md 7.3, 7.16, 7.17 and
 * 10.11), over any screen: who asks, what for, Accept (Primary) and Decline (Secondary). It stays open with its buttons
 * off while the answer is on its way, and says why one did not arrive. [onLater]: Back or a tap outside.
 */
@Composable
internal fun SxmicTransferDialog(
    prompt: SxmicTransferPrompt,
    busy: Boolean,
    alwaysAllow: Boolean,
    @StringRes error: Int?,
    actions: SxmicPromptActions,
    onLater: () -> Unit,
) {
    SynthXAlertDialog(
        onDismissRequest = onLater,
        title = { Text(sxmicPromptTitle(prompt)) },
        text = {
            // The library information's text is long: it scrolls, so the buttons stay on small screens.
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(Spacing.sm),
            ) {
                SxmicPromptBody(prompt, alwaysAllow, enabled = !busy, actions.onAlwaysAllowChange)
                error?.let { Text(stringResource(it), color = Error) }
            }
        },
        confirmButton = {
            SynthXPrimaryButton(onClick = actions.onAccept, width = SynthXButtonWidth.Dialog, enabled = !busy) {
                Text(stringResource(R.string.sxmic_action_accept))
            }
        },
        dismissButton = {
            SynthXSecondaryButton(onClick = actions.onDecline, width = SynthXButtonWidth.Dialog, enabled = !busy) {
                Text(stringResource(R.string.sxmic_action_decline))
            }
        },
    )
}

/** Accept came after the computer had closed the request. */
@Composable
internal fun SxmicRequestGoneDialog(onDismiss: () -> Unit) {
    SynthXAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.sxmic_request_gone_title)) },
        text = { Text(stringResource(R.string.sxmic_request_gone_message)) },
        confirmButton = {
            SynthXPrimaryButton(onClick = onDismiss, width = SynthXButtonWidth.Dialog) {
                Text(stringResource(R.string.action_ok))
            }
        },
    )
}

/** Who asks and what for: "Send songs to Example PC?". */
@Composable
internal fun sxmicPromptTitle(prompt: SxmicTransferPrompt): String {
    val title = when (prompt.kind) {
        SxmicRequestKind.METADATA -> R.string.sxmic_prompt_metadata_title
        SxmicRequestKind.DELIVER -> R.string.sxmic_prompt_deliver_title
        else -> historyPromptTitle(prompt.kind) ?: R.string.sxmic_prompt_transfer_title
    }
    return stringResource(title, prompt.computer ?: stringResource(R.string.sxmic_the_computer))
}

/**
 * What the request asks for, counts only: the mode, the song count and the size, the number of results, what the
 * library information holds with an "Always allow for this PC" checkbox, or the plays a delivery adds or an undo
 * removes (asked every time, no checkbox).
 */
@Composable
internal fun SxmicPromptBody(
    prompt: SxmicTransferPrompt,
    alwaysAllow: Boolean,
    enabled: Boolean,
    onAlwaysAllowChange: (Boolean) -> Unit,
) {
    when {
        prompt.kind == SxmicRequestKind.METADATA ->
            MetadataPromptText(prompt.ownSongs, alwaysAllow, enabled, onAlwaysAllowChange)

        historyPromptTitle(prompt.kind) != null -> HistoryPromptText(prompt)

        else -> PromptText(prompt, deliver = prompt.kind == SxmicRequestKind.DELIVER)
    }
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
