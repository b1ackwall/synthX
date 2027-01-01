package com.v1per.synthx.ui.screens.sxmic

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import com.v1per.synthx.R
import com.v1per.synthx.data.sxmic.SxmicEndpoint
import com.v1per.synthx.data.sxmic.SxmicFoundComputer
import com.v1per.synthx.data.sxmic.SxmicPauseReason
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import com.v1per.synthx.data.sxmic.SxmicRequestState
import com.v1per.synthx.data.sxmic.sync.SxmicTransactionState
import com.v1per.synthx.data.sxmic.sync.SxmicLock
import com.v1per.synthx.ui.theme.Background
import com.v1per.synthx.ui.theme.SynthXTheme

private val PreviewComputers = listOf(
    SxmicComputerRow(id = "a", label = "Example PC", selected = true, lastConnectedMillis = 0L),
    SxmicComputerRow(id = "b", label = "Example laptop", lastConnectedMillis = 0L),
)

private val PreviewConnected = SxmicUiState(
    loading = false,
    computers = PreviewComputers,
    connection = SxmicConnection.Connected,
)

@Composable
private fun PreviewFrame(
    state: SxmicUiState,
    address: String = "",
    code: String = "",
    sync: SxmicSyncUiState = SxmicSyncUiState(),
    transactions: SxmicTransactionsUiState = SxmicTransactionsUiState(rows = emptyList()),
) {
    SynthXTheme {
        Surface(modifier = Modifier.fillMaxSize(), color = Background) {
            SxmicContent(
                state = state,
                computerActions = SxmicComputerActions(onSelect = {}, onAdd = {}, onPairAgain = {}, onUnpair = {}),
                form = SxmicFormFields(
                    address = address,
                    code = code,
                    onAddressChange = {},
                    onCodeChange = {},
                    onChoose = {},
                    onEnterAddress = {},
                    onAllowSearch = {},
                    onSubmit = {},
                    onCancel = {},
                ),
                onOpenAppSettings = {},
                sync = sync,
                syncActions = SxmicSyncActions(
                    onStop = {},
                    onCancel = {},
                    onReopenResume = {},
                    prompt = SxmicPromptActions(onAccept = {}, onDecline = {}, onAlwaysAllowChange = {}),
                ),
                transactions = transactions,
                transactionActions = SxmicTransactionActions(onToggle = {}, onShowMore = {}),
            )
        }
    }
}

@Preview(name = "sXmic: no computer", showBackground = true)
@Composable
private fun SxmicNoComputerPreview() {
    PreviewFrame(SxmicUiState(loading = false))
}

@Preview(name = "sXmic: found on the network", showBackground = true)
@Composable
private fun SxmicFoundPreview() {
    val found = listOf("192.168.1.20", "192.168.1.21").mapIndexed { index, host ->
        SxmicFoundComputer("0000000$index", listOf(SxmicEndpoint(host, SxmicEndpoint.DEFAULT_PORT)))
    }
    PreviewFrame(PreviewConnected.copy(form = SxmicFormState(open = true, found = found)))
}

@Preview(name = "sXmic: code step with an error", showBackground = true)
@Composable
private fun SxmicPairingErrorPreview() {
    PreviewFrame(
        PreviewConnected.copy(
            form = SxmicFormState(open = true, step = SxmicFormStep.CODE, error = R.string.sxmic_error_code_used),
        ),
        address = "192.168.1.21",
    )
}

@Preview(name = "sXmic: connected", showBackground = true)
@Composable
private fun SxmicConnectedPreview() {
    PreviewFrame(PreviewConnected)
}

@Preview(name = "sXmic: transactions", showBackground = true)
@Composable
private fun SxmicTransactionsPreview() {
    val done = SxmicTransactionRow(
        id = "r_preview00001",
        type = "library_info",
        state = SxmicTransactionState.SUCCESS,
        phoneName = "Example phone",
        computerName = "Example PC",
        askedAt = 1_767_226_800_000,
        accepted = SxmicAccepted.ALWAYS,
        seconds = 5,
        songs = 1479,
        coversSent = 14,
        coversHeld = 1465,
    )
    val lost = done.copy(id = "r_preview00002", state = SxmicTransactionState.UNCONFIRMED, seconds = null, songs = null)
    PreviewFrame(
        PreviewConnected,
        transactions = SxmicTransactionsUiState(rows = listOf(done, lost), opened = done.id),
    )
}

@Preview(name = "sXmic: identity changed", showBackground = true)
@Composable
private fun SxmicIdentityChangedPreview() {
    PreviewFrame(PreviewConnected.copy(connection = SxmicConnection.IdentityChanged))
}

@Preview(name = "sXmic: permission denied", showBackground = true)
@Composable
private fun SxmicPermissionDeniedPreview() {
    PreviewFrame(SxmicUiState(loading = false, permission = SxmicPermissionState.Denied))
}

@Preview(name = "sXmic: transfer running", showBackground = true)
@Composable
private fun SxmicTransferRunningPreview() {
    PreviewFrame(
        PreviewConnected.copy(lock = SxmicLock.TRANSFER, lockedTo = "Example PC"),
        sync = SxmicSyncUiState(
            stored = true,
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

@Preview(name = "sXmic: library information failed", showBackground = true)
@Composable
private fun SxmicMetadataFailedPreview() {
    PreviewFrame(PreviewConnected, sync = SxmicSyncUiState(error = R.string.sxmic_metadata_failed))
}
