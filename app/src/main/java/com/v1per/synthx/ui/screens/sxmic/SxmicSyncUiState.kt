package com.v1per.synthx.ui.screens.sxmic

import androidx.annotation.StringRes
import com.v1per.synthx.data.sxmic.SxmicJob
import com.v1per.synthx.data.sxmic.SxmicNextAction
import com.v1per.synthx.data.sxmic.SxmicPauseReason
import com.v1per.synthx.data.sxmic.SxmicHistoryParams
import com.v1per.synthx.data.sxmic.SxmicRequest
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import com.v1per.synthx.data.sxmic.SxmicRequestState
import com.v1per.synthx.data.sxmic.SxmicTransferMode
import com.v1per.synthx.data.sxmic.SxmicUndoParams
import com.v1per.synthx.data.sxmic.sync.SxmicJobProgress
import com.v1per.synthx.data.sxmic.sync.SxmicJobState

/** A transfer, deliver, metadata, history or history_undo request waiting for Accept or Decline. Counts only. */
data class SxmicTransferPrompt(
    val requestId: String,
    val kind: SxmicRequestKind,
    val mode: SxmicTransferMode?,
    val songs: Long,
    val bytes: Long,
    val vectors: Long,
    /** A `metadata` request only: how many songs this phone would send; null when it could not be counted. */
    val ownSongs: Int? = null,
    /** A `history` request only: the plays and songs of the delivery. */
    val history: SxmicHistoryParams? = null,
    /** A `history_undo` request only: the delivery's rows and date. */
    val undo: SxmicUndoParams? = null,
    /** The name of the computer that asks. */
    val computer: String? = null,
)

/** The job section: the request's state, the phase and the counts. Never a song detail. */
data class SxmicJobView(
    val requestId: String,
    val kind: SxmicRequestKind,
    val state: SxmicRequestState,
    /** The request's reason as sent (pause, failure or end reason), mapped to text by SxmicSyncText. */
    val reason: String? = null,
    val phase: String? = null,
    val queuePosition: Int? = null,
    val songsDone: Long = 0,
    val songsTotal: Long = 0,
    val bytesDone: Long = 0,
    val bytesTotal: Long = 0,
    val vectorsAcked: Long = 0,
    val vectorsTotal: Long = 0,
    val mayDisconnect: Boolean = false,
    /** The transfer service runs: the section offers Stop. */
    val running: Boolean = false,
    val reconnecting: Boolean = false,
    /** The user paused computing on the PC; [sendingSongs] is false while this phone only waits. */
    val computePaused: Boolean = false,
    val sendingSongs: Boolean = false,
    /** How it ended, as recorded; the section then says the same as the transaction. */
    val end: SxmicTransactionRow? = null,
) {
    val isOver: Boolean get() = end != null || !state.isOpen
}

/** What is left to say of a transfer the user cancelled here. */
enum class SxmicCancelNotice {
    /** Its computer has yet to answer. */
    WAITING,

    /** Its computer, an older sXmic, only knows that the user stopped it. */
    LISTED_THERE,
}

/** "Resume transfer?": [reason] null means the service stopped after errors and is started again. */
data class SxmicResumeOffer(val requestId: String, val reason: SxmicPauseReason?, val paused: Boolean)

data class SxmicSyncUiState(
    val prompt: SxmicTransferPrompt? = null,
    /** The popup asks about [prompt]; otherwise the page does. */
    val promptDialogVisible: Boolean = false,
    /** Why the last answer to [prompt] did not reach the computer. */
    @param:StringRes val promptError: Int? = null,
    /** Accept came too late: the computer had already closed the request. */
    val requestGone: Boolean = false,
    /** "Always allow for this PC" is ticked on the open metadata prompt. */
    val alwaysAllow: Boolean = false,
    val job: SxmicJobView? = null,
    val resume: SxmicResumeOffer? = null,
    val resumeDialogVisible: Boolean = false,
    /** This phone holds a transfer: the section offers Cancel transfer, whether or not the computer answers. */
    val stored: Boolean = false,
    val cancelNotice: SxmicCancelNotice? = null,
    /** An answer (accept, decline, resume) is on its way to the PC. */
    val busy: Boolean = false,
    @param:StringRes val error: Int? = null,
)

internal fun SxmicRequest.toPrompt(ownSongs: Int? = null, computer: String? = null) =
    SxmicTransferPrompt(id, kind, mode, songs, bytes, vectors, ownSongs, history, undo, computer)

/** Without the prompt: it was answered, or the request is no longer open. */
internal fun SxmicSyncUiState.withoutPrompt() = copy(prompt = null, promptDialogVisible = false, promptError = null)

/** The request alone, before the job's counts are known. */
internal fun SxmicRequest.toJobView(running: Boolean = false) = SxmicJobView(
    requestId = id,
    kind = kind,
    state = state,
    reason = reason,
    phase = job?.phase,
    songsTotal = songs,
    bytesTotal = bytes,
    vectorsTotal = vectors,
    mayDisconnect = job?.mayDisconnect ?: false,
    running = running,
)

/** The accepted request as this phone keeps it, with the computer that knows this phone as [deviceId]. */
internal fun SxmicRequest.toStoredJob(deviceId: String, jobId: String, serviceRunning: Boolean) = SxmicJobState(
    deviceId = deviceId,
    requestId = id,
    jobId = jobId,
    kind = kind.wire,
    mode = mode?.wire,
    songs = songs,
    bytes = bytes,
    vectors = vectors,
    serviceRunning = serviceRunning,
)

/** The stored job while its computer has not answered: what this phone knows by itself. */
internal fun SxmicJobState.toJobView(serviceRunning: Boolean): SxmicJobView {
    val pause = when {
        serviceRunning -> null

        // The service ran when the process ended.
        this.serviceRunning -> SxmicPauseReason.REBOOT.wire

        stoppedOnError -> SxmicSyncText.STOPPED_ON_ERROR

        else -> lastPause
    }
    return SxmicJobView(
        requestId = requestId,
        kind = SxmicRequestKind.fromWire(kind),
        state = if (pause == null) SxmicRequestState.IN_PROGRESS else SxmicRequestState.PAUSED,
        reason = pause,
        songsTotal = songs,
        bytesTotal = bytes,
        vectorsTotal = vectors,
        running = serviceRunning,
    )
}

internal fun SxmicJob.toJobView(kind: SxmicRequestKind) = SxmicJobView(
    requestId = requestId,
    kind = kind,
    state = state,
    reason = reason,
    phase = phase,
    queuePosition = queuePosition,
    songsDone = uploadDoneSongs,
    songsTotal = uploadSongs,
    bytesDone = uploadDoneBytes,
    bytesTotal = uploadBytes,
    vectorsAcked = deliverAcked,
    vectorsTotal = deliverVectors,
    mayDisconnect = mayDisconnect,
    computePaused = computePaused,
    sendingSongs = next is SxmicNextAction.Upload,
)

internal fun SxmicJobProgress.toJobView(kind: SxmicRequestKind) = SxmicJobView(
    requestId = requestId,
    kind = kind,
    state = state,
    reason = reason,
    phase = phase,
    queuePosition = queuePosition,
    songsDone = songsDone,
    songsTotal = songsTotal,
    bytesDone = bytesDone,
    bytesTotal = bytesTotal,
    vectorsAcked = vectorsAcked,
    vectorsTotal = vectorsTotal,
    mayDisconnect = mayDisconnect,
    running = true,
    reconnecting = reconnecting,
    computePaused = computePaused,
    sendingSongs = sendingSongs,
)
