package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.sxmic.SxmicAcceptedBy
import com.v1per.synthx.data.sxmic.SxmicRequest
import com.v1per.synthx.data.sxmic.TransactionWire
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** A request of a computer, as its transaction begins. */
internal data class SxmicAsked(
    val computerId: String,
    val computerName: String?,
    val phoneName: String,
    val request: SxmicRequest,
    /** How far the computer's clock is ahead of this phone's. */
    val aheadMillis: Long,
)

/**
 * Writes what happens to the transactions. Every call returns at once: the steps run one after another in [scope], so a
 * sync never waits for the record, and one that cannot be written is left out without a word (nothing here may be
 * logged). A change that [SxmicTransactionRules] forbid is ignored.
 *
 * As it is built, a library send that an earlier process left running becomes unconfirmed, and such a job paused.
 */
internal class SxmicTransactionRecorder(
    private val dao: () -> SxmicTransactionDao,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val steps = Channel<suspend () -> Unit>(Channel.UNLIMITED)

    init {
        scope.launch { for (step in steps) orNothing(step) }
        record { closeLeftovers(it) }
    }

    /** The phone has the request. Again for the same one only moves the time it expires. */
    fun received(asked: SxmicAsked) = record { begin(it, asked) }

    /** The computer took the accept. */
    fun accepted(asked: SxmicAsked, by: SxmicAcceptedBy) {
        val now = clock()
        record { dao ->
            begin(dao, asked)
            move(dao, asked.request.id, SxmicTransactionState.RUNNING) { copy(acceptedAt = now, acceptedBy = by.wire) }
        }
    }

    /** The computer took the decline. */
    fun declined(id: String) {
        val now = clock()
        record { move(it, id, SxmicTransactionState.DECLINED) { copy(reason = DECLINED, finishedAt = now) } }
    }

    /**
     * A library send ended. Only what the computer confirmed is a result: everything else is unconfirmed until it says
     * how the request ended.
     */
    fun sendEnded(end: SxmicMetadataSendState) {
        val now = clock()
        record { dao ->
            when (end) {
                is SxmicMetadataSendState.Sending -> Unit

                is SxmicMetadataSendState.Done -> move(dao, end.requestId, SxmicTransactionState.SUCCESS) {
                    copy(
                        finishedAt = now,
                        songs = end.summary.entries - end.summary.missing,
                        missing = end.summary.missing,
                        coversSent = end.coversSent,
                        coversHeld = end.coversHeld,
                    )
                }

                is SxmicMetadataSendState.Failed -> if (end.reported != null) {
                    move(dao, end.requestId, SxmicTransactionState.FAILED) {
                        copy(reason = end.reported.wire, finishedAt = now)
                    }
                } else {
                    unconfirm(dao, end.requestId)
                }

                is SxmicMetadataSendState.Closed, is SxmicMetadataSendState.TimeLimit -> unconfirm(dao, end.requestId)
            }
        }
    }

    /** The computer has no answer about [id]: it is an older sXmic, or has no record of it. */
    fun unanswered(id: String) = record { unconfirm(it, id) }

    /** What the computer recorded, in place of what this phone did not know. */
    fun settled(answer: TransactionWire, aheadMillis: Long) = record { settle(it, answer, aheadMillis) }

    /** [settled] as part of a step, with [more] changed in the same write. */
    internal suspend fun settle(
        dao: SxmicTransactionDao,
        answer: TransactionWire,
        aheadMillis: Long,
        more: SxmicTransactionEntity.() -> SxmicTransactionEntity = { this },
    ) {
        val state = SxmicTransactionState.fromWire(answer.state)?.takeIf { it.isOver } ?: return
        move(dao, answer.id, state) {
            copy(
                reason = answer.reason,
                cancelledBy = answer.cancelledBy,
                acceptedBy = acceptedBy ?: answer.acceptedBy,
                acceptedAt = answer.acceptedAt?.toMillis(aheadMillis) ?: acceptedAt,
                finishedAt = answer.finishedAt?.toMillis(aheadMillis) ?: clock(),
                songs = answer.songs ?: songs,
                missing = answer.missing ?: missing,
                coversSent = answer.coversSent ?: coversSent,
                coversHeld = answer.coversHeld ?: coversHeld,
            ).more()
        }
    }

    /** What the computer may still have to settle, once everything recorded so far is written. */
    suspend fun unsettled(computerId: String): List<SxmicTransactionEntity> {
        val rows = CompletableDeferred<List<SxmicTransactionEntity>>()
        steps.trySend {
            try {
                rows.complete(dao().unsettled(computerId, MAX_UNSETTLED))
            } finally {
                rows.complete(emptyList())
            }
        }
        return rows.await()
    }

    /** Writes [step] after everything recorded so far. */
    internal fun record(step: suspend (SxmicTransactionDao) -> Unit) {
        steps.trySend { step(dao()) }
    }

    private suspend fun begin(dao: SxmicTransactionDao, asked: SxmicAsked) {
        val request = asked.request
        val type = SxmicTransactionType.of(request) ?: return
        val expiresAt = request.expiresAtSeconds?.toMillis(asked.aheadMillis)
        val known = dao.read(request.id)
        if (known == null) {
            dao.insert(
                SxmicTransactionEntity(
                    id = request.id,
                    type = type,
                    computerId = asked.computerId,
                    computerName = asked.computerName,
                    phoneName = asked.phoneName,
                    state = SxmicTransactionState.WAITING.wire,
                    askedAt = request.createdAtSeconds?.toMillis(asked.aheadMillis) ?: clock(),
                    expiresAt = expiresAt,
                    job = SxmicJobCounts(songs = request.vectors.toInt())
                        .takeIf { type in SxmicTransactionType.JOBS },
                    plays = request.plays(asked.aheadMillis),
                ),
            )
        } else if (known.current == SxmicTransactionState.WAITING && expiresAt != null &&
            known.expiresLater(expiresAt)
        ) {
            dao.update(known.copy(expiresAt = expiresAt))
        } else {
            return
        }
        expiresAt?.let { unconfirmAfter(request.id, it) }
    }

    private fun SxmicRequest.plays(aheadMillis: Long): SxmicPlayCounts? =
        history?.let { SxmicPlayCounts(it.deliveryId, it.plays) } ?: undo?.let {
            val rows = it.rows.coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
            SxmicPlayCounts(it.deliveryId, rows, it.createdAtSeconds?.toMillis(aheadMillis))
        }

    private fun SxmicTransactionEntity.expiresLater(time: Long): Boolean =
        time - (this.expiresAt ?: 0) > CLOCK_JITTER_MS

    /** A request nobody answered, and whose computer does not say what became of it, does not wait forever. */
    private fun unconfirmAfter(id: String, expiresAt: Long) {
        scope.launch {
            delay((expiresAt - clock()).coerceAtLeast(0) + EXPIRY_GRACE_MS)
            record { dao ->
                val row = dao.read(id) ?: return@record
                if (row.current == SxmicTransactionState.WAITING && row.expiresAt == expiresAt) unconfirm(dao, id)
            }
        }
    }

    private suspend fun closeLeftovers(dao: SxmicTransactionDao) {
        dao.inState(SxmicTransactionState.RUNNING.wire).forEach { row ->
            if (row.type in SxmicTransactionType.JOBS) {
                // It goes on: on its computer, or here once that answers.
                row.movedTo(SxmicTransactionState.PAUSED) { copy(reason = SxmicJobPause.CONNECTION_LOST) }
                    ?.let { dao.update(it) }
            } else {
                unconfirm(dao, row.id)
            }
        }
        dao.inState(SxmicTransactionState.WAITING.wire).forEach { row ->
            row.expiresAt?.let { unconfirmAfter(row.id, it) }
        }
    }

    internal suspend fun unconfirm(dao: SxmicTransactionDao, id: String) =
        move(dao, id, SxmicTransactionState.UNCONFIRMED)

    internal suspend fun move(
        dao: SxmicTransactionDao,
        id: String,
        state: SxmicTransactionState,
        change: SxmicTransactionEntity.() -> SxmicTransactionEntity = { this },
    ) {
        val row = dao.read(id) ?: return
        // A success whose accept was never written ran all the same.
        val from = if (state == SxmicTransactionState.SUCCESS && row.current == SxmicTransactionState.WAITING) {
            row.movedTo(SxmicTransactionState.RUNNING) ?: return
        } else {
            row
        }
        dao.update(from.movedTo(state, change) ?: return)
    }

    /** Nothing that goes wrong with the record may reach a sync. */
    private suspend fun orNothing(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Left out: the sync goes on without this step's record.
        }
    }

    companion object {
        const val DECLINED = "declined"

        /** How long after its time a request counts as open still: the computer's own word comes first. */
        const val EXPIRY_GRACE_MS = 10_000L
        private const val MILLIS_PER_SECOND = 1_000L

        /** The same time read twice differs by this much: the computer sends whole seconds. */
        private const val CLOCK_JITTER_MS = 2_000L
        private const val MAX_UNSETTLED = 100

        private fun Long.toMillis(aheadMillis: Long): Long = this * MILLIS_PER_SECOND - aheadMillis
    }
}
