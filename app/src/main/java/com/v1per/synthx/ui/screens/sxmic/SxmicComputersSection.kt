package com.v1per.synthx.ui.screens.sxmic

import android.text.format.DateUtils
import androidx.annotation.StringRes
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import com.v1per.synthx.R
import com.v1per.synthx.data.sxmic.FileSxmicComputerStore
import com.v1per.synthx.data.sxmic.sync.SxmicLock
import com.v1per.synthx.ui.components.SynthXButtonPair
import com.v1per.synthx.ui.components.SynthXButtonWidth
import com.v1per.synthx.ui.components.SynthXPrimaryButton
import com.v1per.synthx.ui.components.SynthXSecondaryButton
import com.v1per.synthx.ui.screens.librarymanagement.SectionHeader
import com.v1per.synthx.ui.theme.Spacing
import com.v1per.synthx.ui.theme.TextPrimary
import com.v1per.synthx.ui.theme.TextSecondary
import com.v1per.synthx.ui.theme.TextTertiary

/** What the Computers section can do. */
internal class SxmicComputerActions(
    val onSelect: (String) -> Unit,
    val onAdd: () -> Unit,
    val onPairAgain: () -> Unit,
    val onUnpair: () -> Unit,
)

/**
 * The saved computers, one of them selected, with the selected one's live status. The others say when they were last
 * connected: nothing checks them once a computer is chosen. Below: what is wrong with the selected one, why nothing can
 * be changed now, and Add computer.
 */
@Composable
internal fun SxmicComputersSection(state: SxmicUiState, actions: SxmicComputerActions) {
    SectionHeader(title = stringResource(R.string.sxmic_section_computers))
    Column(modifier = Modifier.selectableGroup()) {
        state.computers.forEach { row ->
            ComputerRow(
                row = row,
                status = if (row.selected) stringResource(state.connection.label) else lastConnected(row),
                enabled = state.changeable,
                onSelect = { actions.onSelect(row.id) },
            )
        }
    }
    if (state.computers.isEmpty()) {
        SxmicStatusLine(stringResource(R.string.sxmic_no_computers), SxmicTone.Normal)
    } else if (state.selected == null) {
        SxmicStatusLine(stringResource(R.string.sxmic_none_selected), SxmicTone.Normal)
    }
    if (state.damaged > 0) {
        SxmicStatusLine(
            pluralStringResource(R.plurals.sxmic_computers_damaged, state.damaged, state.damaged),
            SxmicTone.Failure,
        )
    }
    if (state.locked > 0) {
        SxmicStatusLine(
            pluralStringResource(R.plurals.sxmic_computers_locked, state.locked, state.locked),
            SxmicTone.Failure,
        )
    }
    state.selected?.let { SelectedDetail(it, state, actions) }
    if (state.unpairing) SxmicStatusLine(stringResource(R.string.sxmic_unpairing), SxmicTone.Normal)
    state.lock?.let { LockLine(it, state.lockedTo) }
    if (!state.formVisible) {
        SxmicSecondaryAction(
            text = stringResource(R.string.sxmic_action_add_computer),
            onClick = actions.onAdd,
            enabled = state.changeable && !state.full,
        )
        if (state.full) {
            SxmicStatusLine(
                stringResource(R.string.sxmic_computers_full, FileSxmicComputerStore.MAX_COMPUTERS),
                SxmicTone.Normal,
            )
        }
    }
}

