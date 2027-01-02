package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicJob
import com.v1per.synthx.data.sxmic.SxmicProblem
import com.v1per.synthx.data.sxmic.SxmicRequestState

/** A running job as the page and the notification show it: counts only. */
data class SxmicJobProgress(
    val requestId: String,
    val jobId: String,
    val mode: String?,
    val phase: String?,
    val state: SxmicRequestState,
    val queuePosition: Int?,
    val songsDone: Long,
    val songsTotal: Long,
    val bytesDone: Long,
    val bytesTotal: Long,
    val vectorsAcked: Long,
    val vectorsTotal: Long,
    val mayDisconnect: Boolean,
    /** True while the PC does not answer and the runner keeps trying. */
    val reconnecting: Boolean = false,
    /** The user paused computing on the PC. */
    val computePaused: Boolean = false,
    /** Songs are being sent now; false while the phone only waits. */
    val sendingSongs: Boolean = false,
    /** The request's pause, failure or end reason as sent. */
    val reason: String? = null,
)

/** How a run of the job ended. Cancellation (Stop, Android's time limit) is not an outcome: it propagates. */
sealed interface SxmicRunOutcome {
    /** `next.action` was `done`: the request has ended; [job] holds its final state. */
    data class Finished(val job: SxmicJob) : SxmicRunOutcome

    /** The request is paused (by the PC, or a pause from another place): the service stops and the page shows it. */
    data class Paused(val job: SxmicJob) : SxmicRunOutcome

    /**
     * Every song is sent and nothing can be pulled now: the PC computes alone (PROTOCOL.md 10.2), or does not answer.
     * The run goes on by itself once vectors can be pulled.
     */
    data object MayDisconnect : SxmicRunOutcome

    /** No answer from the PC for [SxmicJobRunner.UNREACHABLE_LIMIT_MS]: pause `pc_unreachable`. */
    data object PcUnreachable : SxmicRunOutcome

    /** The PC answered 401: the pairing was removed there. */
    data object PairingLost : SxmicRunOutcome

    /** `GET /jobs/{job}` answered 404: the PC no longer knows the job. */
    data object JobGone : SxmicRunOutcome

    /** The phone reported [problem] (`report`): the request has failed. */
    data class Reported(val problem: SxmicProblem) : SxmicRunOutcome

    /** A failure that repeating does not help (another certificate, no TLS 1.3, or 8 failed steps in a row). */
    data class Stopped(val failure: SxmicFailure) : SxmicRunOutcome

    /** The song database is closed for a restore, which ends in a restart; the job resumes like after a reboot. */
    data object Interrupted : SxmicRunOutcome
}

/** The vector database is full: the phone reports `phone_storage_full`. */
class SxmicVectorStorageFullException(cause: Throwable) : Exception("The vector database is full", cause)

/** The vector database failed otherwise: the phone reports `phone_error`. */
class SxmicVectorStoreException(cause: Throwable) : Exception("The vector database failed", cause)
