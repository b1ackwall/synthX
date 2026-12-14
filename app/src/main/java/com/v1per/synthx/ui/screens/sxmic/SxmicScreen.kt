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
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import com.v1per.synthx.ui.components.SettingsDetailScaffold
import com.v1per.synthx.ui.components.rememberNotificationPermissionGate

/**
 * The sXmic page (debug builds only for now; see SettingsScreen). The page's hold on the heartbeat, its sync steps
 * and the permission re-check run under `repeatOnLifecycle(STARTED)`, so the page sends nothing while the app is in
 * the background (a running transfer service holds the heartbeat on its own).
 */
@Composable
fun SxmicScreen(
    topBar: @Composable () -> Unit,
    viewModel: SxmicViewModel = viewModel(factory = SxmicViewModel.Factory(LocalContext.current)),
) {
    val context = LocalContext.current
    val state by viewModel.uiState.collectAsState()
    val address by viewModel.address.collectAsState()
    val code by viewModel.code.collectAsState()
    val newAddress by viewModel.newAddress.collectAsState()
    val sync by viewModel.syncState.collectAsState()
    // Accept and Resume start the transfer service, whose notification shows the progress.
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
            address = address,
            code = code,
            onAddressChange = viewModel::onAddressChange,
            onCodeChange = viewModel::onCodeChange,
            onPair = viewModel::pair,
            onPairAgain = viewModel::openPairAgain,
            onCancelPairAgain = viewModel::cancelPairAgain,
            onUnpair = viewModel::requestUnpair,
            onOpenAppSettings = { context.openAppSettings() },
            addressEdit = SxmicAddressEdit(
                open = state.addressEditOpen,
                value = newAddress,
                verifying = state.addressVerifying,
                error = state.addressError,
                onOpen = viewModel::openAddressEdit,
                onChange = viewModel::onNewAddressChange,
                onSave = viewModel::saveAddress,
                onCancel = viewModel::cancelAddressEdit,
            ),
            sync = sync,
            syncActions = SxmicSyncActions(
                onStop = viewModel::stopTransfer,
                onReopenResume = viewModel::reopenResume,
                onReopenPrompt = viewModel::reopenTransferPrompt,
            ),
        )
    }

    SxmicTransferDialog(
        prompt = sync.prompt,
        visible = sync.promptDialogVisible,
        busy = sync.busy,
        alwaysAllow = sync.alwaysAllow,
        onAlwaysAllowChange = viewModel::setAlwaysAllow,
        onAccept = {
            // Library information is sent without the foreground service, so it needs no notification.
            if (sync.prompt?.kind == SxmicRequestKind.METADATA) {
                viewModel.acceptTransfer()
            } else {
                notificationGate.runAfterRationale(viewModel::acceptTransfer)
            }
        },
        onDecline = viewModel::declineTransfer,
        onDismiss = viewModel::dismissTransferPrompt,
    )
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
        visible = state.unpairConfirmVisible,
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
