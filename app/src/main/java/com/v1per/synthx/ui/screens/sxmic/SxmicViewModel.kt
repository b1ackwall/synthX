package com.v1per.synthx.ui.screens.sxmic

import android.content.Context
import androidx.annotation.StringRes
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import com.v1per.synthx.R
import com.v1per.synthx.data.sxmic.SxmicDeviceIdentity
import com.v1per.synthx.data.sxmic.SxmicFoundComputer
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicPairingService
import com.v1per.synthx.data.sxmic.SxmicPermissionCheck
import com.v1per.synthx.data.sxmic.SxmicService
import com.v1per.synthx.data.sxmic.isUnauthenticated
import com.v1per.synthx.data.sxmic.sync.SxmicSession
import com.v1per.synthx.data.sxmic.sync.SxmicSessionState
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The sXmic page: the saved computers and the one in use (from [SxmicSession], whose heartbeat the page holds while it
 * is visible), adding and unpairing computers, and sync through [sync], which the whole app shares.
 *
 * Creating this view model with an empty [saved] is what "entering the page" means: the session then picks a computer,
 * unless one is connected.
 * Rotation keeps the view model, and a page that Android recreates finds its computer in [saved]; neither picks again.
 *
 * The device keys stay in the session and the code in [code] until an attempt reaches the computer; none is ever part of
 * [uiState]. The local network permission is checked before every connection ([permission]), so a denial never looks like
 * an unreachable computer.
 */
