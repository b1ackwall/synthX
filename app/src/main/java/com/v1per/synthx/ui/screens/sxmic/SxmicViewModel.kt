package com.v1per.synthx.ui.screens.sxmic

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.v1per.synthx.R
import com.v1per.synthx.data.sxmic.FileSxmicPairingStore
import com.v1per.synthx.data.sxmic.KeystoreSecretWrapper
import com.v1per.synthx.data.sxmic.SxmicDeviceIdentity
import com.v1per.synthx.data.sxmic.SxmicEndpoint
import com.v1per.synthx.data.sxmic.SxmicErrorCode
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicPairing
import com.v1per.synthx.data.sxmic.SxmicPairingResult
import com.v1per.synthx.data.sxmic.SxmicPairingService
import com.v1per.synthx.data.sxmic.SxmicPairingStore
import com.v1per.synthx.data.sxmic.SxmicProtocol
import com.v1per.synthx.data.sxmic.SxmicService
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.ProviderException

/**
 * The sXmic page: typed-code pairing with the PC, the paired state, and the heartbeat while the page is visible.
 *
 * The device key stays in [pairing] (private) and the code in [code] until an attempt reaches the PC; neither is
 * ever part of [uiState]. The local network permission is checked before every connection ([permission]), so a
 * denial never looks like an unreachable PC.
 */
