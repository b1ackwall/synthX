package com.v1per.synthx.ui.screens.sxmic

import androidx.annotation.StringRes
import com.v1per.synthx.R
import com.v1per.synthx.data.sxmic.FileSxmicComputerStore
import com.v1per.synthx.data.sxmic.SxmicComputer
import com.v1per.synthx.data.sxmic.SxmicEndpoint
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicPairing
import com.v1per.synthx.data.sxmic.SxmicPairingResult
import com.v1per.synthx.data.sxmic.SxmicProtocol
import com.v1per.synthx.data.sxmic.SxmicService
import com.v1per.synthx.data.sxmic.isUnauthenticated
import com.v1per.synthx.data.sxmic.sxmicComputerId
import com.v1per.synthx.data.sxmic.sync.SxmicComputerList
import com.v1per.synthx.data.sxmic.sync.SxmicSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** The Add computer form: first only the address, then the code when the computer there needs one. */
data class SxmicFormState(
    val open: Boolean = false,
    val codeStep: Boolean = false,
    val busy: Boolean = false,
    @param:StringRes val error: Int? = null,
    /** The saved computer that no longer accepts this phone's key, by name: why a code is needed again. */
    val rejectedBy: String? = null,
)

/**
 * Adding a computer, moving a saved one to a new address, and pairing again after a certificate change.
 *
 * The address step asks who answers there, with no key and no code. A saved computer keeps its key: its address is
 * updated and it is current. Any other certificate, and a saved computer that rejects the key, needs a code.
 */
internal class SxmicComputerForm(
    private val session: SxmicSession,
    private val service: SxmicService,
    private val scope: CoroutineScope,
    private val deviceName: () -> String,
    private val build: String,
    /** True when the permission has to be asked first; the given step then runs once it is granted. */
    private val needsPermission: (() -> Unit) -> Boolean,
    private val onDone: (SxmicMessage) -> Unit,
) {
    private val _state = MutableStateFlow(SxmicFormState())
    val state: StateFlow<SxmicFormState> = _state.asStateFlow()

    private val _address = MutableStateFlow("")
    val address: StateFlow<String> = _address.asStateFlow()

    private val _code = MutableStateFlow("")
    val code: StateFlow<String> = _code.asStateFlow()

    /** The entry a new pairing takes the place of. */
    private var replacing: String? = null

    fun onAddressChange(value: String) {
        _address.value = value
    }

    fun onCodeChange(value: String) {
        _code.value = value
    }

    fun openAdd() {
        if (session.lockNow() != null || session.computers.list.value.isFull) return
        open(address = "", replacing = null, codeStep = false)
    }

    /** The current computer's certificate changed: a new code pairs again, and the old entry goes once that worked. */
    fun openPairAgain() {
        if (session.lockNow() != null) return
        val pairing = session.state.value.pairing ?: return
        open(address = pairing.endpoint.display, replacing = pairing.computerId, codeStep = true)
    }

    private fun open(address: String, replacing: String?, codeStep: Boolean) {
        _address.value = address
        _code.value = ""
        this.replacing = replacing
        _state.value = SxmicFormState(open = true, codeStep = codeStep)
    }

    fun cancel() {
        if (_state.value.busy) return
        open(address = "", replacing = null, codeStep = false)
        _state.value = SxmicFormState()
    }

    /** The form's button: checks the address, or pairs. Ignored while a step runs or the computer cannot change. */
    fun submit() {
        val state = _state.value
        if (state.busy || session.lockNow() != null) return
        val endpoint = SxmicEndpoint.parse(_address.value) ?: return fail(R.string.sxmic_error_address)
        if (!state.codeStep) {
            if (needsPermission(::submit)) return
            return run { findOut(endpoint) }
        }
        val code = SxmicProtocol.normaliseCode(_code.value) ?: return fail(R.string.sxmic_error_code)
        if (needsPermission(::submit)) return
        run { pair(endpoint, code) }
    }

    private fun run(step: suspend () -> Unit) {
        _state.update { it.copy(open = true, busy = true, error = null) }
        scope.launch {
            try {
                step()
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    private suspend fun findOut(endpoint: SxmicEndpoint) {
        val id = when (val answer = service.identify(endpoint, pinned = null)) {
            is SxmicOutcome.Failed -> return fail(SxmicErrorText.forFailure(answer.failure))
            is SxmicOutcome.Ok -> sxmicComputerId(answer.value)
        }
        val known = session.computers.list.value.byId(id) ?: return askForCode(replacing = null, rejectedBy = null)
        when (val answer = service.checkKey(known.pairing.withEndpoint(endpoint))) {
            is SxmicOutcome.Ok -> moveTo(known, endpoint)

            is SxmicOutcome.Failed ->
                if (answer.failure.isUnauthenticated()) {
                    askForCode(replacing = id, rejectedBy = known.label)
                } else {
                    fail(SxmicErrorText.forFailure(answer.failure))
                }
        }
    }

    private suspend fun moveTo(known: SxmicComputer, endpoint: SxmicEndpoint) {
        val moved = session.computers.move(known.id, endpoint) ?: return fail(R.string.sxmic_error_address_save)
        finish(moved, SxmicMessage(R.string.sxmic_address_updated, moved.label))
    }

    private fun askForCode(replacing: String?, rejectedBy: String?) {
        this.replacing = replacing
        _state.update { it.copy(codeStep = true, rejectedBy = rejectedBy) }
    }

    private suspend fun pair(endpoint: SxmicEndpoint, code: String) {
        val name = deviceName()
        when (val outcome = service.pair(endpoint, code, name, build)) {
            is SxmicOutcome.Ok -> {
                _code.value = ""
                val added = session.computers.add(outcome.value.toComputer(name), replacing)
                    ?: return fail(R.string.sxmic_error_save)
                finish(added, SxmicMessage(R.string.sxmic_paired_message, added.label))
            }

            is SxmicOutcome.Failed -> {
                // The computer closes its session on any attempt it received, so its code is spent.
                if (outcome.failure.reachedTheComputer()) _code.value = ""
                fail(SxmicErrorText.forFailure(outcome.failure))
            }
        }
    }

    private fun finish(computer: SxmicComputer, message: SxmicMessage) {
        // A transfer accepted meanwhile keeps its computer; the new one is saved all the same.
        if (session.lockNow() == null) session.makeCurrent(computer.pairing)
        replacing = null
        _address.value = ""
        _state.value = SxmicFormState()
        onDone(message)
    }

    private fun fail(@StringRes message: Int) = _state.update { it.copy(open = true, error = message) }

    private fun SxmicFailure.reachedTheComputer(): Boolean =
        this != SxmicFailure.Unreachable && this != SxmicFailure.TlsFailed

    private fun SxmicPairingResult.toComputer(phoneName: String) = SxmicComputer(
        pairing = SxmicPairing(
            deviceId = deviceId,
            deviceName = phoneName,
            fingerprint = fingerprint,
            endpoint = endpoint,
            heartbeatSeconds = heartbeatSeconds,
            deviceKey = deviceKey,
        ),
        name = computerName,
    )
}

/** Records that cannot be read now may be read again, so they count; damaged ones go with the next pairing. */
internal val SxmicComputerList.isFull: Boolean
    get() = computers.size + locked >= FileSxmicComputerStore.MAX_COMPUTERS
