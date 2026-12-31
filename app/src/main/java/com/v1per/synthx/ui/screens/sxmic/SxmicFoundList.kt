package com.v1per.synthx.ui.screens.sxmic

import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import com.v1per.synthx.R
import com.v1per.synthx.ui.components.SynthXButtonPair
import com.v1per.synthx.ui.components.SynthXButtonWidth
import com.v1per.synthx.ui.components.SynthXSecondaryButton
import com.v1per.synthx.ui.theme.Spacing
import com.v1per.synthx.ui.theme.TextPrimary
import com.v1per.synthx.ui.theme.TextSecondary

/** The first step of Add computer: the computers on the network that are not saved yet, by address. */
@Composable
internal fun SxmicFoundList(
    state: SxmicFormState,
    fields: SxmicFormFields,
    permission: SxmicPermissionState,
    showCancel: Boolean,
    enabled: Boolean,
) {
    SxmicStatusLine(stringResource(R.string.sxmic_find_hint), SxmicTone.Normal)
    when (permission) {
        SxmicPermissionState.NotRequired, SxmicPermissionState.Granted -> {
            SxmicStatusLine(stringResource(R.string.sxmic_found_title), SxmicTone.Primary)
            state.found.forEach { computer ->
                FoundRow(computer.endpoints.first().display, enabled && !state.busy) { fields.onChoose(computer) }
            }
            if (state.found.isEmpty()) {
                SxmicStatusLine(stringResource(R.string.sxmic_found_none), SxmicTone.Normal)
            }
        }

        SxmicPermissionState.NotGranted -> {
            SxmicStatusLine(stringResource(R.string.sxmic_found_permission), SxmicTone.Normal)
            SxmicPrimaryAction(stringResource(R.string.sxmic_action_allow), fields.onAllowSearch)
        }

        // The page offers the app settings.
        SxmicPermissionState.Denied ->
            SxmicStatusLine(stringResource(R.string.sxmic_found_permission), SxmicTone.Normal)
    }
    SxmicFormStatus(state)
    if (!showCancel) {
        SxmicSecondaryAction(stringResource(R.string.sxmic_action_enter_address), fields.onEnterAddress, !state.busy)
        return
    }
    SynthXButtonPair(
        primary = { FormButton(R.string.sxmic_action_enter_address, fields.onEnterAddress, !state.busy) },
        secondary = { FormButton(R.string.action_cancel, fields.onCancel, !state.busy) },
        modifier = Modifier.padding(horizontal = Spacing.HorizontalPadding, vertical = Spacing.sm),
    )
}

@Composable
private fun FormButton(@StringRes text: Int, onClick: () -> Unit, enabled: Boolean) {
    SynthXSecondaryButton(onClick = onClick, width = SynthXButtonWidth.Standard, enabled = enabled) {
        Text(stringResource(text))
    }
}

@Composable
private fun FoundRow(address: String, enabled: Boolean, onClick: () -> Unit) {
    Box(
        contentAlignment = Alignment.CenterStart,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(
                enabled = enabled,
                interactionSource = remember { MutableInteractionSource() },
                indication = ripple(color = TextSecondary),
                role = Role.Button,
                onClick = onClick,
            )
            .heightIn(min = Spacing.xxl)
            .padding(horizontal = Spacing.HorizontalPadding, vertical = Spacing.sm),
    ) {
        Text(address, style = MaterialTheme.typography.bodyLarge, color = if (enabled) TextPrimary else TextSecondary)
    }
}
