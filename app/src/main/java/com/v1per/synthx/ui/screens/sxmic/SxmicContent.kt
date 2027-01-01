package com.v1per.synthx.ui.screens.sxmic

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.v1per.synthx.R
import com.v1per.synthx.ui.components.LoadingIndicator
import com.v1per.synthx.ui.components.SynthXButtonWidth
import com.v1per.synthx.ui.components.SynthXPrimaryButton
import com.v1per.synthx.ui.components.SynthXSecondaryButton
import com.v1per.synthx.ui.theme.Error
import com.v1per.synthx.ui.theme.Hairline
import com.v1per.synthx.ui.theme.Spacing
import com.v1per.synthx.ui.theme.Strokes
import com.v1per.synthx.ui.theme.TextPrimary
import com.v1per.synthx.ui.theme.TextSecondary

/** The sync section's callbacks (the dialogs' own are passed to them by the screen). */
internal class SxmicSyncActions(
    val onStop: () -> Unit,
    val onCancel: () -> Unit,
    val onReopenResume: () -> Unit,
    val prompt: SxmicPromptActions,
)

/**
 * The whole page from plain values: the computers, the Add computer form while it is open, the sync section, and Unpair
 * and the transactions of the selected computer.
 */
@Composable
internal fun SxmicContent(
    state: SxmicUiState,
    computerActions: SxmicComputerActions,
    form: SxmicFormFields,
    onOpenAppSettings: () -> Unit,
    sync: SxmicSyncUiState,
    syncActions: SxmicSyncActions,
    transactions: SxmicTransactionsUiState,
    transactionActions: SxmicTransactionActions,
) {
    Column {
        if (state.loading) {
            LoadingIndicator()
            return@Column
        }
        HorizontalDivider(thickness = Strokes.Hairline, color = Hairline)
        state.message?.let { SxmicStatusLine(stringResource(it.text, it.computer), SxmicTone.Primary) }
        SxmicComputersSection(state, computerActions)
        val permissionBlocked = state.permission == SxmicPermissionState.Denied ||
            (state.selected != null && state.connection == SxmicConnection.PermissionNeeded)
        if (permissionBlocked) SxmicPermissionDenied(onOpenAppSettings = onOpenAppSettings)
        if (state.formVisible) {
            SxmicPairForm(
                state = state.form,
                fields = form,
                permission = state.permission,
                showCancel = state.form.open,
                enabled = state.lock == null,
            )
        }
        SxmicJobSection(state = sync, actions = syncActions)
        val selected = state.selected
        if (selected != null && state.connection != SxmicConnection.IdentityChanged) {
            HorizontalDivider(thickness = Strokes.Hairline, color = Hairline)
            SxmicSecondaryAction(
                text = stringResource(R.string.sxmic_action_unpair_named, selected.label),
                onClick = computerActions.onUnpair,
                enabled = state.changeable,
            )
        }
        if (selected != null) SxmicTransactionsSection(transactions, transactionActions)
    }
}

@Composable
private fun SxmicPermissionDenied(onOpenAppSettings: () -> Unit) {
    HorizontalDivider(thickness = Strokes.Hairline, color = Hairline)
    SxmicStatusLine(text = stringResource(R.string.sxmic_permission_denied), tone = SxmicTone.Failure)
    SxmicSecondaryAction(text = stringResource(R.string.sxmic_open_app_settings), onClick = onOpenAppSettings)
}

internal enum class SxmicTone { Primary, Normal, Failure }

/** One line of status text. Text only (no colour of its own): Error for failures, never Accent. */
@Composable
internal fun SxmicStatusLine(text: String, tone: SxmicTone) {
    Text(
        text = text,
        style = if (tone ==
            SxmicTone.Primary
        ) {
            MaterialTheme.typography.bodyLarge
        } else {
            MaterialTheme.typography.bodyMedium
        },
        color = when (tone) {
            SxmicTone.Primary -> TextPrimary
            SxmicTone.Normal -> TextSecondary
            SxmicTone.Failure -> Error
        },
        modifier = Modifier.padding(horizontal = Spacing.HorizontalPadding, vertical = Spacing.xs),
    )
}

@Composable
internal fun SxmicPrimaryAction(text: String, onClick: () -> Unit, enabled: Boolean = true) {
    SynthXPrimaryButton(
        onClick = onClick,
        width = SynthXButtonWidth.Standard,
        enabled = enabled,
        modifier = Modifier.padding(horizontal = Spacing.HorizontalPadding, vertical = Spacing.sm),
    ) {
        Text(text)
    }
}

@Composable
internal fun SxmicSecondaryAction(text: String, onClick: () -> Unit, enabled: Boolean = true) {
    SynthXSecondaryButton(
        onClick = onClick,
        width = SynthXButtonWidth.Standard,
        enabled = enabled,
        modifier = Modifier.padding(horizontal = Spacing.HorizontalPadding, vertical = Spacing.sm),
    ) {
        Text(text)
    }
}
