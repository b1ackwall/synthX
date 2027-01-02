package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.sxmic.SxmicBackoff
import com.v1per.synthx.data.sxmic.SxmicErrorCode
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicHistoryDigest
import com.v1per.synthx.data.sxmic.SxmicHistoryParams
import com.v1per.synthx.data.sxmic.SxmicHistoryRows
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicPlayKeys
import com.v1per.synthx.data.sxmic.SxmicProblem
import com.v1per.synthx.data.sxmic.SxmicRequest
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import com.v1per.synthx.data.sxmic.SxmicSyncApi
import com.v1per.synthx.data.sxmic.SxmicUndoParams
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException

/** A delivery of plays or its undo as the session holds it. Counts only. */
sealed interface SxmicHistoryRunState {
    val requestId: String

    data class Running(override val requestId: String) : SxmicHistoryRunState

    /** The delivery was written. [told]: the computer has confirmed it; otherwise it hears of it when it connects. */
    data class Added(override val requestId: String, val added: Int, val present: Int, val told: Boolean = true) :
        SxmicHistoryRunState

    /** The undo deleted its rows; [told] as above. */
    data class Removed(override val requestId: String, val deleted: Int, val told: Boolean = true) :
        SxmicHistoryRunState

    /** Nothing was written, for certain. */
    data class Failed(override val requestId: String, val problem: SxmicProblem) : SxmicHistoryRunState

    /** The PC ended the request first (it timed out, or was cancelled there); nothing was written. */
    data class Closed(override val requestId: String) : SxmicHistoryRunState

    /** The write may or may not have taken place: the history could not be read. The next start finds out. */
    data class Unknown(override val requestId: String) : SxmicHistoryRunState

    /** Android's time limit stopped it; the user starts it again on the PC. */
    data class TimeLimit(override val requestId: String) : SxmicHistoryRunState
}

/** Runs one accepted `history` or `history_undo` request (faked in the page tests). */
internal fun interface SxmicHistoryRunner {
    suspend fun run(request: SxmicRequest): SxmicHistoryRunState
}

/**
 * Receives a delivery of plays (PROTOCOL.md 7.16): pulls it chunk by chunk, checks each chunk, every row and the whole
 * set, and keeps the chunks in [results]; asks whether the request is still open; writes the plays in one transaction
 * ([store]); and tells the computer the result. At most one chunk is in memory. One bad row ends it before anything is
 * written. An undo (7.17) deletes its delivery's rows in one transaction instead. What could not be told waits in
 * [results]. Transient failures are retried briefly, well inside the PC's 2-minute timeout.
 */
