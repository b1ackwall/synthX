package com.v1per.synthx.ui.screens.sxmic

import android.content.Context
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.v1per.synthx.R
import com.v1per.synthx.data.sxmic.SxmicDeviceIdentity
import com.v1per.synthx.data.sxmic.SxmicEndpoint
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicPairing
import com.v1per.synthx.data.sxmic.SxmicPairingResult
import com.v1per.synthx.data.sxmic.SxmicPairingService
import com.v1per.synthx.data.sxmic.SxmicPermissionCheck
import com.v1per.synthx.data.sxmic.SxmicProtocol
import com.v1per.synthx.data.sxmic.SxmicService
import com.v1per.synthx.data.db.SynthXDatabase
import com.v1per.synthx.data.sxmic.sync.AndroidSxmicHistoryStore
import com.v1per.synthx.data.sxmic.sync.AndroidSxmicMetadataSource
import com.v1per.synthx.data.sxmic.sync.SxmicHistoryReceiver
import com.v1per.synthx.data.sxmic.sync.SxmicHistoryStaging
import com.v1per.synthx.data.sxmic.sync.SxmicMetadataSender
import com.v1per.synthx.data.sxmic.sync.SxmicStoredCovers
import com.v1per.synthx.data.sxmic.sync.countOrNull
import com.v1per.synthx.data.sxmic.sync.RoomSxmicVectorStore
import com.v1per.synthx.data.sxmic.sync.SxmicLink
import com.v1per.synthx.data.sxmic.sync.SxmicProviderFiles
import com.v1per.synthx.data.sxmic.sync.SxmicSyncService
import com.v1per.synthx.data.sxmic.sync.SxmicVectorDatabase
import com.v1per.synthx.data.sxmic.sync.SxmicSession
import com.v1per.synthx.data.sxmic.sync.SxmicSessionState
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.ProviderException

/**
 * The sXmic page: typed-code pairing with the PC, the paired state (from [SxmicSession]'s heartbeat, which the page
 * holds while it is visible), the PC address change, and sync through [sync].
 *
 * The device key stays in the session's pairing and the code in [code] until an attempt reaches the PC; neither is
 * ever part of [uiState]. The local network permission is checked before every connection ([permission]), so a
 * denial never looks like an unreachable PC.
 */
