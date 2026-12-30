package com.v1per.synthx.ui.screens.sxmic

/** What the app shows above everything else. */
internal sealed interface SxmicPopupContent {
    data class Ask(val prompt: SxmicTransferPrompt) : SxmicPopupContent

    data object RequestGone : SxmicPopupContent
}

/**
 * Lets the popup open only while nothing else is in front. What is open already stays, whatever opens next, and only
 * one thing is shown at a time.
 */
internal class SxmicPopupGate {
    private var gone = false
    private var requestId: String? = null

    /** What to show for [state]; [clear]: no other dialog is open and nothing of Android's is in front. */
    fun show(state: SxmicSyncUiState, clear: Boolean): SxmicPopupContent? {
        gone = state.requestGone && (gone || clear)
        val prompt = state.prompt?.takeIf { state.promptDialogVisible }
        requestId = prompt?.requestId?.takeIf { !gone && (it == requestId || clear) }
        return when {
            gone -> SxmicPopupContent.RequestGone
            prompt != null && requestId != null -> SxmicPopupContent.Ask(prompt)
            else -> null
        }
    }
}
