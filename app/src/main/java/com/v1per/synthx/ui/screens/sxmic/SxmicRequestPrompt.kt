package com.v1per.synthx.ui.screens.sxmic

import com.v1per.synthx.data.sxmic.SxmicErrorCode
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicMetadataLimits
import com.v1per.synthx.data.sxmic.SxmicRequest
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import com.v1per.synthx.data.sxmic.sync.SxmicSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The request that waits for Accept or Decline ([SxmicSyncUiState.prompt]) and whether the popup asks about it. The
 * popup shows only what an answer confirmed since synthX came on screen, and never a request put off with [later].
 * It closes by itself once the request's time is up, even while the computer cannot be reached.
 */
internal class SxmicRequestPrompt(
    private val session: SxmicSession,
    private val state: MutableStateFlow<SxmicSyncUiState>,
    private val scope: CoroutineScope,
    /** The number of songs a `metadata` request would send now; null when the database cannot be read. */
    private val songCount: suspend (SxmicMetadataLimits) -> Int?,
) {
    /** The requests put off here; they are asked about only on the page. */
    private val putOff = mutableSetOf<String>()
    private var songCountFor: Pair<String, Int?>? = null
    private var expiry: Job? = null

    suspend fun show(request: SxmicRequest) {
        val left = session.millisUntilExpiry(request)
        if (left != null && left <= 0) return clear()
        val ownSongs = if (request.kind == SxmicRequestKind.METADATA) songCountOf(request) else null
        val pairing = session.state.value.pairing
        val computer = session.computers.list.value.byId(pairing?.computerId)?.label
        state.update {
            val same = it.prompt?.requestId == request.id
            it.copy(
                prompt = request.toPrompt(ownSongs, computer),
                promptDialogVisible = request.id !in putOff,
                promptError = if (same) it.promptError else null,
                // A new request starts with the box unticked.
                alwaysAllow = same && it.alwaysAllow,
                job = null,
                cancelNotice = it.cancelNotice.takeIf { notice -> notice == SxmicCancelNotice.WAITING },
            )
        }
        expiry?.cancel()
        expiry = left?.let {
            scope.launch {
                delay(it)
                state.update { now -> if (now.prompt?.requestId == request.id) now.withoutPrompt() else now }
            }
        }
    }

    fun clear() {
        expiry?.cancel()
        state.update { it.withoutPrompt() }
    }

    /** Closes the popup for good; the page keeps asking until the request expires. */
    fun later() {
        val prompt = state.value.prompt ?: return
        putOff += prompt.requestId
        hide()
    }

    /** Closes the popup until an answer confirms the request again. */
    fun hide() = state.update { it.copy(promptDialogVisible = false) }

    /** Accept failed: the request is gone, or it can be tried again. */
    fun onAcceptFailed(failure: SxmicFailure) = if (failure.saysClosed()) gone() else showError(failure)

    /** Accept came too late. */
    fun gone() {
        clear()
        state.update { it.copy(requestGone = true) }
    }

    fun onDeclineFailed(failure: SxmicFailure) = if (failure.saysClosed()) clear() else showError(failure)

    private fun showError(failure: SxmicFailure) =
        state.update { it.copy(promptError = SxmicErrorText.forFailure(failure)) }

    private fun SxmicFailure.saysClosed(): Boolean = this is SxmicFailure.Server &&
        (code == SxmicErrorCode.REQUEST_CLOSED || code == SxmicErrorCode.NOT_FOUND)

    /** The phone's own song count for a `metadata` prompt, read once per request. */
    private suspend fun songCountOf(request: SxmicRequest): Int? {
        songCountFor?.takeIf { it.first == request.id }?.let { return it.second }
        val count = songCount(request.metadataLimits ?: SxmicMetadataLimits.DEFAULT)
        songCountFor = request.id to count
        return count
    }
}