class SxmicViewModel internal constructor(
    private val session: SxmicSession,
    private val service: SxmicService,
    private val permission: SxmicPermissionCheck,
    private val deviceName: () -> String,
    private val build: String,
    syncFactory: (CoroutineScope) -> SxmicSyncController,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {

    private val _uiState = MutableStateFlow(SxmicUiState())
    val uiState: StateFlow<SxmicUiState> = _uiState.asStateFlow()

    private val _address = MutableStateFlow("")
    val address: StateFlow<String> = _address.asStateFlow()

    private val _code = MutableStateFlow("")
    val code: StateFlow<String> = _code.asStateFlow()

    private val _newAddress = MutableStateFlow("")

    /** The address field of the paired section's address change. */
    val newAddress: StateFlow<String> = _newAddress.asStateFlow()

    internal val sync: SxmicSyncController = syncFactory(viewModelScope)
    val syncState: StateFlow<SxmicSyncUiState> = sync.state

    /** What runs once the permission is granted (pairing, or verifying a new address). */
    private var pendingAction: (() -> Unit)? = null
    private var deniedAtPrompt = false

    init {
        _uiState.update { it.copy(permission = permissionState()) }
        viewModelScope.launch {
            session.load()?.let { _address.value = it.endpoint.display }
            session.state.collect(::onSession)
        }
    }

    private fun onSession(state: SxmicSessionState) {
        if (state.removedOnPc) session.consumeRemovedNotice()
        _uiState.update {
            it.copy(
                loading = !state.loaded,
                paired = state.pairing?.toInfo(),
                connection = state.link.toConnection(),
                connectionError = state.failure?.takeIf {
                    state.link == SxmicLink.FAILED
                }?.let(SxmicErrorText::forFailure),
                lastContactMillis = state.lastContactMillis,
                notice = if (state.removedOnPc) R.string.sxmic_unpaired_on_pc else it.notice,
                pairAgainOpen = it.pairAgainOpen && state.pairing != null,
                addressEditOpen = it.addressEditOpen && state.pairing != null,
            )
        }
    }

    fun onAddressChange(value: String) {
        _address.value = value
    }

    fun onCodeChange(value: String) {
        _code.value = value
    }

    fun onNewAddressChange(value: String) {
        _newAddress.value = value
    }

    /** Validates the form, asks for the permission if needed, then pairs. Ignored while an attempt runs. */
    fun pair() {
        val state = _uiState.value
        if (state.isPairing || state.loading) return
        val endpoint = SxmicEndpoint.parse(_address.value) ?: return setFormError(R.string.sxmic_error_address)
        val code = SxmicProtocol.normaliseCode(_code.value) ?: return setFormError(R.string.sxmic_error_code)
        if (needsPermission(::pair)) return
        startPairing(endpoint, code)
    }

    private fun needsPermission(retry: () -> Unit): Boolean {
        if (permission.granted()) return false
        pendingAction = retry
        _uiState.update { it.copy(rationaleVisible = true, formError = null, permission = permissionState()) }
        return true
    }

    private fun startPairing(endpoint: SxmicEndpoint, code: String) {
        _uiState.update { it.copy(isPairing = true, formError = null, notice = null) }
        viewModelScope.launch {
            try {
                val name = deviceName()
                when (val outcome = service.pair(endpoint, code, name, build)) {
                    is SxmicOutcome.Ok -> {
                        _code.value = ""
                        savePairing(outcome.value, name)
                    }

                    is SxmicOutcome.Failed -> {
                        // The PC closes its session on any attempt it received, so its code is spent.
                        if (outcome.failure.reachedThePc()) _code.value = ""
                        _uiState.update { it.copy(formError = SxmicErrorText.forFailure(outcome.failure)) }
                    }
                }
            } finally {
                _uiState.update { it.copy(isPairing = false) }
            }
        }
    }

    private suspend fun savePairing(result: SxmicPairingResult, name: String) {
        val record = SxmicPairing(
            deviceId = result.deviceId,
            deviceName = name,
            fingerprint = result.fingerprint,
            endpoint = result.endpoint,
            heartbeatSeconds = result.heartbeatSeconds,
            deviceKey = result.deviceKey,
        )
        val saved = withContext(io) {
            try {
                session.pairingStore.save(record)
                true
            } catch (_: IOException) {
                false
            } catch (_: GeneralSecurityException) {
                false
            } catch (_: ProviderException) {
                false
            }
        }
        if (!saved) {
            _uiState.update { it.copy(formError = R.string.sxmic_error_save) }
            return
        }
        session.setPairing(record)
        _uiState.update { it.copy(pairAgainOpen = false) }
        showTemporarily(R.string.sxmic_paired_message)
    }

    /**
     * Holds the session's heartbeat and runs the page's part of sync; returns only when cancelled. The screen calls
     * it under `repeatOnLifecycle(STARTED)`, so the page pings only while it is visible.
     */
    suspend fun runWhileVisible() {
        refreshPermission()
        coroutineScope {
            launch { session.holdWhileActive(SxmicSession.Holder.PAGE) }
            sync.runWhileVisible()
        }
    }

    fun openAddressEdit() {
        _newAddress.value = _uiState.value.paired?.address.orEmpty()
        _uiState.update { it.copy(addressEditOpen = true, addressError = null) }
    }

    fun cancelAddressEdit() {
        if (_uiState.value.addressVerifying) return
        _uiState.update { it.copy(addressEditOpen = false, addressError = null) }
    }

    /** Verifies the new address with a ping (the pinned certificate and the device key) before saving it. */
    fun saveAddress() {
        val state = _uiState.value
        if (state.addressVerifying) return
        val pairing = session.state.value.pairing ?: return
        val endpoint = SxmicEndpoint.parse(_newAddress.value)
            ?: return _uiState.update { it.copy(addressError = R.string.sxmic_error_address) }
        if (needsPermission(::saveAddress)) return
        _uiState.update { it.copy(addressVerifying = true, addressError = null) }
        viewModelScope.launch {
            try {
                val moved = pairing.withEndpoint(endpoint)
                when (val outcome = service.ping(moved)) {
                    is SxmicOutcome.Failed ->
                        _uiState.update { it.copy(addressError = SxmicErrorText.forFailure(outcome.failure)) }

                    is SxmicOutcome.Ok -> {
                        val saved = withContext(io) {
                            try {
                                session.pairingStore.updateEndpoint(pairing.deviceId, endpoint)
                            } catch (_: IOException) {
                                false
                            }
                        }
                        if (!saved) {
                            _uiState.update { it.copy(addressError = R.string.sxmic_error_address_save) }
                            return@launch
                        }
                        session.setPairing(moved)
                        _address.value = endpoint.display
                        _uiState.update { it.copy(addressEditOpen = false) }
                        showTemporarily(R.string.sxmic_address_saved)
                    }
                }
            } finally {
                _uiState.update { it.copy(addressVerifying = false) }
            }
        }
    }

    fun openPairAgain() {
        _uiState.update { it.copy(pairAgainOpen = true, formError = null) }
    }

    fun cancelPairAgain() {
        if (_uiState.value.isPairing) return
        _uiState.update { it.copy(pairAgainOpen = false, formError = null) }
    }

    fun requestUnpair() {
        _uiState.update { it.copy(unpairConfirmVisible = true) }
    }

    fun dismissUnpair() {
        _uiState.update { it.copy(unpairConfirmVisible = false) }
    }

    fun confirmUnpair() {
        _uiState.update { it.copy(unpairConfirmVisible = false) }
        viewModelScope.launch {
            if (session.serviceRunning.value) sync.stop()
            session.forgetPairing(removedOnPc = false)
            showTemporarily(R.string.sxmic_unpaired_message)
        }
    }

    fun acceptTransfer() = sync.accept()

    fun declineTransfer() = sync.decline()

    fun resumeTransfer() = sync.resume()

    fun stopTransfer() = sync.stop()

    fun dismissTransferPrompt() = sync.dismissPrompt()

    fun setAlwaysAllow(checked: Boolean) = sync.setAlwaysAllow(checked)

    fun reopenTransferPrompt() = sync.reopenPrompt()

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

    private fun setFormError(@StringRes message: Int) {
        _uiState.update { it.copy(formError = message) }
    }

    private fun showTemporarily(@StringRes message: Int) {
        _uiState.update { it.copy(transientMessage = message) }
        viewModelScope.launch {
            delay(STATUS_MESSAGE_DISPLAY_MS)
            _uiState.update { if (it.transientMessage == message) it.copy(transientMessage = null) else it }
        }
    }

    private fun SxmicFailure.reachedThePc(): Boolean =
        this != SxmicFailure.Unreachable && this != SxmicFailure.TlsFailed

    private fun SxmicPairing.toInfo(): SxmicPairedInfo = SxmicPairedInfo(
        address = endpoint.display,
        fingerprintHex = SxmicProtocol.fingerprintPrefixHex(fingerprint),
        deviceName = deviceName,
    )

    private fun SxmicLink.toConnection(): SxmicConnection = when (this) {
        SxmicLink.CHECKING -> SxmicConnection.Checking
        SxmicLink.CONNECTED -> SxmicConnection.Connected
        SxmicLink.NOT_REACHABLE -> SxmicConnection.NotReachable
        SxmicLink.IDENTITY_CHANGED -> SxmicConnection.IdentityChanged
        SxmicLink.PERMISSION_NEEDED -> SxmicConnection.PermissionNeeded
        SxmicLink.FAILED -> SxmicConnection.Failed
    }

    class Factory(private val context: Context) : ViewModelProvider.Factory {
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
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
                syncFactory = { scope -> syncController(appContext, session, scope) },
            ) as T
        }

        private fun syncController(app: Context, session: SxmicSession, scope: CoroutineScope) = SxmicSyncController(
            session = session,
            scope = scope,
            startService = { SxmicSyncService.start(app) },
            stopService = {
                try {
                    app.startService(SxmicSyncService.stopIntent(app))
                } catch (_: IllegalStateException) {
                    // The page is in front whenever Stop is pressed; Android refuses only from the background.
                }
            },
            metadataRunner = { api ->
                SxmicMetadataSender(
                    api = api,
                    source = metadataSource(app),
                    vectors = RoomSxmicVectorStore(SxmicVectorDatabase.getInstance(app).vectorDao()),
                    covers = SxmicStoredCovers(File(app.filesDir, SxmicStoredCovers.ART_DIR)),
                    io = Dispatchers.IO,
                )
            },
            historyRunner = { api ->
                SxmicHistoryReceiver(
                    api = api,
                    store = AndroidSxmicHistoryStore { SynthXDatabase.getInstance(app) },
                    staging = SxmicHistoryStaging.of(app),
                    io = Dispatchers.IO,
                )
            },
            songCount = { limits -> withContext(Dispatchers.IO) { metadataSource(app).countOrNull(limits) } },
        )

        private fun metadataSource(app: Context) = AndroidSxmicMetadataSource(
            database = { SynthXDatabase.getInstance(app) },
            provider = SxmicProviderFiles(app.contentResolver),
        )
    }

    private companion object {
        const val STATUS_MESSAGE_DISPLAY_MS = 4_000L
    }
}
