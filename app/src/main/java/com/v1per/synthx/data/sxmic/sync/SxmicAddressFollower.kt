package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.sxmic.SxmicComputer
import com.v1per.synthx.data.sxmic.SxmicEndpoint
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Looks for computers that do not answer at their saved address, and hands their new one to [onProven]. It never
 * chooses a computer: it looks for the current one only, or for all of them while the automatic choice finds none.
 *
 * While a transfer runs it looks for that transfer's computer, whenever the transfer cannot reach it.
 */
internal class SxmicAddressFollower(
    private val finder: SxmicAddressFinder,
    private val session: StateFlow<SxmicSessionState>,
    private val computers: StateFlow<SxmicComputerList>,
    private val transferRunning: StateFlow<Boolean>,
    private val onProven: suspend (SxmicComputer, SxmicEndpoint) -> Unit,
) {
    private data class Wanted(val ids: Set<String>, val request: Int)

    private val requests = MutableStateFlow(0)

    /** The ID of the computer that the running transfer cannot reach. */
    private val lostByTransfer = MutableStateFlow<String?>(null)

    /** The app and the transfer service may both ask to follow; one does. */
    private val following = Mutex()

    /** Something changed that may have brought a missing computer back: search now, not when the wait is over. */
    fun searchAgain() = requests.update { it + 1 }

    fun noteTransfer(lost: String?) {
        lostByTransfer.value = lost
    }

    /**
     * Searches for [SEARCH_MS] at once and as a computer goes missing, and then again every [EVERY_MS] while it stays
     * missing. Runs until cancelled.
     */
    suspend fun follow(): Unit = following.withLock {
        combine(session, computers, transferRunning, lostByTransfer, requests) { state, list, running, lost, request ->
            Wanted(if (running) setOfNotNull(lost) else state.missing(list), request)
        }.distinctUntilChanged().collectLatest { wanted ->
            while (wanted.ids.isNotEmpty()) {
                finder.search(computers.value.byLastUse.filter { it.id in wanted.ids }, SEARCH_MS, onProven)
                delay(EVERY_MS)
            }
        }
    }

    private fun SxmicSessionState.missing(list: SxmicComputerList): Set<String> = when {
        link != SxmicLink.NOT_REACHABLE && link != SxmicLink.IDENTITY_CHANGED -> emptySet()
        choosing -> list.computers.mapTo(mutableSetOf()) { it.id }
        else -> setOfNotNull(pairing?.computerId)
    }

    companion object {
        const val SEARCH_MS = 8_000L
        const val EVERY_MS = 5 * 60 * 1_000L
    }
}
