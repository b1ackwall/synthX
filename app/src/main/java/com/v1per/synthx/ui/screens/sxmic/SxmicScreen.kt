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
import com.v1per.synthx.ui.components.SettingsDetailScaffold

/**
 * The sXmic page (debug builds only for now; see SettingsScreen). The heartbeat and the permission re-check run
 * under `repeatOnLifecycle(STARTED)`, so nothing is sent while the app is in the background.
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
        )
    }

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
