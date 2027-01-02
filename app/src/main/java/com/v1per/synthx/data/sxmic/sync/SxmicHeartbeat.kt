package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.sxmic.SxmicComputer
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicPermissionCheck
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import com.v1per.synthx.data.sxmic.SxmicService
import com.v1per.synthx.data.sxmic.isUnauthenticated
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/**
 * What one beat of the session's loop does: a round of the automatic choice while no computer has answered yet, else
 * one ping of the current computer. Results go to the session's [state].
 */
internal class SxmicHeartbeat(
    private val state: MutableStateFlow<SxmicSessionState>,
    private val computers: SxmicComputers,
    private val service: SxmicService,
    private val permission: SxmicPermissionCheck,
    /** Looks for a computer at another address for the given time, and saves the one it was found at. */
    private val findMoved: suspend (SxmicComputer, Long) -> SxmicComputer?,
    /**
     * Tells the computer that knows this phone as the given device what waits for it: how deliveries of plays ended, and
     * what was cancelled here; why not, if it fails.
     */
    private val tellWaiting: suspend (deviceId: String) -> SxmicFailure?,
    private val libraryCheck: SxmicLibraryCheck,
    private val clock: () -> Long,
    /** The computer with this ID is being unpaired: its 401 is no news. */
    private val isLeaving: (String) -> Boolean,
    /** The computer with this ID answered 401: this phone was removed there. */
    private val removedThere: suspend (String) -> Unit,
) {
    suspend fun beat(): SxmicBeat = if (state.value.choosing) chooseOnce() else pingOnce()

    /**
     * One round of the automatic choice: the computer that wins is current from then on and is pinged at once. When
     * none answers the last used one shows why, and the next round follows later.
     */
    private suspend fun chooseOnce(): SxmicBeat {
        val candidates = computers.list.value.byLastUse
        if (!mayConnect()) return SxmicBeat.FAILED
        val failures = ConcurrentHashMap<String, SxmicFailure>()
        val search: suspend (SxmicComputer) -> SxmicComputer? = { findMoved(it, SxmicComputerPicker.GRACE_MS) }
        val found = SxmicComputerPicker(search = search) { computer ->
            when (val answer = service.identify(computer.pairing.endpoint, computer.pairing.fingerprint)) {
                is SxmicOutcome.Ok -> true

                is SxmicOutcome.Failed -> {
                    failures[computer.id] = answer.failure
                    false
                }
            }
        }.pick(candidates)
        if (found != null) {
            state.update {
                if (it.choosing) it.copy(pairing = found.pairing, choosing = false, link = SxmicLink.CHECKING) else it
            }
            return pingOnce()
        }
        state.update { if (it.choosing) it.failed(it.pairing?.let { p -> failures[p.computerId] }) else it }
        return SxmicBeat.FAILED
    }

    /** The state after the current computer could not be used because of [failure]. */
    private fun SxmicSessionState.failed(failure: SxmicFailure?): SxmicSessionState = when {
        failure == null || failure == SxmicFailure.Unreachable ->
            copy(link = SxmicLink.NOT_REACHABLE, failure = SxmicFailure.Unreachable)

        // Another saved computer has this address now: the one meant is just not there.
        failure is SxmicFailure.IdentityChanged && computers.list.value.byId(failure.seenComputerId) != null ->
            copy(link = SxmicLink.NOT_REACHABLE, failure = SxmicFailure.Unreachable)

        failure is SxmicFailure.IdentityChanged -> copy(link = SxmicLink.IDENTITY_CHANGED, failure = failure)

        else -> copy(link = SxmicLink.FAILED, failure = failure)
    }

    /** Without the local network permission nothing is sent; the later beats only look whether it was granted. */
    private fun mayConnect(): Boolean {
        if (permission.granted()) return true
        state.update { it.copy(link = SxmicLink.PERMISSION_NEEDED, failure = null) }
        return false
    }

    /** The next beat's computer is another one, or there is none any more. */
    private fun replaced(): SxmicBeat = if (state.value.pairing == null) SxmicBeat.NOTHING_TO_DO else SxmicBeat.ANSWERED

    private suspend fun pingOnce(): SxmicBeat {
        val pairing = state.value.pairing ?: return SxmicBeat.NOTHING_TO_DO
        if (!mayConnect()) return SxmicBeat.FAILED
        // This goes before anything else, so what the computer answers next takes it into account.
        val cut = tellWaiting(pairing.deviceId)?.takeIf { it !is SxmicFailure.Server || it.isUnauthenticated() }
        val outcome = if (cut == null) service.ping(pairing) else SxmicOutcome.Failed(cut)
        // The pairing may have been replaced or forgotten while the ping was in flight.
        if (state.value.pairing !== pairing) return replaced()
        return when (outcome) {
            is SxmicOutcome.Ok -> {
                val requests = outcome.value.requests
                computers.noteConnected(pairing.computerId, outcome.value.computerName)
                if (state.value.pairing !== pairing) return replaced()
                requests.firstOrNull { it.kind == SxmicRequestKind.LIBRARY_CHECK }
                    ?.let { libraryCheck.answer(it.id, pairing.deviceId) }
                state.update {
                    it.copy(
                        link = SxmicLink.CONNECTED,
                        failure = null,
                        lastContactMillis = clock(),
                        openRequest = requests.firstOrNull { request ->
                            request.kind != SxmicRequestKind.UNKNOWN && request.kind != SxmicRequestKind.LIBRARY_CHECK
                        },
                        serverAheadMillis = outcome.value.serverTimeSeconds * MILLIS_PER_SECOND - clock(),
                        answers = it.answers + 1,
                    )
                }
                SxmicBeat.ANSWERED
            }

            is SxmicOutcome.Failed -> {
                val failure = outcome.failure
                if (failure.isUnauthenticated()) {
                    if (isLeaving(pairing.computerId)) return SxmicBeat.NOTHING_TO_DO
                    // Not cut short by a wake: the pairing and its "Always allow" choice go together.
                    withContext(NonCancellable) { removedThere(pairing.computerId) }
                    return replaced()
                }
                state.update { if (it.pairing === pairing) it.failed(failure) else it }
                SxmicBeat.FAILED
            }
        }
    }

    private companion object {
        const val MILLIS_PER_SECOND = 1_000L
    }
}
