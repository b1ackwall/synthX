package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.sxmic.LibraryChangeWire
import com.v1per.synthx.data.sxmic.SxmicBackoff
import com.v1per.synthx.data.sxmic.SxmicErrorCode
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicJob
import com.v1per.synthx.data.sxmic.SxmicNextAction
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicProblem
import com.v1per.synthx.data.sxmic.SxmicRequestState
import com.v1per.synthx.data.sxmic.SxmicSkipReason
import com.v1per.synthx.data.sxmic.SxmicSongId
import com.v1per.synthx.data.sxmic.SxmicSourceException
import com.v1per.synthx.data.sxmic.SxmicSyncApi
import com.v1per.synthx.data.sxmic.SxmicSyncLimits
import com.v1per.synthx.data.sxmic.SxmicUploadReader
import com.v1per.synthx.data.sxmic.SxmicUploadSong
import com.v1per.synthx.data.sxmic.SxmicUploadState
import com.v1per.synthx.data.sxmic.SxmicVectorBatch
import com.v1per.synthx.data.sxmic.SxmicVectorMessage
import com.v1per.synthx.data.sxmic.isUnauthenticated
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.selects.select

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

    /** Download mode with every song sent and nothing to pull: the PC computes alone (PROTOCOL.md 10.2). */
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

/**
 * Drives one accepted job by `GET /sync/v1/jobs/{job}` and its `next.action` only (PROTOCOL.md 7.8 to 7.13), the
 * same way for download and stream mode: upload (one song at a time), pull, reconcile, wait, done. After every
 * step it asks the job again; a broken upload, a `not_requested` or any other refused step does the same, after a
 * back-off wait. Network and 5xx failures of one call are retried with [backoff].
 */
