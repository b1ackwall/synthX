package com.v1per.synthx.ui.screens.sxmic

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import com.v1per.synthx.R
import com.v1per.synthx.data.sxmic.SxmicPauseReason
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import com.v1per.synthx.data.sxmic.SxmicRequestState
import com.v1per.synthx.data.sxmic.sync.SxmicLibraryCheckState
import com.v1per.synthx.ui.theme.Background
import com.v1per.synthx.ui.theme.SynthXTheme

private val PreviewPaired = SxmicPairedInfo(
    address = "192.168.1.20:8713",
    fingerprintHex = "3E35 AE7F 8202 1D6B",
    deviceName = "Pixel 9a",
)

@Composable
private fun PreviewFrame(
    state: SxmicUiState,
    address: String = "",
    code: String = "",
    sync: SxmicSyncUiState = SxmicSyncUiState(),
) {
    SynthXTheme {
        Surface(modifier = Modifier.fillMaxSize(), color = Background) {
            SxmicContent(
                state = state,
                address = address,
                code = code,
                onAddressChange = {},
                onCodeChange = {},
                onPair = {},
                onPairAgain = {},
                onCancelPairAgain = {},
                onUnpair = {},
                onOpenAppSettings = {},
                addressEdit = SxmicAddressEdit(
                    open = state.addressEditOpen,
                    value = PreviewPaired.address,
                    verifying = state.addressVerifying,
                    error = state.addressError,
                    onOpen = {},
                    onChange = {},
                    onSave = {},
                    onCancel = {},
                ),
                sync = sync,
                syncActions = SxmicSyncActions(onStop = {}, onReopenResume = {}, onReopenPrompt = {}),
            )
        }
    }
}

@Preview(name = "sXmic: not paired", showBackground = true)
@Composable
private fun SxmicNotPairedPreview() {
    PreviewFrame(SxmicUiState(loading = false))
}

@Preview(name = "sXmic: pairing error", showBackground = true)
@Composable
private fun SxmicPairingErrorPreview() {
    PreviewFrame(
        SxmicUiState(loading = false, formError = R.string.sxmic_error_code_used),
        address = "192.168.1.20",
    )
}

@Preview(name = "sXmic: pairing", showBackground = true)
@Composable
private fun SxmicPairingPreview() {
    PreviewFrame(SxmicUiState(loading = false, isPairing = true), address = "192.168.1.20", code = "7KQM-4ZPX")
}

@Preview(name = "sXmic: connected", showBackground = true)
@Composable
private fun SxmicConnectedPreview() {
    PreviewFrame(
        SxmicUiState(
            loading = false,
            paired = PreviewPaired,
            connection = SxmicConnection.Connected,
            lastContactMillis = 0L,
        ),
    )
}

@Preview(name = "sXmic: identity changed", showBackground = true)
@Composable
private fun SxmicIdentityChangedPreview() {
    PreviewFrame(SxmicUiState(loading = false, paired = PreviewPaired, connection = SxmicConnection.IdentityChanged))
}

@Preview(name = "sXmic: permission denied", showBackground = true)
@Composable
private fun SxmicPermissionDeniedPreview() {
    PreviewFrame(SxmicUiState(loading = false, permission = SxmicPermissionState.Denied))
}

private val PreviewConnected = SxmicUiState(
    loading = false,
    paired = PreviewPaired,
    connection = SxmicConnection.Connected,
)

@Preview(name = "sXmic: change address", showBackground = true)
@Composable
private fun SxmicChangeAddressPreview() {
    PreviewFrame(PreviewConnected.copy(addressEditOpen = true, addressError = R.string.sxmic_error_unreachable))
}

@Preview(name = "sXmic: transfer running", showBackground = true)
@Composable
private fun SxmicTransferRunningPreview() {
    PreviewFrame(
        PreviewConnected,
        sync = SxmicSyncUiState(
            job = SxmicJobView(
                requestId = "r_preview00000",
                kind = SxmicRequestKind.TRANSFER,
                state = SxmicRequestState.IN_PROGRESS,
                phase = "uploading",
                songsDone = 412,
                songsTotal = 1270,
                bytesDone = 17_200_000_000,
                bytesTotal = 52_000_000_000,
                vectorsTotal = 1270,
                running = true,
            ),
        ),
    )
}

@Preview(name = "sXmic: paused, resume offered", showBackground = true)
@Composable
private fun SxmicTransferPausedPreview() {
    PreviewFrame(
        PreviewConnected,
        sync = SxmicSyncUiState(
            job = SxmicJobView(
                requestId = "r_preview00000",
                kind = SxmicRequestKind.TRANSFER,
                state = SxmicRequestState.PAUSED,
                reason = "fgs_timeout",
                phase = "uploading",
                songsDone = 900,
                songsTotal = 1270,
                bytesDone = 37_000_000_000,
                bytesTotal = 52_000_000_000,
            ),
            resume = SxmicResumeOffer("r_preview00000", SxmicPauseReason.FGS_TIMEOUT, paused = true),
        ),
    )
}

@Preview(name = "sXmic: delivery failed", showBackground = true)
@Composable
private fun SxmicDeliveryFailedPreview() {
    PreviewFrame(
        PreviewConnected,
        sync = SxmicSyncUiState(
            job = SxmicJobView(
                requestId = "r_preview00000",
                kind = SxmicRequestKind.DELIVER,
                state = SxmicRequestState.FAILED,
                reason = "phone_storage_full",
            ),
        ),
    )
}

@Preview(name = "sXmic: library check", showBackground = true)
@Composable
private fun SxmicLibraryCheckPreview() {
    PreviewFrame(
        PreviewConnected,
        sync = SxmicSyncUiState(library = SxmicLibraryCheckState.Sending("r_preview00000", sent = 600, total = 1270)),
    )
}
