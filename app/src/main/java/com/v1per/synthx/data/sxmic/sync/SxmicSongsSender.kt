package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.backup.DatabaseStartupGate
import com.v1per.synthx.data.db.SxmicSongDetails
import com.v1per.synthx.data.db.SynthXDatabase
import com.v1per.synthx.data.repository.RepositoryDbOperation
import com.v1per.synthx.data.sxmic.SongsChunkWire
import com.v1per.synthx.data.sxmic.SxmicBackoff
import com.v1per.synthx.data.sxmic.SxmicErrorCode
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicProblem
import com.v1per.synthx.data.sxmic.SxmicRequest
import com.v1per.synthx.data.sxmic.SxmicSongsLimits
import com.v1per.synthx.data.sxmic.SxmicSongsSummary
import com.v1per.synthx.data.sxmic.SxmicSyncApi
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** A song information send as the session holds it. Counts only, never a song detail. */
sealed interface SxmicSongsSendState {
    val requestId: String

    data class Sending(override val requestId: String) : SxmicSongsSendState

    data class Done(override val requestId: String, val summary: SxmicSongsSummary) : SxmicSongsSendState

    /** [reported] is the problem the PC was told about, if any; [failure] the call that failed, if any. */
    data class Failed(override val requestId: String, val failure: SxmicFailure?, val reported: SxmicProblem?) :
        SxmicSongsSendState

    /** The PC ended the request first (it timed out, or was cancelled there). */
    data class Closed(override val requestId: String) : SxmicSongsSendState
}

/** Reads every song and its artists from synthX's database. Faked in the sender tests. */
internal interface SxmicSongsSource {
    suspend fun read(): SxmicSongDetails
}

/** Sends one accepted `songs` request's song information (faked in the page tests). */
internal fun interface SxmicSongsRunner {
    suspend fun run(request: SxmicRequest): SxmicSongsSendState
}

/** [SxmicSongsSource] over one admitted read of the songs, albums and artists tables. */
internal class AndroidSxmicSongsSource(private val database: () -> SynthXDatabase) : SxmicSongsSource {
    override suspend fun read(): SxmicSongDetails {
        DatabaseStartupGate.awaitReady()
        return RepositoryDbOperation.run { database().songDao().getSxmicSongDetails() }
    }
}

/**
 * Answers an accepted `songs` request (PROTOCOL.md 7.15 and 10.15): reads the songs and makes their cover thumbnails
 * (when the PC takes covers), sends each chunk once, then each distinct cover once, then completes, resending only
 * the chunks the PC names in `songs_incomplete` and the covers it names in `covers_incomplete`. It never starts the
 * whole set again on its own: if it stops, the PC fails the request with `songs_timeout` and the user asks again
 * there. Transient failures are retried briefly, well inside the PC's 2-minute timeout.
 */
