package com.v1per.synthx.ui.screens.sxmic

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import com.v1per.synthx.R
import com.v1per.synthx.ui.theme.Background
import com.v1per.synthx.ui.theme.SynthXTheme

private val PreviewPaired = SxmicPairedInfo(
    address = "192.168.1.20:8713",
    fingerprintHex = "3E35 AE7F 8202 1D6B",
    deviceName = "Pixel 9a",
)

@Composable
private fun PreviewFrame(state: SxmicUiState, address: String = "", code: String = "") {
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
