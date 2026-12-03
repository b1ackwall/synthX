package com.v1per.synthx.ui.screens.sxmic

import android.text.format.DateUtils
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.v1per.synthx.R
import com.v1per.synthx.ui.components.SynthXButtonPair
import com.v1per.synthx.ui.components.SynthXButtonWidth
import com.v1per.synthx.ui.components.SynthXPrimaryButton
import com.v1per.synthx.ui.components.SynthXSecondaryButton
import com.v1per.synthx.ui.screens.librarymanagement.SectionHeader
import com.v1per.synthx.ui.theme.Hairline
import com.v1per.synthx.ui.theme.Spacing
import com.v1per.synthx.ui.theme.Strokes

/**
 * The paired PC: its address, the first 8 bytes of its certificate fingerprint (to compare with the PC page), the
 * live status from the heartbeat, the last contact, Change address and Unpair. After a certificate mismatch the pairing is kept
 * and "Pair again" is offered (PROTOCOL.md 2.4).
 */
@Composable
internal fun SxmicPairedSection(
    paired: SxmicPairedInfo,
    connection: SxmicConnection,
    @StringRes connectionError: Int?,
    lastContactMillis: Long?,
    pairAgainOpen: Boolean,
    address: SxmicAddressEdit,
    onPairAgain: () -> Unit,
    onUnpair: () -> Unit,
) {
    HorizontalDivider(thickness = Strokes.Hairline, color = Hairline)
    SectionHeader(title = stringResource(R.string.sxmic_section_paired))
    ConnectionLine(connection, connectionError)
    lastContactMillis?.let { millis ->
        val time = DateUtils.formatDateTime(LocalContext.current, millis, DateUtils.FORMAT_SHOW_TIME)
        SxmicStatusLine(text = stringResource(R.string.sxmic_last_contact, time), tone = SxmicTone.Normal)
    }
    SxmicStatusLine(text = stringResource(R.string.sxmic_paired_address, paired.address), tone = SxmicTone.Normal)
    SxmicStatusLine(
        text = stringResource(R.string.sxmic_paired_fingerprint, paired.fingerprintHex),
        tone = SxmicTone.Normal,
    )
    SxmicStatusLine(text = stringResource(R.string.sxmic_paired_fingerprint_hint), tone = SxmicTone.Normal)
    SxmicStatusLine(
        text = stringResource(R.string.sxmic_paired_device_name, paired.deviceName),
        tone = SxmicTone.Normal,
    )
    if (pairAgainOpen) return
    if (address.open) {
        SxmicAddressForm(
            address = address.value,
            verifying = address.verifying,
            error = address.error,
            onAddressChange = address.onChange,
            onSave = address.onSave,
            onCancel = address.onCancel,
        )
        return
    }
    val unpairButton: @Composable () -> Unit = {
        SynthXSecondaryButton(onClick = onUnpair, width = SynthXButtonWidth.Standard) {
            Text(stringResource(R.string.sxmic_action_unpair))
        }
    }
    if (connection == SxmicConnection.IdentityChanged) {
        SynthXButtonPair(
            primary = {
                SynthXPrimaryButton(onClick = onPairAgain, width = SynthXButtonWidth.Standard) {
                    Text(stringResource(R.string.sxmic_action_pair_again))
                }
            },
            secondary = unpairButton,
            modifier = Modifier.padding(horizontal = Spacing.HorizontalPadding, vertical = Spacing.sm),
        )
    } else {
        SynthXButtonPair(
            primary = {
                SynthXSecondaryButton(onClick = address.onOpen, width = SynthXButtonWidth.Standard) {
                    Text(stringResource(R.string.sxmic_action_change_address))
                }
            },
            secondary = unpairButton,
            modifier = Modifier.padding(horizontal = Spacing.HorizontalPadding, vertical = Spacing.sm),
        )
    }
}

/** The address change's state and callbacks, passed down as one value. */
internal class SxmicAddressEdit(
    val open: Boolean,
    val value: String,
    val verifying: Boolean,
    @param:StringRes val error: Int?,
    val onOpen: () -> Unit,
    val onChange: (String) -> Unit,
    val onSave: () -> Unit,
    val onCancel: () -> Unit,
)

@Composable
private fun ConnectionLine(connection: SxmicConnection, @StringRes connectionError: Int?) {
    when (connection) {
        SxmicConnection.Checking -> SxmicStatusLine(stringResource(R.string.sxmic_status_checking), SxmicTone.Normal)

        SxmicConnection.Connected -> SxmicStatusLine(stringResource(R.string.sxmic_status_connected), SxmicTone.Primary)

        SxmicConnection.NotReachable -> {
            SxmicStatusLine(stringResource(R.string.sxmic_status_not_reachable), SxmicTone.Primary)
            SxmicStatusLine(stringResource(R.string.sxmic_error_unreachable), SxmicTone.Normal)
        }

        SxmicConnection.IdentityChanged ->
            SxmicStatusLine(stringResource(R.string.sxmic_error_identity_changed), SxmicTone.Failure)

        SxmicConnection.PermissionNeeded ->
            SxmicStatusLine(stringResource(R.string.sxmic_status_permission), SxmicTone.Failure)

        SxmicConnection.Failed -> SxmicStatusLine(
            stringResource(connectionError ?: R.string.sxmic_error_unknown),
            SxmicTone.Failure,
        )
    }
}