internal class SxmicJobRunner(
    private val api: SxmicSyncApi,
    private val files: SxmicSongFiles,
    private val vectors: SxmicVectorStore,
    private val library: suspend () -> SxmicLibraryState?,
    private val backoff: SxmicBackoff = SxmicBackoff(),
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    private val clock: () -> Long = System::currentTimeMillis,
    private val onProgress: (SxmicJobProgress) -> Unit = {},
    /** Called with true as a call finds the PC unreachable, and with false once one gets through. */
    private val onReach: (lost: Boolean) -> Unit = {},
    private val unreachableLimitMs: Long = UNREACHABLE_LIMIT_MS,
) {
    private sealed interface Step {
        data object Ok : Step

        data class Failed(val failure: SxmicFailure) : Step

        data class End(val outcome: SxmicRunOutcome) : Step
    }

    private var unreachableSince: Long? = null
    private val songFailures = HashMap<String, Int>()

    /** The songs of stored messages whose acknowledgement got no answer, with the version each held before. */
    private val unacknowledged = HashMap<String, String?>()
    private var lastJob: SxmicJob? = null

    @Volatile private var computePaused = false

    suspend fun run(jobId: String): SxmicRunOutcome {
        var failedSteps = 0
        var lastFailure: SxmicFailure = SxmicFailure.Unreachable
        while (true) {
            if (failedSteps > 0) {
                if (failedSteps >= backoff.maxAttempts) return endAfter(lastFailure)
                sleep(backoff.delayMillis(failedSteps - 1))
            }
            val job = when (val answer = call { api.job(jobId) }) {
                is SxmicOutcome.Ok -> answer.value

                is SxmicOutcome.Failed -> {
                    val failure = answer.failure
                    if (failure is SxmicFailure.Server && failure.code == SxmicErrorCode.NOT_FOUND) {
                        return SxmicRunOutcome.JobGone
                    }
                    terminal(failure)?.let { return it }
                    lastFailure = failure
                    failedSteps++
                    continue
                }
            }
            lastJob = job
            computePaused = job.computePaused
            publish(job)
            val step = when (val next = job.next) {
                SxmicNextAction.Done -> return SxmicRunOutcome.Finished(job)
                is SxmicNextAction.Upload -> watched(job) { uploadAll(job, next.songs) }
                is SxmicNextAction.Pull -> pull(job)
                is SxmicNextAction.Reconcile -> reconcile(job, next.round)
                is SxmicNextAction.Wait -> waitStep(job, next)
            }
            when (step) {
                Step.Ok -> failedSteps = 0

                is Step.End -> return step.outcome

                is Step.Failed -> {
                    terminal(step.failure)?.let { return it }
                    lastFailure = step.failure
                    failedSteps++
                }
            }
        }
    }

    private suspend fun waitStep(job: SxmicJob, next: SxmicNextAction.Wait): Step {
        if (job.state == SxmicRequestState.PAUSED) return Step.End(SxmicRunOutcome.Paused(job))
        if (job.mode == MODE_DOWNLOAD && job.mayDisconnect && job.deliverAvailable == 0L) {
            return Step.End(SxmicRunOutcome.MayDisconnect)
        }
        sleep(next.retrySeconds * MILLIS_PER_SECOND)
        return Step.Ok
    }

    /**
     * Runs [upload] while asking for the job every [WATCH_EVERY_MS]: a request that ends on the PC stops the song being
     * sent, however large it is, and a pause of computing there shows.
     */
    private suspend fun watched(job: SxmicJob, upload: suspend () -> Step): Step = coroutineScope {
        val sent = async { upload() }
        val ended = async { endedOnPc(job.id) }
        select {
            sent.onAwait { it }
            ended.onAwait {
                publish(it)
                Step.End(SxmicRunOutcome.Finished(it))
            }
        }.also { coroutineContext.cancelChildren() }
    }

    /** Returns the job once its request has ended. */
    private suspend fun endedOnPc(jobId: String): SxmicJob {
        while (true) {
            delay(WATCH_EVERY_MS)
            val job = (api.job(jobId) as? SxmicOutcome.Ok)?.value ?: continue
            if (job.next == SxmicNextAction.Done) return job
            computePaused = job.computePaused
        }
    }

    private suspend fun uploadAll(job: SxmicJob, songs: List<SxmicUploadSong>): Step {
        for (song in songs) {
            val step = uploadOne(job, song)
            if (step != Step.Ok) return step
        }
        return Step.Ok
    }

    private suspend fun uploadOne(job: SxmicJob, song: SxmicUploadSong): Step {
        if (!SxmicSongId.isSongId(song.id)) return Step.Failed(SxmicFailure.MalformedResponse)
        if (song.size !in 1..SxmicSyncLimits.MAX_SONG_BYTES) return skip(job, song, SxmicSkipReason.CHANGED)
        if ((songFailures[song.id] ?: 0) >= MAX_SONG_FAILURES) return skip(job, song, SxmicSkipReason.UNREADABLE)
        val sent = try {
            files.withSongHold(song.id) { sendLocked(job, song) }
        } catch (_: IllegalStateException) {
            return Step.End(SxmicRunOutcome.Interrupted)
        }
        return when (sent) {
            is SendResult.Skip -> skip(job, song, sent.reason)
            is SendResult.Answer -> afterUpload(job, song, sent)
        }
    }

    private sealed interface SendResult {
        data class Skip(val reason: SxmicSkipReason) : SendResult

        data class Answer(val outcome: SxmicOutcome<SxmicUploadState>, val sha256Hex: String?) : SendResult
    }

    /** Under the song's lock: look the row up again, check the size, then stream the file once. */
    private suspend fun sendLocked(job: SxmicJob, song: SxmicUploadSong): SendResult {
        val file = files.lookup(song.id) ?: return SendResult.Skip(SxmicSkipReason.MISSING)
        val size = files.size(file) ?: return SendResult.Skip(SxmicSkipReason.MISSING)
        if (size != song.size) return SendResult.Skip(SxmicSkipReason.CHANGED)
        val input = files.open(file) ?: return SendResult.Skip(SxmicSkipReason.UNREADABLE)
        var lastPublished = 0L
        val reader = SxmicUploadReader(song, input) { bytes ->
            val now = clock()
            if (now - lastPublished >= PROGRESS_EVERY_MS) {
                lastPublished = now
                publish(job, inFlightBytes = bytes)
            }
        }
        return try {
            input.use { SendResult.Answer(api.upload(job.id, song, reader), reader.sha256Hex) }
        } catch (e: SxmicSourceException) {
            SendResult.Skip(e.reason)
        }
    }

    private suspend fun afterUpload(job: SxmicJob, song: SxmicUploadSong, sent: SendResult.Answer): Step =
        when (val outcome = sent.outcome) {
            is SxmicOutcome.Ok -> if (outcome.value == SxmicUploadState.RECEIVED) {
                complete(job, song, checkNotNull(sent.sha256Hex) { "A received upload has its SHA-256" })
            } else {
                // Verified already, or no longer needed: nothing more to send for this song.
                Step.Ok
            }

            is SxmicOutcome.Failed -> {
                val failure = outcome.failure
                when {
                    failure is SxmicFailure.Server && failure.code == SxmicErrorCode.SIZE_MISMATCH ->
                        skip(job, song, SxmicSkipReason.CHANGED)

                    failure is SxmicFailure.Server && failure.code == SxmicErrorCode.ID_MISMATCH -> {
                        // The ID was recomputed while streaming and matched, so the bytes were damaged on the way:
                        // send again, a few times at most.
                        noteSongFailure(song)
                        Step.Failed(failure)
                    }

                    // A broken write, or the PC refused the song: ask the job what to do.
                    else -> Step.Failed(failure)
                }
            }
        }

    private suspend fun complete(job: SxmicJob, song: SxmicUploadSong, sha256Hex: String): Step =
        when (val answer = call { api.completeSong(job.id, song.id, sha256Hex) }) {
            is SxmicOutcome.Ok -> {
                songFailures.remove(song.id)
                Step.Ok
            }

            is SxmicOutcome.Failed -> {
                val failure = answer.failure
                if (failure is SxmicFailure.Server &&
                    failure.code == SxmicErrorCode.CONTENT_MISMATCH
                ) {
                    noteSongFailure(song)
                }
                Step.Failed(failure)
            }
        }

    private suspend fun skip(job: SxmicJob, song: SxmicUploadSong, reason: SxmicSkipReason): Step =
        when (val answer = call { api.skipSong(job.id, song.id, reason) }) {
            is SxmicOutcome.Ok -> Step.Ok

            is SxmicOutcome.Failed -> {
                val failure = answer.failure
                val settled = failure is SxmicFailure.Server &&
                    (failure.code == SxmicErrorCode.NOT_SKIPPABLE || failure.code == SxmicErrorCode.SONG_SKIPPED)
                if (settled) Step.Ok else Step.Failed(failure)
            }
        }

    private suspend fun pull(job: SxmicJob): Step {
        val message = when (val answer = call { api.pullVectors(job.id, SxmicSyncLimits.VECTORS_PER_MESSAGE) }) {
            is SxmicOutcome.Failed -> return Step.Failed(answer.failure)
            is SxmicOutcome.Ok -> answer.value
        }
        if (message == null) {
            sleep(SxmicNextAction.DEFAULT_RETRY_SECONDS * MILLIS_PER_SECOND)
            return Step.Ok
        }
        val batch = when (val decoded = SxmicVectorMessage.decode(message)) {
            // Discarded whole; the next pull sends it again.
            is SxmicVectorMessage.Result.Rejected -> return Step.Failed(SxmicFailure.MalformedResponse)

            is SxmicVectorMessage.Result.Accepted -> decoded.batch
        }
        val before = library()
        try {
            vectors.store(batch)
        } catch (_: SxmicVectorStorageFullException) {
            return report(job, SxmicProblem.PHONE_STORAGE_FULL)
        } catch (_: SxmicVectorStoreException) {
            return report(job, SxmicProblem.PHONE_ERROR)
        }
        val change = changeOf(before, batch)
        return when (val acked = call { api.ack(job.id, batch.checksumHex, batch.ids, change) }) {
            is SxmicOutcome.Ok -> {
                unacknowledged.clear()
                Step.Ok
            }

            is SxmicOutcome.Failed -> Step.Failed(acked.failure)
        }
    }

    /**
     * The library's fingerprints without and with [batch] (PROTOCOL.md 7.18), from the library as it was read before
     * the batch was stored. The PC sends every unacknowledged vector again, so a song of an earlier message that this
     * one holds too was never acknowledged and counts as not stored yet; one it does not hold was, and only the
     * answer was lost.
     */
    private fun changeOf(state: SxmicLibraryState?, batch: SxmicVectorBatch): LibraryChangeWire? {
        unacknowledged.keys.retainAll(batch.ids.toSet())
        if (state == null) return null
        for (id in batch.ids) if (id !in unacknowledged) unacknowledged[id] = state.versions[id]
        val before = HashMap(state.versions)
        for ((id, version) in unacknowledged) if (version == null) before.remove(id) else before[id] = version
        val after = before + batch.ids.associateWith { batch.version }
        return LibraryChangeWire(state.fingerprint(before), state.fingerprint(after))
    }

    private suspend fun reconcile(job: SxmicJob, round: Int): Step {
        val held = vectors.heldIds(SxmicVectorMessage.VECTOR_VERSION)
        val chunks = held.chunked(SxmicSyncLimits.RECONCILE_CHUNK_IDS).ifEmpty { listOf(emptyList()) }
        for (index in chunks.indices) sendHeld(job, round, chunks, index)?.let { return it }
        repeat(MAX_COMPLETIONS) {
            when (val answer = call { api.reconcileComplete(job.id, round) }) {
                // Complete, or a gap the PC delivers again: either way the job says what comes next.
                is SxmicOutcome.Ok -> return Step.Ok

                is SxmicOutcome.Failed -> {
                    val failure = answer.failure
                    if (failure !is SxmicFailure.Server || failure.code != SxmicErrorCode.RECONCILE_INCOMPLETE) {
                        return Step.Failed(failure)
                    }
                    for (index in failure.missingChunks.filter { it in chunks.indices }) {
                        sendHeld(job, round, chunks, index)?.let { return it }
                    }
                }
            }
        }
        return Step.Failed(SxmicFailure.MalformedResponse)
    }

    private suspend fun sendHeld(job: SxmicJob, round: Int, chunks: List<List<String>>, index: Int): Step? =
        when (val answer = call { api.reconcileChunk(job.id, index, round, chunks.size, chunks[index]) }) {
            is SxmicOutcome.Ok -> null
            is SxmicOutcome.Failed -> Step.Failed(answer.failure)
        }

    private suspend fun report(job: SxmicJob, problem: SxmicProblem): Step =
        when (val answer = call { api.report(job.requestId, problem) }) {
            is SxmicOutcome.Ok -> Step.End(SxmicRunOutcome.Reported(problem))
            is SxmicOutcome.Failed -> Step.Failed(answer.failure)
        }

    /** One call with back-off for the network and the PC's 5xx; the unreachable clock stops it after the limit. */
    private suspend fun <T> call(block: suspend () -> SxmicOutcome<T>): SxmicOutcome<T> {
        val outcome = backoff.run(
            sleep = sleep,
            transient = { SxmicBackoff.isNetworkOrServer(it) && !unreachableTooLong() },
            onTransient = { failure ->
                if (failure == SxmicFailure.Unreachable) {
                    if (unreachableSince == null) unreachableSince = clock()
                    onReach(true)
                    lastJob?.let { publish(it, reconnecting = true) }
                }
            },
            call = block,
        )
        if (outcome is SxmicOutcome.Ok || (outcome as SxmicOutcome.Failed).failure != SxmicFailure.Unreachable) {
            unreachableSince = null
            onReach(false)
        }
        return outcome
    }

    private fun unreachableTooLong(): Boolean = unreachableSince?.let { clock() - it >= unreachableLimitMs } ?: false

    /**
     * The outcome a failure ends the run with, or null when the job should be asked again (a step's
     * `request_closed` included: the job then says `done` with the request's final state).
     */
    private fun terminal(failure: SxmicFailure): SxmicRunOutcome? = when {
        failure.isUnauthenticated() -> SxmicRunOutcome.PairingLost
        failure == SxmicFailure.Unreachable && unreachableTooLong() -> SxmicRunOutcome.PcUnreachable
        failure is SxmicFailure.IdentityChanged || failure == SxmicFailure.TlsFailed -> SxmicRunOutcome.Stopped(failure)
        else -> null
    }

    private fun endAfter(failure: SxmicFailure): SxmicRunOutcome =
        if (failure == SxmicFailure.Unreachable) SxmicRunOutcome.PcUnreachable else SxmicRunOutcome.Stopped(failure)

    private fun noteSongFailure(song: SxmicUploadSong) {
        songFailures[song.id] = (songFailures[song.id] ?: 0) + 1
    }

    private fun publish(job: SxmicJob, inFlightBytes: Long = 0, reconnecting: Boolean = false) {
        onProgress(
            SxmicJobProgress(
                requestId = job.requestId,
                jobId = job.id,
                mode = job.mode,
                phase = job.phase,
                state = job.state,
                queuePosition = job.queuePosition,
                songsDone = job.uploadDoneSongs,
                songsTotal = job.uploadSongs,
                bytesDone = minOf(job.uploadDoneBytes + inFlightBytes, job.uploadBytes),
                bytesTotal = job.uploadBytes,
                vectorsAcked = job.deliverAcked,
                vectorsTotal = job.deliverVectors,
                mayDisconnect = job.mayDisconnect,
                reconnecting = reconnecting,
                computePaused = computePaused,
                sendingSongs = job.next is SxmicNextAction.Upload,
                reason = job.reason,
            ),
        )
    }

    companion object {
        /** About 10 minutes without an answer pauses the job with `pc_unreachable` (PROTOCOL.md 10.3). */
        const val UNREACHABLE_LIMIT_MS = 10 * 60 * 1_000L

        /** Uploads of one song that the PC refused as damaged, before the song is skipped as unreadable. */
        const val MAX_SONG_FAILURES = 3
        private const val MAX_COMPLETIONS = 3
        private const val MILLIS_PER_SECOND = 1_000L
        private const val PROGRESS_EVERY_MS = 500L
        private const val WATCH_EVERY_MS = 5_000L
        private const val MODE_DOWNLOAD = "download"
    }
}
