package com.v1per.synthx.ui.screens.sxmic

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import com.v1per.synthx.R
import com.v1per.synthx.ui.components.LoadErrorText
import com.v1per.synthx.ui.components.LoadingIndicator
import com.v1per.synthx.ui.components.SynthXButtonPair
import com.v1per.synthx.ui.components.SynthXButtonWidth
import com.v1per.synthx.ui.components.SynthXPrimaryButton
import com.v1per.synthx.ui.components.SynthXSecondaryButton
import com.v1per.synthx.ui.theme.Spacing

/**
 * The paired PC's new address (the PC moved to another IP or port). Save first pings the PC there with the pinned
 * certificate and the device key; only an answer from the same PC saves it.
 */
@Composable
internal fun SxmicAddressForm(
    address: String,
    verifying: Boolean,
    @StringRes error: Int?,
    onAddressChange: (String) -> Unit,
    onSave: () -> Unit,
    onCancel: () -> Unit,
) {
    Column(modifier = Modifier.padding(horizontal = Spacing.HorizontalPadding, vertical = Spacing.sm)) {
        SxmicTextField(
            value = address,
            onValueChange = onAddressChange,
            label = stringResource(R.string.sxmic_address_new_label),
            placeholder = stringResource(R.string.sxmic_address_placeholder),
            enabled = !verifying,
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.None,
                autoCorrectEnabled = false,
                keyboardType = KeyboardType.Uri,
                imeAction = ImeAction.Done,
            ),
            keyboardActions = KeyboardActions(onDone = { onSave() }),
        )
    }
    error?.let { LoadErrorText(message = stringResource(it), modifier = Modifier.fillMaxWidth()) }
    if (verifying) {
        LoadingIndicator(modifier = Modifier.padding(vertical = Spacing.sm))
        SxmicStatusLine(text = stringResource(R.string.sxmic_address_verifying), tone = SxmicTone.Normal)
    }
    SynthXButtonPair(
        primary = {
            SynthXPrimaryButton(onClick = onSave, width = SynthXButtonWidth.Standard, enabled = !verifying) {
                Text(stringResource(R.string.sxmic_action_save_address))
            }
        },
        secondary = {
            SynthXSecondaryButton(onClick = onCancel, width = SynthXButtonWidth.Standard, enabled = !verifying) {
                Text(stringResource(R.string.action_cancel))
            }
        },
        modifier = Modifier.padding(horizontal = Spacing.HorizontalPadding, vertical = Spacing.sm),
    )
}
