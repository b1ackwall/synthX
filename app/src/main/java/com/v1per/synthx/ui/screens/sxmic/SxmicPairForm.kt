package com.v1per.synthx.ui.screens.sxmic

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
import com.v1per.synthx.data.sxmic.SxmicFoundComputer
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

/** The form's texts and callbacks, passed down as one value. */
internal class SxmicFormFields(
    val address: String,
    val code: String,
    val onAddressChange: (String) -> Unit,
    val onCodeChange: (String) -> Unit,
    val onChoose: (SxmicFoundComputer) -> Unit,
    val onEnterAddress: () -> Unit,
    val onAllowSearch: () -> Unit,
    val onSubmit: () -> Unit,
    val onCancel: () -> Unit,
)

/**
 * Add computer: one that was found on the network or a typed address first, and the code only once the computer there
 * turned out to need one. The address stays editable until then.
 */
@Composable
internal fun SxmicPairForm(
    state: SxmicFormState,
    fields: SxmicFormFields,
    permission: SxmicPermissionState,
    showCancel: Boolean,
    enabled: Boolean,
) {
    HorizontalDivider(thickness = Strokes.Hairline, color = Hairline)
    SectionHeader(title = stringResource(R.string.sxmic_section_add))
    if (state.step == SxmicFormStep.FIND) {
        SxmicFoundList(state, fields, permission, showCancel, enabled)
    } else {
        TypedForm(state, fields, showCancel, enabled)
    }
}

/** What the last step came to, or that it runs. */
@Composable
internal fun SxmicFormStatus(state: SxmicFormState) {
    state.error?.let { LoadErrorText(message = stringResource(it), modifier = Modifier.fillMaxWidth()) }
    if (state.busy) {
        LoadingIndicator(modifier = Modifier.padding(vertical = Spacing.sm))
        val text = if (state.codeStep) R.string.sxmic_pairing else R.string.sxmic_address_checking
        SxmicStatusLine(text = stringResource(text), tone = SxmicTone.Normal)
    }
}

@Composable
private fun TypedForm(state: SxmicFormState, fields: SxmicFormFields, showCancel: Boolean, enabled: Boolean) {
    state.rejectedBy?.let { SxmicStatusLine(stringResource(R.string.sxmic_key_rejected, it), SxmicTone.Normal) }
    val hint = if (state.codeStep) R.string.sxmic_code_hint else R.string.sxmic_address_hint
    SxmicStatusLine(text = stringResource(hint), tone = SxmicTone.Normal)
    Column(
        modifier = Modifier.padding(horizontal = Spacing.HorizontalPadding, vertical = Spacing.sm),
        verticalArrangement = Arrangement.spacedBy(Spacing.ItemSpacing),
    ) {
        SxmicTextField(
            value = fields.address,
            onValueChange = fields.onAddressChange,
            label = stringResource(R.string.sxmic_address_label),
            placeholder = stringResource(R.string.sxmic_address_placeholder),
            enabled = !state.busy && !state.codeStep,
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.None,
                autoCorrectEnabled = false,
                keyboardType = KeyboardType.Uri,
                imeAction = ImeAction.Done,
            ),
            keyboardActions = KeyboardActions(onDone = { fields.onSubmit() }),
        )
        if (state.codeStep) {
            SxmicTextField(
                value = fields.code,
                onValueChange = fields.onCodeChange,
                label = stringResource(R.string.sxmic_code_label),
                placeholder = stringResource(R.string.sxmic_code_placeholder),
                enabled = !state.busy,
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.Characters,
                    autoCorrectEnabled = false,
                    keyboardType = KeyboardType.Ascii,
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(onDone = { fields.onSubmit() }),
            )
        }
    }
    SxmicFormStatus(state)
    val submitButton: @Composable () -> Unit = {
        SynthXPrimaryButton(
            onClick = fields.onSubmit,
            width = SynthXButtonWidth.Standard,
            enabled = enabled && !state.busy,
        ) {
            Text(stringResource(if (state.codeStep) R.string.sxmic_action_pair else R.string.action_continue))
        }
    }
    if (showCancel) {
        SynthXButtonPair(
            primary = submitButton,
            secondary = {
                SynthXSecondaryButton(
                    onClick = fields.onCancel,
                    width = SynthXButtonWidth.Standard,
                    enabled = !state.busy,
                ) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
            modifier = Modifier.padding(horizontal = Spacing.HorizontalPadding, vertical = Spacing.sm),
        )
    } else {
        Column(modifier = Modifier.padding(horizontal = Spacing.HorizontalPadding, vertical = Spacing.sm)) {
            submitButton()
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