class SxmicViewModel internal constructor(
    private val session: SxmicSession,
    service: SxmicService,
    private val permission: SxmicPermissionCheck,
    deviceName: () -> String,
    build: String,
    private val sync: SxmicSyncController,
    private val saved: SavedStateHandle,
) : ViewModel() {

    private val _uiState = MutableStateFlow(SxmicUiState())
    val uiState: StateFlow<SxmicUiState> = _uiState.asStateFlow()

    private val form = SxmicComputerForm(
        session = session,
        service = service,
        scope = viewModelScope,
        deviceName = deviceName,
        build = build,
        needsPermission = ::needsPermission,
        onDone = ::showTemporarily,
    )
    val address: StateFlow<String> = form.address
    val code: StateFlow<String> = form.code

    val syncState: StateFlow<SxmicSyncUiState> = sync.state

    /** What runs once the permission is granted (a step of the form). */
    private var pendingAction: (() -> Unit)? = null
    private var deniedAtPrompt = false

    private val entry: Job
    private var visit = 0

    init {
        _uiState.update { it.copy(permission = permissionState()) }
        entry = viewModelScope.launch {
            val recreated = saved.get<Boolean>(KEY_CHOSEN) == true
            if (recreated) session.restorePage(saved[KEY_COMPUTER]) else session.enterPage()
            visit = sync.pageEntered()
        }
        viewModelScope.launch {
            entry.join()
            launch { form.state.collect { state -> _uiState.update { it.copy(form = state) } } }
            combine(session.state, session.computers.list, session.lock, session.storedJob.current) {
                    state,
                    list,
                    lock,
                    job,
                ->
                _uiState.update { it.with(state, list, lock, job) }
                state
            }.collect(::onSession)
        }
    }

    private fun onSession(state: SxmicSessionState) {
        state.removedOnPc?.let { computer ->
            session.consumeRemovedNotice()
            show(SxmicMessage(R.string.sxmic_removed_there, computer.label))
        }
        // While the choice is still open, a recreated page chooses again.
        saved[KEY_CHOSEN] = !state.choosing
        saved[KEY_COMPUTER] = state.pairing?.computerId
    }

    fun onAddressChange(value: String) = form.onAddressChange(value)

    fun onCodeChange(value: String) = form.onCodeChange(value)

    fun openAddComputer() = clearingMessage(form::openAdd)

    fun openPairAgain() = clearingMessage(form::openPairAgain)

    fun enterAddress() = clearingMessage(form::enterAddress)

    fun chooseFound(computer: SxmicFoundComputer) = clearingMessage { form.choose(computer) }

    fun submitForm() = clearingMessage(form::submit)

    fun cancelForm() = form.cancel()

    /** The user tapped a computer. It stays the current one, online or not. */
    fun selectComputer(id: String) {
        if (!_uiState.value.changeable) return
        form.cancel()
        clearingMessage { session.select(id) }
    }

    private fun clearingMessage(action: () -> Unit) {
        _uiState.update { it.copy(message = null) }
        action()
    }

    private fun needsPermission(retry: () -> Unit): Boolean {
        if (permission.granted()) return false
        pendingAction = retry
        _uiState.update { it.copy(rationaleVisible = true, permission = permissionState()) }
        return true
    }

    /** The user asked for the permission that the search needs. */
    fun allowSearch() {
        needsPermission { }
    }

    /**
     * Holds the session's heartbeat, so that an unreachable computer is tried again every few seconds, and searches for
     * new computers while the form is open; returns only when cancelled. The screen calls it under
     * `repeatOnLifecycle(STARTED)`. The app shell runs [sync].
     */
    suspend fun runWhileVisible(): Unit = coroutineScope {
        refreshPermission()
        entry.join()
        launch { searchWhileOpen() }
        session.holdWhileActive(SxmicSession.Holder.PAGE)
    }

    private suspend fun searchWhileOpen() = uiState.map { it.searching }.distinctUntilChanged().collectLatest {
        form.onFound(emptyList())
        if (it) session.newComputers().collect(form::onFound)
    }

    override fun onCleared() = sync.pageClosed(visit)

    fun requestUnpair() {
        if (_uiState.value.changeable) _uiState.update { it.copy(unpairConfirmVisible = true) }
    }

    fun dismissUnpair() {
        _uiState.update { it.copy(unpairConfirmVisible = false) }
    }

    /** Unpairs the selected computer; afterwards none is selected until the user taps one or enters the page again. */
    fun confirmUnpair() {
        _uiState.update { it.copy(unpairConfirmVisible = false) }
        val computer = session.computers.list.value.byId(session.state.value.pairing?.computerId) ?: return
        if (!_uiState.value.changeable || session.lockNow() != null) return
        _uiState.update { it.copy(unpairing = true, message = null) }
        viewModelScope.launch {
            try {
                val outcome = session.unpair(computer.id) ?: return@launch
                show(SxmicMessage(unpairedText(outcome), computer.label))
            } finally {
                _uiState.update { it.copy(unpairing = false) }
            }
        }
    }

    @StringRes
    private fun unpairedText(outcome: SxmicOutcome<Unit>): Int = when {
        outcome is SxmicOutcome.Ok -> R.string.sxmic_unpaired

        (outcome as SxmicOutcome.Failed).failure.isUnauthenticated() -> R.string.sxmic_unpaired_already_removed

        // Offline, or an sXmic too old to be told.
        else -> R.string.sxmic_unpaired_remove_there
    }

    fun acceptTransfer() = sync.accept()

    fun declineTransfer() = sync.decline()

    fun resumeTransfer() = sync.resume()

    fun stopTransfer() = sync.stop()

    fun cancelTransfer() = sync.cancel()

    fun setAlwaysAllow(checked: Boolean) = sync.setAlwaysAllow(checked)

    fun dismissResume() = sync.dismissResume()

    fun reopenResume() = sync.reopenResume()

    /** Re-reads the permission, for example after a return from the app settings. */
    fun refreshPermission() {
        if (permission.granted()) deniedAtPrompt = false
        _uiState.update { it.copy(permission = permissionState()) }
    }

    fun onRationaleContinue() {
        _uiState.update { it.copy(rationaleVisible = false, permissionRequestPending = true) }
    }

    fun onRationaleDismiss() {
        pendingAction = null
        _uiState.update { it.copy(rationaleVisible = false) }
    }

    fun onPermissionRequestLaunched() {
        _uiState.update { it.copy(permissionRequestPending = false) }
    }

    fun onPermissionResult(granted: Boolean) {
        deniedAtPrompt = !granted && !permission.granted()
        _uiState.update { it.copy(permission = permissionState()) }
        val resume = pendingAction
        pendingAction = null
        if (permission.granted()) {
            session.pingSoon()
            resume?.invoke()
        }
    }

    private fun permissionState(): SxmicPermissionState = when {
        !permission.required -> SxmicPermissionState.NotRequired
        permission.granted() -> SxmicPermissionState.Granted
        deniedAtPrompt -> SxmicPermissionState.Denied
        else -> SxmicPermissionState.NotGranted
    }

    private fun show(message: SxmicMessage) = _uiState.update { it.copy(message = message) }

    private fun showTemporarily(message: SxmicMessage) {
        show(message)
        viewModelScope.launch {
            delay(STATUS_MESSAGE_DISPLAY_MS)
            _uiState.update { if (it.message == message) it.copy(message = null) else it }
        }
    }

    class Factory(private val context: Context) : ViewModelProvider.Factory {
        override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T {
            if (!modelClass.isAssignableFrom(SxmicViewModel::class.java)) {
                throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
            }
            val appContext = context.applicationContext
            val session = SxmicSession.get(appContext)
            // Class<T> is erased; this factory only ever builds SxmicViewModel.
            @Suppress("UNCHECKED_CAST")
            return SxmicViewModel(
                session = session,
                service = SxmicPairingService(),
                permission = session.permission,
                deviceName = { SxmicDeviceIdentity.deviceName(appContext) },
                build = SxmicDeviceIdentity.build,
                sync = SxmicSyncController.get(appContext),
                saved = extras.createSavedStateHandle(),
            ) as T
        }
    }

    private companion object {
        /** A computer was chosen on this visit, by the session or by the user; [KEY_COMPUTER] is its ID, if any. */
        const val KEY_CHOSEN = "sxmic_chosen"
        const val KEY_COMPUTER = "sxmic_computer"
        const val STATUS_MESSAGE_DISPLAY_MS = 4_000L
    }
}
