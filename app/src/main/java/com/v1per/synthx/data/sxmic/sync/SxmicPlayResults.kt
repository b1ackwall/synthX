package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.sxmic.AddedSongWire
import com.v1per.synthx.data.sxmic.AddedSongsBody
import com.v1per.synthx.data.sxmic.RemovedSongWire
import com.v1per.synthx.data.sxmic.RemovedSongsBody
import com.v1per.synthx.data.sxmic.SxmicBackoff
import com.v1per.synthx.data.sxmic.SxmicErrorCode
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicHistoryLimits
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicProblem
import com.v1per.synthx.data.sxmic.SxmicRequest
import com.v1per.synthx.data.sxmic.SxmicRequestState
import com.v1per.synthx.data.sxmic.SxmicSyncApi
import com.v1per.synthx.data.sxmic.map
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * The deliveries of plays and undos whose result a computer has not confirmed (PROTOCOL.md 10.18). Each is kept from just
 * before its accept, also through a restart of synthX: [recover] works out what became of one that was cut off, from the
 * listening history, and [tell] is the first thing said to a computer that connects. Several computers can each have some
 * waiting. Telling one twice is harmless. Nothing here ever writes plays.
 */
class SxmicPlayResults internal constructor(
    private val kept: SxmicKeptPlaysStore,
    private val history: SxmicHistoryStore,
    private val io: CoroutineDispatcher,
    private val apiOf: (deviceId: String) -> SxmicSyncApi?,
) {
    private val waiting = LinkedHashMap<String, SxmicKeptPlays>()

    /** Those of this process: their run is not cut off, so [recover] leaves them alone. */
    private val own = mutableSetOf<String>()
    private val changes = Mutex()
    private val telling = Mutex()

    private val _ends = MutableStateFlow<Map<String, SxmicKeptPlays>>(emptyMap())

    /** How the accepted ones ended that this process knows of, also once their computer has confirmed it. */
    internal val ends: StateFlow<Map<String, SxmicKeptPlays>> = _ends.asStateFlow()

    /** Whether the request is under way here, or its result has yet to be confirmed. */
    suspend fun isKept(requestId: String): Boolean = changes.withLock { requestId in waiting }

    internal suspend fun read(requestId: String): SxmicKeptPlays? = changes.withLock { waiting[requestId] }

    /**
     * Before the accept. False when it cannot be kept: then it must not be accepted. Waits for a [tell] under way, which
     * may be about an earlier accept of the same request.
     */
    suspend fun begin(requestId: String, deviceId: String): Boolean {
        if (!SxmicHistoryLimits.isRequestId(requestId)) return false
        return try {
            telling.withLock {
                changes.withLock {
                    own += requestId
                    write(SxmicKeptPlays(deviceId, requestId), fresh = true)
                }
            }
            true
        } catch (_: IOException) {
            drop(requestId)
            false
        }
    }

    /** The computer took the accept of [request]. */
    suspend fun accepted(request: SxmicRequest) = changes.withLock {
        val before = waiting[request.id] ?: return@withLock
        val after = before.copy(accepted = true, history = request.history, undo = request.undo)
        waiting[request.id] = after
        orSkip { write(after) }
    }

    /** The accept failed: the computer refused it, or its answer is not known. Nothing was written either way. */
    suspend fun notAccepted(requestId: String, failure: SxmicFailure) {
        if (SxmicBackoff.isNetworkOrServer(failure)) end(requestId, NOTHING_WRITTEN) else drop(requestId)
    }

    internal fun writeChunk(requestId: String, index: Int, bytes: ByteArray) = kept.writeChunk(requestId, index, bytes)

    /** The kept rows of an accepted delivery, read a chunk at a time ([SxmicKeptPlaysStore.rows]). */
    internal fun rows(delivery: SxmicKeptPlays) = kept.rows(delivery.requestId, checkNotNull(delivery.history))

    /** From here on only the listening history can tell. Throws [IOException] when that cannot be kept: do not write then. */
    internal suspend fun writing(requestId: String, removing: List<SxmicSongPlays>? = null) = changes.withLock {
        val found = waiting[requestId] ?: throw IOException("not kept")
        write(found.copy(writing = true, removing = removing))
    }

    /** What is known for certain counts at once, even if it cannot be stored: the history tells it again. */
    internal suspend fun end(requestId: String, end: SxmicPlaysEnd) = changes.withLock { settle(requestId, end) }

    /** The run was stopped. Before the write nothing can have been written; after it, the next start finds out. */
    internal suspend fun abandon(requestId: String) = changes.withLock {
        val found = waiting[requestId] ?: return@withLock
        if (found.end == null && !found.writing) settle(requestId, NOTHING_WRITTEN)
    }

    private suspend fun settle(requestId: String, end: SxmicPlaysEnd) {
        val after = waiting[requestId]?.copy(end = end) ?: return
        waiting[requestId] = after
        if (after.accepted) _ends.value += requestId to after
        orSkip { write(after) }
    }

    /**
     * Once per process: reads what an earlier one left and finds out how each of them ended. Those of computers that [isSaved]
     * refuses are recorded and dropped. One whose truth cannot be read now waits for the next start.
     */
    internal suspend fun recover(isSaved: (deviceId: String) -> Boolean) {
        val left = changes.withLock {
            withContext(io) { kept.load() }.filter { it.requestId !in own }.onEach { waiting[it.requestId] = it }
        }
        for (found in left) {
            val end = withContext(io) { orNullOnFailure { sxmicTruth(found, history, ::rows) } }
            changes.withLock { if (found.requestId !in own && end != null) settle(found.requestId, end) }
            if (!isSaved(found.deviceId)) changes.withLock { if (found.requestId !in own) remove(found.requestId) }
        }
    }

    /**
     * The pairing that knows this phone as [deviceId] is gone: nobody waits for its results. One under way is left to end,
     * for this phone's own record; the next start drops it.
     */
    suspend fun forget(deviceId: String) = changes.withLock {
        waiting.values.filter { it.deviceId == deviceId && it.end != null }.forEach { remove(it.requestId) }
    }

    /**
     * Tells the computer that knows this phone as [deviceId] every result it has not confirmed. Returns why it could not
     * be told; what it has not confirmed goes on waiting.
     */
    suspend fun tell(deviceId: String): SxmicFailure? = telling.withLock {
        val due = changes.withLock { waiting.values.filter { it.deviceId == deviceId && it.end != null } }
        for (found in due) {
            val api = apiOf(deviceId) ?: return@withLock null
            val said = say(api, found, checkNotNull(found.end))
            if (said is SxmicOutcome.Failed && !said.failure.isFinal()) return@withLock said.failure
            withContext(NonCancellable) { drop(found.requestId) }
        }
        null
    }

    private suspend fun say(api: SxmicSyncApi, found: SxmicKeptPlays, end: SxmicPlaysEnd): SxmicOutcome<Unit> {
        if (!found.accepted) {
            // The accept may not have arrived: then the request still waits for an answer, and is asked about again.
            when (val now = api.request(found.requestId)) {
                is SxmicOutcome.Failed -> return now
                is SxmicOutcome.Ok -> if (now.value.state in UNANSWERED) return SxmicOutcome.Ok(Unit)
            }
        }
        if (end.problem != null) {
            val problem = SxmicProblem.entries.firstOrNull { it.wire == end.problem } ?: SxmicProblem.PHONE_ERROR
            return api.report(found.requestId, problem).map { }
        }
        val messages = messagesOf(found, end)
        val sent = sayResult(api, found, end, messages)
        val refused = sent is SxmicOutcome.Failed && messages.isNotEmpty() &&
            (sent.failure as? SxmicFailure.Server)?.code == SxmicErrorCode.RECEIPT_MISMATCH
        // The numbers in all still count when the computer does not take those per song.
        return if (refused) receipt(api, found, end, messages = 0) else sent
    }

    private fun messagesOf(found: SxmicKeptPlays, end: SxmicPlaysEnd): List<List<SxmicSongPlays>> {
        val size = found.history?.resultSongs ?: found.undo?.resultSongs ?: return emptyList()
        return end.songs.orEmpty().chunked(size)
    }

    private suspend fun sayResult(
        api: SxmicSyncApi,
        found: SxmicKeptPlays,
        end: SxmicPlaysEnd,
        messages: List<List<SxmicSongPlays>>,
    ): SxmicOutcome<Unit> {
        var due: Collection<Int> = messages.indices.toList()
        var rounds = 0
        while (true) {
            for (index in due) {
                val sent = message(api, found, index, messages[index])
                if (sent is SxmicOutcome.Failed) return sent
            }
            val sent = receipt(api, found, end, messages.size)
            val failure = (sent as? SxmicOutcome.Failed)?.failure as? SxmicFailure.Server
            if (failure?.code != SxmicErrorCode.RESULTS_INCOMPLETE || ++rounds >= MAX_ROUNDS) return sent
            due = failure.missingChunks.filter { it in messages.indices }.ifEmpty { messages.indices.toList() }
        }
    }

    private suspend fun message(
        api: SxmicSyncApi,
        found: SxmicKeptPlays,
        index: Int,
        songs: List<SxmicSongPlays>,
    ): SxmicOutcome<Unit> = if (found.history != null) {
        val body = AddedSongsBody(found.history.deliveryId, songs.map { AddedSongWire(it.id, it.added, it.present) })
        api.addedSongs(found.requestId, index, body)
    } else {
        val body = RemovedSongsBody(found.undoId, songs.map { RemovedSongWire(it.id, it.removed) })
        api.removedSongs(found.requestId, index, body)
    }

    private suspend fun receipt(
        api: SxmicSyncApi,
        found: SxmicKeptPlays,
        end: SxmicPlaysEnd,
        messages: Int,
    ): SxmicOutcome<Unit> {
        val sent = messages.takeIf { it > 0 }
        return if (found.history != null) {
            api.historyReceipt(
                found.requestId,
                found.history.deliveryId,
                end.added,
                end.present,
                end.change,
                sent,
            ).map { }
        } else {
            api.historyUndoReceipt(found.requestId, found.undoId, end.removed, end.change, sent).map { }
        }
    }

    private val SxmicKeptPlays.undoId: String get() = checkNotNull(undo).deliveryId

    private suspend fun drop(requestId: String) = changes.withLock { remove(requestId) }

    private suspend fun remove(requestId: String) {
        waiting -= requestId
        withContext(io) { kept.delete(requestId) }
    }

    private suspend fun write(found: SxmicKeptPlays, fresh: Boolean = false) {
        withContext(io) {
            if (fresh) kept.delete(found.requestId)
            kept.save(found)
        }
        waiting[found.requestId] = found
    }

    private suspend fun orSkip(block: suspend () -> Unit) = try {
        block()
    } catch (_: IOException) {
        // Said as [end] says.
    }

    private companion object {
        const val MAX_ROUNDS = 3
        val UNANSWERED = setOf(SxmicRequestState.PENDING, SxmicRequestState.PICKED_UP)
    }
}
