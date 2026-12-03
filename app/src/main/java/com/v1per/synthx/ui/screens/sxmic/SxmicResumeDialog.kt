package com.v1per.synthx.ui.screens.sxmic

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.v1per.synthx.R
import com.v1per.synthx.ui.components.SynthXAlertDialog
import com.v1per.synthx.ui.components.SynthXButtonWidth
import com.v1per.synthx.ui.components.SynthXPrimaryButton
import com.v1per.synthx.ui.components.SynthXSecondaryButton

/**
 * "Resume transfer?" (PROTOCOL.md 10.4), shown once per visit for a request paused by this phone (time limit, PC
 * unreachable, Stop, restart) or a service that stopped after errors. Not now leaves a Resume transfer button.
 */
@Composable
internal fun SxmicResumeDialog(
    offer: SxmicResumeOffer?,
    visible: Boolean,
    busy: Boolean,
    onResume: () -> Unit,
    onDismiss: () -> Unit,
) {
    if (offer == null || !visible) return
    val message = offer.reason?.let { SxmicSyncText.pause(it.wire) } ?: R.string.sxmic_stopped_on_error
    SynthXAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.sxmic_resume_title)) },
        text = { Text(stringResource(message) + "\n\n" + stringResource(R.string.sxmic_resume_restart_message)) },
        confirmButton = {
            SynthXPrimaryButton(onClick = onResume, width = SynthXButtonWidth.Dialog, enabled = !busy) {
                Text(stringResource(R.string.sxmic_action_resume))
            }
        },
        dismissButton = {
            SynthXSecondaryButton(onClick = onDismiss, width = SynthXButtonWidth.Dialog) {
                Text(stringResource(R.string.sxmic_action_not_now))
            }
        },
    )
}
