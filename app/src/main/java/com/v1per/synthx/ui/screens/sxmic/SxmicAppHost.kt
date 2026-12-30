package com.v1per.synthx.ui.screens.sxmic

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.v1per.synthx.ui.components.LocalOpenDialogs
import com.v1per.synthx.ui.components.OpenDialogs
import com.v1per.synthx.ui.components.rememberNotificationPermissionGate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Shows [content], the app shell, and once it stands keeps synthX connected to sXmic while it is on screen and asks
 * about requests above whatever is open. [active] is false where neither may happen (onboarding, or before the first
 * page is there). Debug builds only; the caller checks that, and the session does by itself.
 */
@Composable
internal fun SxmicAppHost(active: Boolean, content: @Composable () -> Unit) {
    val dialogs = remember { OpenDialogs() }
    CompositionLocalProvider(LocalOpenDialogs provides dialogs, content = content)
    if (!active) return

    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var ready by remember { mutableStateOf(SxmicSyncController.isBuilt) }
    if (!ready) {
        LaunchedEffect(lifecycle) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                delay(START_DELAY_MS)
                withContext(Dispatchers.Default) { SxmicSyncController.get(context) }
                ready = true
            }
        }
        return
    }
    val viewModel: SxmicAppViewModel = viewModel(factory = SxmicAppViewModel.Factory(context))
    LaunchedEffect(viewModel, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { viewModel.runWhileVisible() }
    }
    SxmicPopup(viewModel, dialogs)
}

/**
 * The popup waits until no other dialog is open and nothing of Android's (a permission prompt) is in front; once open it
 * stays, whatever opens next.
 */
@Composable
private fun SxmicPopup(viewModel: SxmicAppViewModel, dialogs: OpenDialogs) {
    val sync by viewModel.syncState.collectAsState()
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    // Accept starts the foreground service, whose notification says what runs.
    val notificationGate = rememberNotificationPermissionGate()
    val clear = !dialogs.any && lifecycleState.isAtLeast(Lifecycle.State.RESUMED)

    // Written while composing, and read only here.
    val gate = remember { SxmicPopupGate() }
    val prompt = when (val content = gate.show(sync, clear)) {
        null -> return
        SxmicPopupContent.RequestGone -> return SxmicRequestGoneDialog(onDismiss = viewModel::dismissGone)
        is SxmicPopupContent.Ask -> content.prompt
    }

    LaunchedEffect(prompt.requestId) {
        withFrameNanos {}
        viewModel.onPopupShown()
    }
    DisposableEffect(prompt.requestId) { onDispose(viewModel::onPopupClosed) }
    SxmicTransferDialog(
        prompt = prompt,
        busy = sync.busy,
        alwaysAllow = sync.alwaysAllow,
        error = sync.promptError,
        actions = SxmicPromptActions(
            // Sent first: whoever leaves synthX at once has still accepted.
            onAccept = { if (viewModel.accept()) notificationGate.runAfterRationale {} },
            onDecline = { viewModel.decline() },
            onAlwaysAllowChange = { viewModel.setAlwaysAllow(it) },
        ),
        onLater = { viewModel.later() },
    )
}

/** The shell has drawn its first page and loaded it by then, so connecting does not slow the start. */
private const val START_DELAY_MS = 2_000L
