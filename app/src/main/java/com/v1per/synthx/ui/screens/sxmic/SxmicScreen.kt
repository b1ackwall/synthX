package com.v1per.synthx.ui.screens.sxmic

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.imePadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.v1per.synthx.data.sxmic.SxmicPermissionCheck
import com.v1per.synthx.ui.components.SettingsDetailScaffold
import com.v1per.synthx.ui.components.rememberNotificationPermissionGate

/**
 * The sXmic page (debug builds only for now; see SettingsScreen). The page's hold on the heartbeat and the permission
 * re-check run under `repeatOnLifecycle(STARTED)`. The app shell ([SxmicAppHost]) connects on every page and asks about
 * requests; the page keeps those the user put off, and it alone offers to resume a transfer.
 */
@Composable
fun SxmicScreen(
    topBar: @Composable () -> Unit,
    viewModel: SxmicViewModel = viewModel(factory = SxmicViewModel.Factory(LocalContext.current)),
    transactionsViewModel: SxmicTransactionsViewModel =
        viewModel(factory = SxmicTransactionsViewModel.Factory(LocalContext.current)),
) {
    val context = LocalContext.current
    val state by viewModel.uiState.collectAsState()
    val address by viewModel.address.collectAsState()
    val code by viewModel.code.collectAsState()
    val sync by viewModel.syncState.collectAsState()
    val transactions by transactionsViewModel.uiState.collectAsState()
    // Accept and Resume start the foreground service, whose notification says what runs.
    val notificationGate = rememberNotificationPermissionGate()
    val lifecycleOwner = LocalLifecycleOwner.current

    LaunchedEffect(viewModel, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            viewModel.runWhileVisible()
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        viewModel.onPermissionResult(granted)
    }
    LaunchedEffect(state.permissionRequestPending) {
        if (state.permissionRequestPending) {
            viewModel.onPermissionRequestLaunched()
            permissionLauncher.launch(SxmicPermissionCheck.PERMISSION)
        }
    }

    SettingsDetailScaffold(topBar = topBar, modifier = Modifier.imePadding()) {
        SxmicContent(
            state = state,
            computerActions = SxmicComputerActions(
                onSelect = viewModel::selectComputer,
                onAdd = viewModel::openAddComputer,
                onPairAgain = viewModel::openPairAgain,
                onUnpair = viewModel::requestUnpair,
            ),
            form = SxmicFormFields(
                address = address,
                code = code,
                onAddressChange = viewModel::onAddressChange,
                onCodeChange = viewModel::onCodeChange,
                onChoose = viewModel::chooseFound,
                onEnterAddress = viewModel::enterAddress,
                onAllowSearch = viewModel::allowSearch,
                onSubmit = viewModel::submitForm,
                onCancel = viewModel::cancelForm,
            ),
            onOpenAppSettings = { context.openAppSettings() },
            sync = sync,
            syncActions = SxmicSyncActions(
                onStop = viewModel::stopTransfer,
                onCancel = viewModel::cancelTransfer,
                onReopenResume = viewModel::reopenResume,
                prompt = SxmicPromptActions(
                    onAccept = {
                        viewModel.acceptTransfer()
                        notificationGate.runAfterRationale {}
                    },
                    onDecline = viewModel::declineTransfer,
                    onAlwaysAllowChange = viewModel::setAlwaysAllow,
                ),
            ),
            transactions = transactions,
            transactionActions = SxmicTransactionActions(
                onToggle = transactionsViewModel::toggle,
                onShowMore = transactionsViewModel::showMore,
                onToggleSongs = transactionsViewModel::toggleSongs,
                onMoreSongs = transactionsViewModel::showMoreSongs,
            ),
        )
    }

    SxmicResumeDialog(
        offer = sync.resume,
        visible = sync.resumeDialogVisible,
        busy = sync.busy,
        onResume = { notificationGate.runAfterRationale(viewModel::resumeTransfer) },
        onDismiss = viewModel::dismissResume,
    )

    SxmicPermissionRationaleDialog(
        visible = state.rationaleVisible,
        onContinue = viewModel::onRationaleContinue,
        onDismiss = viewModel::onRationaleDismiss,
    )
    SxmicUnpairDialog(
        computer = state.selected?.label?.takeIf { state.unpairConfirmVisible },
        onConfirm = viewModel::confirmUnpair,
        onDismiss = viewModel::dismissUnpair,
    )
}

private fun Context.openAppSettings() {
    startActivity(
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    )
}
