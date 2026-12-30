package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.sxmic.SxmicBackoff
import com.v1per.synthx.data.sxmic.SxmicErrorCode
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicHistoryParams
import com.v1per.synthx.data.sxmic.SxmicHistoryRow
import com.v1per.synthx.data.sxmic.SxmicHistoryRows
import com.v1per.synthx.data.sxmic.SxmicJson
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicProblem
import com.v1per.synthx.data.sxmic.SxmicRequest
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import com.v1per.synthx.data.sxmic.SxmicSyncApi
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** A delivery of plays or its undo as the session holds it. Counts only. */
sealed interface SxmicHistoryRunState {
    val requestId: String

    data class Running(override val requestId: String) : SxmicHistoryRunState

    /** The delivery was written and its receipt taken. */
    data class Added(override val requestId: String, val added: Int, val present: Int) : SxmicHistoryRunState

    /** The undo deleted its rows and its receipt was taken. */
    data class Removed(override val requestId: String, val deleted: Int) : SxmicHistoryRunState

    /** [reported] is the problem the PC was told about, if any; [failure] the call that failed, if any. */
    data class Failed(override val requestId: String, val failure: SxmicFailure?, val reported: SxmicProblem?) :
        SxmicHistoryRunState

    /** The PC ended the request first (it timed out, or was cancelled there). */
    data class Closed(override val requestId: String) : SxmicHistoryRunState

    /** Android's time limit stopped it; the user starts it again on the PC. */
    data class TimeLimit(override val requestId: String) : SxmicHistoryRunState
}

/** Runs one accepted `history` or `history_undo` request (faked in the page tests). */
internal fun interface SxmicHistoryRunner {
    suspend fun run(request: SxmicRequest): SxmicHistoryRunState
}

/**
 * Receives a delivery of plays (PROTOCOL.md 7.16): pulls every chunk into [staging], checking each chunk's SHA-256,
 * then the whole set's and the number of rows; checks every row; writes them in one transaction ([store]); sends the
 * receipt; empties the staging. A bad chunk or row is reported as `history_invalid` and a failed write as
 * `history_write_failed`, and nothing is written. An undo (7.17) deletes its delivery's rows in one transaction and
 * sends its receipt. Transient failures are retried briefly, well inside the PC's 2-minute timeout.
 */
internal class SxmicHistoryReceiver(
    private val api: SxmicSyncApi,
    private val store: SxmicHistoryStore,
    private val staging: SxmicHistoryStaging,
    private val io: CoroutineDispatcher,
    private val clock: () -> Long = System::currentTimeMillis,
    private val backoff: SxmicBackoff = SxmicBackoff(maxAttempts = SxmicMetadataSender.MAX_ATTEMPTS),
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) : SxmicHistoryRunner {
    override suspend fun run(request: SxmicRequest): SxmicHistoryRunState = when (request.kind) {
        SxmicRequestKind.HISTORY -> receive(request)
        SxmicRequestKind.HISTORY_UNDO -> undo(request)
        else -> SxmicHistoryRunState.Failed(request.id, null, null)
    }

    private suspend fun receive(request: SxmicRequest): SxmicHistoryRunState {
        val id = request.id
        val params = request.history ?: return report(id, SxmicProblem.HISTORY_INVALID)
        try {
            withContext(io) { staging.clear() }
            for (index in 0 until params.chunks) {
                val body = when (val answer = retrying { api.historyChunk(id, index, params.maxChunkBytes) }) {
                    is SxmicOutcome.Ok -> answer.value
                    is SxmicOutcome.Failed -> return failed(id, answer.failure)
                }
                if (chunkRows(body, index, params) == null) return report(id, SxmicProblem.HISTORY_INVALID)
                withContext(io) { staging.write(index, body) }
            }
            val songs = try {
                store.songIds()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return report(id, SxmicProblem.PHONE_ERROR)
            }
            val rows = withContext(io) { checkedRows(params, songs) }
                ?: return report(id, SxmicProblem.HISTORY_INVALID)
            val written = try {
                store.write(params.deliveryId, rows)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return report(id, SxmicProblem.HISTORY_WRITE_FAILED)
            }
            val receipt = written.result
            return when (
                val sent = retrying {
                    api.historyReceipt(id, params.deliveryId, receipt.added, receipt.present, written.change)
                }
            ) {
                is SxmicOutcome.Ok -> SxmicHistoryRunState.Added(id, receipt.added, receipt.present)
                is SxmicOutcome.Failed -> failed(id, sent.failure)
            }
        } catch (_: IOException) {
            return report(id, SxmicProblem.PHONE_ERROR)
        } finally {
            withContext(io) { staging.clear() }
        }
    }

    /**
     * The staged chunks read back and checked as one set (PROTOCOL.md 7.16, steps 1 and 2): each chunk again, the
     * number of rows, the set's SHA-256, then every row against this phone's [songs]. Null when anything fails.
     */
    private fun checkedRows(params: SxmicHistoryParams, songs: Set<String>): List<SxmicHistoryRow>? {
        val rows = ArrayList<JsonObject>(params.plays)
        for (index in 0 until params.chunks) rows += chunkRows(staging.read(index), index, params) ?: return null
        if (rows.size != params.plays || SxmicHistoryRows.sha256(rows) != params.sha256) return null
        val now = clock()
        if (rows.any { SxmicHistoryRows.problem(it, songs, now) != null }) return null
        return rows.map(SxmicHistoryRows::parse)
    }

    /** A chunk's rows when its body is within the limit, is JSON and passes its own checks; else null. */
    private fun chunkRows(body: ByteArray, index: Int, params: SxmicHistoryParams): List<JsonObject>? {
        if (body.size > params.maxChunkBytes) return null
        val chunk = try {
            SxmicJson.parseToJsonElement(body.toString(Charsets.UTF_8)).jsonObject
        } catch (_: SerializationException) {
            return null
        } catch (_: IllegalArgumentException) {
            return null
        }
        return SxmicHistoryRows.chunkRows(chunk, index, params.chunkRows)
    }

    private suspend fun undo(request: SxmicRequest): SxmicHistoryRunState {
        val id = request.id
        val params = request.undo ?: return report(id, SxmicProblem.HISTORY_INVALID)
        val undone = try {
            store.undo(params.deliveryId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return report(id, SxmicProblem.HISTORY_WRITE_FAILED)
        }
        val deleted = undone.result
        return when (
            val sent = retrying { api.historyUndoReceipt(id, params.deliveryId, deleted, undone.change) }
        ) {
            is SxmicOutcome.Ok -> SxmicHistoryRunState.Removed(id, deleted)
            is SxmicOutcome.Failed -> failed(id, sent.failure)
        }
    }

    private suspend fun report(id: String, problem: SxmicProblem): SxmicHistoryRunState =
        when (val reported = retrying { api.report(id, problem) }) {
            is SxmicOutcome.Ok -> SxmicHistoryRunState.Failed(id, null, problem)
            is SxmicOutcome.Failed -> failed(id, reported.failure)
        }

    private fun failed(id: String, failure: SxmicFailure): SxmicHistoryRunState =
        if (failure is SxmicFailure.Server && failure.code == SxmicErrorCode.REQUEST_CLOSED) {
            SxmicHistoryRunState.Closed(id)
        } else {
            SxmicHistoryRunState.Failed(id, failure, null)
        }

    private suspend fun <T> retrying(call: suspend () -> SxmicOutcome<T>): SxmicOutcome<T> =
        backoff.run(sleep, transient = SxmicBackoff::isNetworkOrServer, call = call)
}