/** The whole row is one radio-button target; the [RadioButton] in it only draws the state. */
@Composable
private fun ComputerRow(row: SxmicComputerRow, status: String, enabled: Boolean, onSelect: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(
                selected = row.selected,
                enabled = enabled,
                interactionSource = remember { MutableInteractionSource() },
                indication = ripple(color = TextSecondary),
                role = Role.RadioButton,
                onClick = onSelect,
            )
            .padding(horizontal = Spacing.HorizontalPadding, vertical = Spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(
            selected = row.selected,
            onClick = null,
            enabled = enabled,
            colors = RadioButtonDefaults.colors(
                selectedColor = TextPrimary,
                unselectedColor = TextTertiary,
                disabledSelectedColor = TextTertiary,
                disabledUnselectedColor = TextTertiary,
            ),
        )
        Column(modifier = Modifier.padding(start = Spacing.sm)) {
            Text(
                text = row.label,
                style = MaterialTheme.typography.bodyLarge,
                color = if (enabled || row.selected) TextPrimary else TextSecondary,
            )
            row.address?.let {
                Text(text = it, style = MaterialTheme.typography.bodySmall, color = TextSecondary)
            }
            Text(text = status, style = MaterialTheme.typography.bodySmall, color = TextSecondary)
        }
    }
}

@Composable
private fun lastConnected(row: SxmicComputerRow): String {
    val millis = row.lastConnectedMillis ?: return stringResource(R.string.sxmic_never_connected)
    val flags = DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH
    return stringResource(
        R.string.sxmic_last_connected,
        DateUtils.formatDateTime(LocalContext.current, millis, flags),
    )
}

@get:StringRes
private val SxmicConnection.label: Int
    get() = when (this) {
        SxmicConnection.Checking -> R.string.sxmic_status_checking

        SxmicConnection.Connected -> R.string.sxmic_status_connected

        SxmicConnection.Offline -> R.string.sxmic_status_offline

        SxmicConnection.IdentityChanged,
        SxmicConnection.PermissionNeeded,
        SxmicConnection.Failed,
        -> R.string.sxmic_status_not_connected
    }

/**
 * What keeps the selected computer from working. After a certificate change nothing is sent to it; it stays saved, and
 * Pair again and Unpair are offered (PROTOCOL.md 2.4).
 */
@Composable
private fun SelectedDetail(row: SxmicComputerRow, state: SxmicUiState, actions: SxmicComputerActions) {
    when (state.connection) {
        SxmicConnection.Checking, SxmicConnection.Connected -> Unit

        SxmicConnection.Offline -> SxmicStatusLine(stringResource(R.string.sxmic_error_unreachable), SxmicTone.Normal)

        SxmicConnection.PermissionNeeded ->
            SxmicStatusLine(stringResource(R.string.sxmic_status_permission), SxmicTone.Failure)

        SxmicConnection.Failed ->
            SxmicStatusLine(stringResource(state.connectionError ?: R.string.sxmic_error_unknown), SxmicTone.Failure)

        SxmicConnection.IdentityChanged -> {
            SxmicStatusLine(stringResource(R.string.sxmic_identity_changed, row.label), SxmicTone.Failure)
            if (!state.formVisible) MismatchButtons(row, state, actions)
        }
    }
}

@Composable
private fun MismatchButtons(row: SxmicComputerRow, state: SxmicUiState, actions: SxmicComputerActions) {
    SynthXButtonPair(
        primary = {
            SynthXPrimaryButton(
                onClick = actions.onPairAgain,
                width = SynthXButtonWidth.Standard,
                enabled = state.changeable,
            ) {
                Text(stringResource(R.string.sxmic_action_pair_again))
            }
        },
        secondary = {
            SynthXSecondaryButton(
                onClick = actions.onUnpair,
                width = SynthXButtonWidth.Standard,
                enabled = state.changeable,
            ) {
                Text(stringResource(R.string.sxmic_action_unpair_named, row.label))
            }
        },
        modifier = Modifier.padding(horizontal = Spacing.HorizontalPadding, vertical = Spacing.sm),
    )
}

/** Why no other computer can be chosen: a transfer can be cancelled, everything else ends by itself. */
@Composable
private fun LockLine(lock: SxmicLock, computer: String?) {
    val name = computer ?: stringResource(R.string.sxmic_the_computer)
    val text = when (lock) {
        SxmicLock.TRANSFER -> R.string.sxmic_lock_transfer
        SxmicLock.WORK -> R.string.sxmic_lock_work
    }
    SxmicStatusLine(stringResource(text, name), SxmicTone.Normal)
}
