package com.v1per.synthx.ui.screens.sxmic

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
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
import com.v1per.synthx.ui.screens.librarymanagement.SectionHeader
import com.v1per.synthx.ui.theme.Hairline
import com.v1per.synthx.ui.theme.Spacing
import com.v1per.synthx.ui.theme.Strokes
import com.v1per.synthx.ui.theme.TextPrimary
import com.v1per.synthx.ui.theme.TextSecondary
import com.v1per.synthx.ui.theme.TextTertiary

/** The typed-code pairing form: the PC's address, the code, and Pair (with Cancel when pairing again). */
@Composable
internal fun SxmicPairForm(
    address: String,
    code: String,
    isPairing: Boolean,
    @StringRes formError: Int?,
    @StringRes notice: Int?,
    showCancel: Boolean,
    onAddressChange: (String) -> Unit,
    onCodeChange: (String) -> Unit,
    onPair: () -> Unit,
    onCancel: () -> Unit,
) {
    HorizontalDivider(thickness = Strokes.Hairline, color = Hairline)
    SectionHeader(title = stringResource(R.string.sxmic_section_pair))
    notice?.let { SxmicStatusLine(text = stringResource(it), tone = SxmicTone.Normal) }
    SxmicStatusLine(text = stringResource(R.string.sxmic_hint), tone = SxmicTone.Normal)
    Column(
        modifier = Modifier.padding(horizontal = Spacing.HorizontalPadding, vertical = Spacing.sm),
        verticalArrangement = Arrangement.spacedBy(Spacing.ItemSpacing),
    ) {
        SxmicTextField(
            value = address,
            onValueChange = onAddressChange,
            label = stringResource(R.string.sxmic_address_label),
            placeholder = stringResource(R.string.sxmic_address_placeholder),
            enabled = !isPairing,
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.None,
                autoCorrectEnabled = false,
                keyboardType = KeyboardType.Uri,
                imeAction = ImeAction.Next,
            ),
        )
        SxmicTextField(
            value = code,
            onValueChange = onCodeChange,
            label = stringResource(R.string.sxmic_code_label),
            placeholder = stringResource(R.string.sxmic_code_placeholder),
            enabled = !isPairing,
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.Characters,
                autoCorrectEnabled = false,
                keyboardType = KeyboardType.Ascii,
                imeAction = ImeAction.Done,
            ),
            keyboardActions = KeyboardActions(onDone = { onPair() }),
        )
    }
    formError?.let { LoadErrorText(message = stringResource(it), modifier = Modifier.fillMaxWidth()) }
    if (isPairing) {
        LoadingIndicator(modifier = Modifier.padding(vertical = Spacing.sm))
        SxmicStatusLine(text = stringResource(R.string.sxmic_pairing), tone = SxmicTone.Normal)
    }
    val pairButton: @Composable () -> Unit = {
        SynthXPrimaryButton(onClick = onPair, width = SynthXButtonWidth.Standard, enabled = !isPairing) {
            Text(stringResource(R.string.sxmic_action_pair))
        }
    }
    if (showCancel) {
        SynthXButtonPair(
            primary = pairButton,
            secondary = {
                SynthXSecondaryButton(onClick = onCancel, width = SynthXButtonWidth.Standard, enabled = !isPairing) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
            modifier = Modifier.padding(horizontal = Spacing.HorizontalPadding, vertical = Spacing.sm),
        )
    } else {
        Column(modifier = Modifier.padding(horizontal = Spacing.HorizontalPadding, vertical = Spacing.sm)) {
            pairButton()
        }
    }
}

/** A single-line field styled like TypedConfirmationField: TextSecondary focus border, TextPrimary cursor and text. */
@Composable
internal fun SxmicTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    placeholder: String,
    enabled: Boolean,
    keyboardOptions: KeyboardOptions,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        enabled = enabled,
        label = { Text(text = label, color = TextSecondary) },
        placeholder = { Text(text = placeholder, color = TextTertiary) },
        singleLine = true,
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
        modifier = Modifier.fillMaxWidth(),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = TextSecondary,
            cursorColor = TextPrimary,
            focusedTextColor = TextPrimary,
            unfocusedTextColor = TextPrimary,
        ),
        shape = MaterialTheme.shapes.small,
    )
}