internal class SxmicHistoryReceiver(
    private val api: SxmicSyncApi,
    private val store: SxmicHistoryStore,
    private val results: SxmicPlayResults,
    private val io: CoroutineDispatcher,
    private val clock: () -> Long = System::currentTimeMillis,
    private val backoff: SxmicBackoff = SxmicBackoff(maxAttempts = SxmicMetadataSender.MAX_ATTEMPTS),
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) : SxmicHistoryRunner {
    /** What ends a run before its write, with what the computer is told. */
    private class Stop(val end: SxmicPlaysEnd) : Exception()

    override suspend fun run(request: SxmicRequest): SxmicHistoryRunState {
        val id = request.id
        try {
            try {
                carryOut(request)
            } catch (stop: Stop) {
                results.end(id, stop.end)
            } catch (_: IOException) {
                results.abandon(id)
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable) { results.abandon(id) }
            throw e
        }
        val told = results.read(id)?.let { tell(it.deviceId) } ?: true
        // The heartbeat may have told it and dropped it already.
        return stateOf(id, results.ends.value[id], told)
    }

    private suspend fun carryOut(request: SxmicRequest) {
        val id = request.id
        when (request.kind) {
            SxmicRequestKind.HISTORY -> {
                val params = request.history ?: stop(SxmicProblem.HISTORY_INVALID)
                pull(id, params)
                requireOpen(id)
                write(id, removing = null) {
                    val written = store.write(params.deliveryId, results.rows(checkNotNull(results.read(id))))
                    SxmicPlaysEnd.added(written.result, written.change)
                }
            }

            SxmicRequestKind.HISTORY_UNDO -> {
                val params = request.undo ?: stop(SxmicProblem.HISTORY_INVALID)
                val removing = reading { store.held(params.deliveryId) }
                requireOpen(id)
                write(id, removing) { removed(params) }
            }

            else -> stop(SxmicProblem.PHONE_ERROR)
        }
    }

    private suspend fun removed(params: SxmicUndoParams): SxmicPlaysEnd {
        val written = store.undo(params.deliveryId)
        return SxmicPlaysEnd.removed(written.result, written.change)
    }

    /** Takes every chunk in, each checked with its rows before it is kept, then the set. */
    private suspend fun pull(id: String, params: SxmicHistoryParams) {
        val songs = reading { store.songIds() }
        val set = SxmicHistoryDigest()
        val services = HashMap<String, Int>()
        for (index in 0 until params.chunks) {
            val body = when (val answer = retrying { api.historyChunk(id, index, params.maxChunkBytes) }) {
                is SxmicOutcome.Ok -> answer.value
                is SxmicOutcome.Failed -> notPulled(id, answer.failure)
            }
            withContext(io) {
                val rows = sxmicChunkRows(body, index, params) ?: stop(SxmicProblem.HISTORY_INVALID)
                val now = clock()
                for (row in rows) {
                    if (SxmicHistoryRows.problem(row, songs, now) != null) stop(SxmicProblem.HISTORY_INVALID)
                    set.add(row)
                    services.merge(serviceOf(row), 1, Int::plus)
                }
                if (set.rows > params.plays) stop(SxmicProblem.HISTORY_INVALID)
                results.writeChunk(id, index, body)
            }
        }
        // The services' numbers are what the user said yes to.
        val asAsked = params.services == null || params.services == services
        if (set.rows != params.plays || set.hex() != params.sha256 || !asAsked) stop(SxmicProblem.HISTORY_INVALID)
    }

    private fun serviceOf(row: JsonObject): String =
        checkNotNull(SxmicPlayKeys.serviceOf(row.getValue("spotify_track_uri").jsonPrimitive.content)).wire

    private suspend fun notPulled(id: String, failure: SxmicFailure): Nothing {
        if (failure is SxmicFailure.Server && failure.code == SxmicErrorCode.REQUEST_CLOSED) requireOpen(id)
        stop(SxmicProblem.PHONE_ERROR)
    }

    /** Nothing is written for a request that the computer has ended meanwhile, or that it cannot be asked about. */
    private suspend fun requireOpen(id: String) {
        val now = (retrying { api.request(id) } as? SxmicOutcome.Ok)?.value ?: stop(SxmicProblem.PHONE_ERROR)
        if (!now.state.isOpen) {
            throw Stop(NOT_SAVED.copy(closedAs = now.state.wire, closedReason = now.reason))
        }
    }

    /**
     * The one write: [write] is a transaction, and its result is kept before anything can stop this. When it throws, the
     * history says whether it took place all the same.
     */
    private suspend fun write(id: String, removing: List<SxmicSongPlays>?, write: suspend () -> SxmicPlaysEnd) =
        withContext(NonCancellable) {
            results.writing(id, removing)
            val end = orNullOnFailure { write() }
                ?: orNullOnFailure { sxmicTruth(checkNotNull(results.read(id)), store, results::rows) }
            if (end != null) results.end(id, end)
        }

    /** False when the computer could not be told now. */
    private suspend fun tell(deviceId: String): Boolean = retrying {
        results.tell(deviceId)?.let { SxmicOutcome.Failed(it) } ?: SxmicOutcome.Ok(Unit)
    } is SxmicOutcome.Ok

    private fun stateOf(id: String, ended: SxmicKeptPlays?, told: Boolean): SxmicHistoryRunState {
        val end = ended?.end ?: return SxmicHistoryRunState.Unknown(id)
        return when {
            end.closedAs != null -> SxmicHistoryRunState.Closed(id)

            end.problem != null -> SxmicHistoryRunState.Failed(
                id,
                SxmicProblem.entries.firstOrNull { it.wire == end.problem } ?: SxmicProblem.PHONE_ERROR,
            )

            ended.undo != null -> SxmicHistoryRunState.Removed(id, end.removed, told)

            else -> SxmicHistoryRunState.Added(id, end.added, end.present, told)
        }
    }

    /** What is read before the write: when it fails, nothing was written. */
    private suspend fun <T : Any> reading(read: suspend () -> T): T =
        orNullOnFailure { read() } ?: stop(SxmicProblem.PHONE_ERROR)

    private fun stop(problem: SxmicProblem): Nothing = throw Stop(SxmicPlaysEnd(problem = problem.wire))

    private suspend fun <T> retrying(call: suspend () -> SxmicOutcome<T>): SxmicOutcome<T> =
        backoff.run(sleep, transient = SxmicBackoff::isNetworkOrServer, call = call)
}
