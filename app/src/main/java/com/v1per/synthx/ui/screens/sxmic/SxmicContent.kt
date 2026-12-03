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
import com.v1per.synthx.ui.components.SynthXSecondaryButton
import com.v1per.synthx.ui.theme.Error
import com.v1per.synthx.ui.theme.Hairline
import com.v1per.synthx.ui.theme.Spacing
import com.v1per.synthx.ui.theme.Strokes
import com.v1per.synthx.ui.theme.TextPrimary
import com.v1per.synthx.ui.theme.TextSecondary

/** The sync section's callbacks (the dialogs' own are passed to them by the screen). */
internal class SxmicSyncActions(val onStop: () -> Unit, val onReopenResume: () -> Unit, val onReopenPrompt: () -> Unit)

/**
 * The whole page from plain values: the paired PC (if any) with its sync section, then the pairing form when it is
 * open.
 */
@Composable
internal fun SxmicContent(
    state: SxmicUiState,
    address: String,
    code: String,
    onAddressChange: (String) -> Unit,
    onCodeChange: (String) -> Unit,
    onPair: () -> Unit,
    onPairAgain: () -> Unit,
    onCancelPairAgain: () -> Unit,
    onUnpair: () -> Unit,
    onOpenAppSettings: () -> Unit,
    addressEdit: SxmicAddressEdit,
    sync: SxmicSyncUiState,
    syncActions: SxmicSyncActions,
) {
    Column {
        if (state.loading) {
            LoadingIndicator()
            return@Column
        }
        state.transientMessage?.let { SxmicStatusLine(text = stringResource(it), tone = SxmicTone.Normal) }
        state.paired?.let { paired ->
            SxmicPairedSection(
                paired = paired,
                connection = state.connection,
                connectionError = state.connectionError,
                lastContactMillis = state.lastContactMillis,
                pairAgainOpen = state.pairAgainOpen,
                address = addressEdit,
                onPairAgain = onPairAgain,
                onUnpair = onUnpair,
            )
            SxmicJobSection(
                state = sync,
                onStop = syncActions.onStop,
                onResume = syncActions.onReopenResume,
                onAnswer = syncActions.onReopenPrompt,
            )
        }
        val permissionBlocked = state.permission == SxmicPermissionState.Denied ||
            (state.paired != null && state.connection == SxmicConnection.PermissionNeeded)
        if (permissionBlocked) SxmicPermissionDenied(onOpenAppSettings = onOpenAppSettings)
        if (state.formVisible) {
            SxmicPairForm(
                address = address,
                code = code,
                isPairing = state.isPairing,
                formError = state.formError,
                notice = state.notice,
                showCancel = state.paired != null,
                onAddressChange = onAddressChange,
                onCodeChange = onCodeChange,
                onPair = onPair,
                onCancel = onCancelPairAgain,
            )
        }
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