class SxmicViewModel internal constructor(
    private val service: SxmicService,
    private val store: SxmicPairingStore,
    private val permission: SxmicPermissionCheck,
    private val deviceName: () -> String,
    private val build: String,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = System::currentTimeMillis,
) : ViewModel() {

    private val _uiState = MutableStateFlow(SxmicUiState())
    val uiState: StateFlow<SxmicUiState> = _uiState.asStateFlow()

    private val _address = MutableStateFlow("")
    val address: StateFlow<String> = _address.asStateFlow()

    private val _code = MutableStateFlow("")
    val code: StateFlow<String> = _code.asStateFlow()

    private var pairing: SxmicPairing? = null
    private var pendingPair = false
    private var deniedAtPrompt = false

    init {
        _uiState.update { it.copy(permission = permissionState()) }
        viewModelScope.launch {
            val loaded = withContext(io) { store.load() }
            pairing = loaded
            if (loaded != null) _address.value = loaded.endpoint.display
            _uiState.update { it.copy(loading = false, paired = loaded?.toInfo()) }
        }
    }

    fun onAddressChange(value: String) {
        _address.value = value
    }

    fun onCodeChange(value: String) {
        _code.value = value
    }

    /** Validates the form, asks for the permission if needed, then pairs. Ignored while an attempt runs. */
    fun pair() {
        val state = _uiState.value
        if (state.isPairing || state.loading) return
        val endpoint = SxmicEndpoint.parse(_address.value) ?: return setFormError(R.string.sxmic_error_address)
        val code = SxmicProtocol.normaliseCode(_code.value) ?: return setFormError(R.string.sxmic_error_code)
        if (!permission.granted()) {
            pendingPair = true
            _uiState.update { it.copy(rationaleVisible = true, formError = null, permission = permissionState()) }
            return
        }
        startPairing(endpoint, code)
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
                store.save(record)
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
        pairing = record
        _uiState.update {
            it.copy(
                paired = record.toInfo(),
                pairAgainOpen = false,
                connection = SxmicConnection.Checking,
                connectionError = null,
                lastContactMillis = null,
            )
        }
        showTemporarily(R.string.sxmic_paired_message)
    }

    /**
     * Sends the heartbeat every `heartbeat_s` while paired, and returns only when cancelled. The screen calls it
     * under `repeatOnLifecycle(STARTED)`, so it runs only while the page is visible.
     */
    suspend fun runWhileVisible() {
        refreshPermission()
        _uiState.map { it.paired != null && !it.isPairing }
            .distinctUntilChanged()
            .collectLatest { active -> if (active) heartbeat() }
    }

    private suspend fun heartbeat() {
        while (true) {
            val seconds = pingOnce() ?: return
            delay(seconds * MILLIS_PER_SECOND)
        }
    }

    /** One heartbeat. The next interval in seconds, or null when the pairing is gone. */
    private suspend fun pingOnce(): Int? {
        val current = pairing ?: return null
        if (!permission.granted()) {
            _uiState.update {
                it.copy(
                    connection = SxmicConnection.PermissionNeeded,
                    connectionError = null,
                    permission = permissionState(),
                )
            }
            return current.heartbeatSeconds
        }
        return when (val outcome = service.ping(current)) {
            is SxmicOutcome.Ok -> {
                _uiState.update {
                    it.copy(connection = SxmicConnection.Connected, connectionError = null, lastContactMillis = clock())
                }
                outcome.value.heartbeatSeconds
            }

            is SxmicOutcome.Failed -> {
                val failure = outcome.failure
                if (failure is SxmicFailure.Server && failure.code == SxmicErrorCode.UNAUTHENTICATED) {
                    forgetPairing(notice = R.string.sxmic_unpaired_on_pc)
                    return null
                }
                val connection = when (failure) {
                    SxmicFailure.Unreachable -> SxmicConnection.NotReachable
                    SxmicFailure.IdentityChanged -> SxmicConnection.IdentityChanged
                    else -> SxmicConnection.Failed
                }
                val error = if (connection == SxmicConnection.Failed) SxmicErrorText.forFailure(failure) else null
                _uiState.update { it.copy(connection = connection, connectionError = error) }
                current.heartbeatSeconds
            }
        }
    }

    private suspend fun forgetPairing(@StringRes notice: Int?) {
        withContext(io) { store.clear() }
        pairing = null
        _uiState.update {
            it.copy(
                paired = null,
                pairAgainOpen = false,
                notice = notice,
                connection = SxmicConnection.Checking,
                connectionError = null,
                lastContactMillis = null,
                unpairConfirmVisible = false,
            )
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
        viewModelScope.launch {
            forgetPairing(notice = null)
            showTemporarily(R.string.sxmic_unpaired_message)
        }
    }

    /** Re-reads the permission, for example after a return from the app settings. */
    fun refreshPermission() {
        if (permission.granted()) deniedAtPrompt = false
        _uiState.update { it.copy(permission = permissionState()) }
    }

    fun onRationaleContinue() {
        _uiState.update { it.copy(rationaleVisible = false, permissionRequestPending = true) }
    }

    fun onRationaleDismiss() {
        pendingPair = false
        _uiState.update { it.copy(rationaleVisible = false) }
    }

    fun onPermissionRequestLaunched() {
        _uiState.update { it.copy(permissionRequestPending = false) }
    }

    fun onPermissionResult(granted: Boolean) {
        deniedAtPrompt = !granted && !permission.granted()
        _uiState.update { it.copy(permission = permissionState()) }
        val resume = pendingPair
        pendingPair = false
        if (resume && permission.granted()) pair()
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

    class Factory(private val context: Context) : ViewModelProvider.Factory {
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            if (!modelClass.isAssignableFrom(SxmicViewModel::class.java)) {
                throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
            }
            val appContext = context.applicationContext
            // Class<T> is erased; this factory only ever builds SxmicViewModel.
            @Suppress("UNCHECKED_CAST")
            return SxmicViewModel(
                service = SxmicPairingService(),
                store = FileSxmicPairingStore(appContext.noBackupFilesDir, KeystoreSecretWrapper()),
                permission = SxmicPermissionCheck(Build.VERSION.SDK_INT) {
                    ContextCompat.checkSelfPermission(appContext, SxmicPermissionCheck.PERMISSION) ==
                        PackageManager.PERMISSION_GRANTED
                },
                deviceName = { SxmicDeviceIdentity.deviceName(appContext) },
                build = SxmicDeviceIdentity.build,
            ) as T
        }
    }

    private companion object {
        const val STATUS_MESSAGE_DISPLAY_MS = 4_000L
        const val MILLIS_PER_SECOND = 1_000L
    }
}