internal class SxmicSongsSender(
    private val api: SxmicSyncApi,
    private val source: SxmicSongsSource,
    private val io: CoroutineDispatcher,
    private val covers: SxmicCoverSource = SxmicCoverSource.NONE,
    private val backoff: SxmicBackoff = SxmicBackoff(maxAttempts = MAX_ATTEMPTS),
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) : SxmicSongsRunner {
    override suspend fun run(request: SxmicRequest): SxmicSongsSendState {
        val id = request.id
        val limits = request.songsLimits ?: SxmicSongsLimits.DEFAULT
        val prepared = try {
            withContext(io) {
                val details = source.read()
                val coverSet = covers.covers(SxmicSongsSnapshot.songIds(details, limits), limits)
                val entries = SxmicSongsSnapshot.entries(details, limits, coverSet.coverIds)
                SxmicSongsSnapshot.chunks(entries, limits)?.let { it to coverSet.covers }
            }
        } catch (_: IllegalStateException) {
            // The database is closed for a restore, which ends in a restart; the PC's songs timeout ends this.
            return SxmicSongsSendState.Failed(id, null, null)
        } ?: return report(id, SxmicProblem.PHONE_ERROR)
        val (chunks, jpegs) = prepared
        for ((index, chunk) in chunks.withIndex()) {
            send(id, index, chunk)?.let { return it }
        }
        for ((coverId, jpeg) in jpegs) {
            sendCover(id, coverId, jpeg)?.let { return it }
        }
        val entries = chunks.sumOf { it.entries.size }
        repeat(MAX_COMPLETIONS) {
            when (val done = retrying { api.songsComplete(id, entries) }) {
                is SxmicOutcome.Ok -> return SxmicSongsSendState.Done(id, done.value)
                is SxmicOutcome.Failed -> resendMissing(id, done.failure, chunks, jpegs)?.let { return it }
            }
        }
        return SxmicSongsSendState.Failed(id, null, null)
    }

    /** After a refused completion: sends what the PC names as missing; null to complete again, else the end state. */
    private suspend fun resendMissing(
        id: String,
        failure: SxmicFailure,
        chunks: List<SongsChunkWire>,
        jpegs: Map<String, ByteArray>,
    ): SxmicSongsSendState? {
        val code = (failure as? SxmicFailure.Server)?.code
        when (code) {
            SxmicErrorCode.SONGS_INCOMPLETE -> for (index in failure.missingChunks.filter { it in chunks.indices }) {
                send(id, index, chunks[index])?.let { return it }
            }

            SxmicErrorCode.COVERS_INCOMPLETE -> for (coverId in failure.missingCovers.filter { it in jpegs }) {
                sendCover(id, coverId, jpegs.getValue(coverId))?.let { return it }
            }

            else -> return failed(id, failure)
        }
        return null
    }

    /** Sends one chunk; null when it was taken, else the state the send ends in. */
    private suspend fun send(id: String, index: Int, chunk: SongsChunkWire): SxmicSongsSendState? =
        when (val answer = retrying { api.songsChunk(id, index, chunk) }) {
            is SxmicOutcome.Ok -> null
            is SxmicOutcome.Failed -> failed(id, answer.failure)
        }

    /** Sends one cover; null when it was taken, else the state the send ends in. */
    private suspend fun sendCover(id: String, coverId: String, jpeg: ByteArray): SxmicSongsSendState? =
        when (val answer = retrying { api.songsCover(id, coverId, jpeg) }) {
            is SxmicOutcome.Ok -> null
            is SxmicOutcome.Failed -> failed(id, answer.failure)
        }

    private suspend fun report(id: String, problem: SxmicProblem): SxmicSongsSendState =
        when (val reported = retrying { api.report(id, problem) }) {
            is SxmicOutcome.Ok -> SxmicSongsSendState.Failed(id, null, problem)
            is SxmicOutcome.Failed -> failed(id, reported.failure)
        }

    private fun failed(id: String, failure: SxmicFailure): SxmicSongsSendState =
        if (failure is SxmicFailure.Server && failure.code == SxmicErrorCode.REQUEST_CLOSED) {
            SxmicSongsSendState.Closed(id)
        } else {
            SxmicSongsSendState.Failed(id, failure, null)
        }

    private suspend fun <T> retrying(call: suspend () -> SxmicOutcome<T>): SxmicOutcome<T> =
        backoff.run(sleep, transient = SxmicBackoff::isNetworkOrServer, call = call)

    companion object {
        /** Attempts per call: waits of about 2, 4, 8 and 16 s, so a chunk is retried for well under 2 minutes. */
        const val MAX_ATTEMPTS = 5

        /** Completion attempts, each after resending the chunks or covers the PC reported missing. */
        const val MAX_COMPLETIONS = 3
    }
}

/** The number of songs the sender would send now, for the prompt; null when the database cannot be read. */
internal suspend fun SxmicSongsSource.countOrNull(limits: SxmicSongsLimits): Int? = try {
    SxmicSongsSnapshot.count(read().songs, limits)
} catch (_: IllegalStateException) {
    null
}
