package com.v1per.synthx.ui.screens.sxmic

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.v1per.synthx.R
import com.v1per.synthx.ui.components.SynthXAlertDialog
import com.v1per.synthx.ui.components.SynthXButtonWidth
import com.v1per.synthx.ui.components.SynthXDestructiveButton
import com.v1per.synthx.ui.components.SynthXPrimaryButton
import com.v1per.synthx.ui.components.SynthXSecondaryButton

/**
 * Shown before the system prompt for the local network permission (Android 17 and later only), in the shape of
 * NotificationRationaleDialog. Continue leads to the system prompt, which carries the real choice.
 */
@Composable
internal fun SxmicPermissionRationaleDialog(visible: Boolean, onContinue: () -> Unit, onDismiss: () -> Unit) {
    if (!visible) return
    SynthXAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.sxmic_permission_title)) },
        text = { Text(stringResource(R.string.sxmic_permission_message)) },
        confirmButton = {
            SynthXPrimaryButton(onClick = onContinue, width = SynthXButtonWidth.Dialog) {
                Text(stringResource(R.string.action_continue))
            }
        },
        dismissButton = {
            SynthXSecondaryButton(onClick = onDismiss, width = SynthXButtonWidth.Dialog) {
                Text(stringResource(R.string.sxmic_permission_not_now))
            }
        },
    )
}

/** Confirms unpairing [computer] (null: nothing asked), in the shape of the app's delete confirmations (Destructive confirm, Secondary cancel). */
@Composable
internal fun SxmicUnpairDialog(computer: String?, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    if (computer == null) return
    SynthXAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.sxmic_unpair_title, computer)) },
        text = { Text(stringResource(R.string.sxmic_unpair_message, computer)) },
        confirmButton = {
            SynthXDestructiveButton(onClick = onConfirm, width = SynthXButtonWidth.Dialog) {
                Text(stringResource(R.string.sxmic_action_unpair))
            }
        },
        dismissButton = {
            SynthXSecondaryButton(onClick = onDismiss, width = SynthXButtonWidth.Dialog) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}
