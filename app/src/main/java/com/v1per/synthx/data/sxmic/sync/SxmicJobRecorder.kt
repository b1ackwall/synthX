package com.v1per.synthx.data.sxmic.sync

import android.database.SQLException
import com.v1per.synthx.data.sxmic.SxmicJob
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicRequestState
import kotlinx.coroutines.CompletableDeferred
import java.io.IOException

/**
 * Writes what happens to transfers and deliveries of vectors into their transactions: the counts, a result per song and
 * the timeline. Like [SxmicTransactionRecorder], whose queue it uses, every call returns at once and nothing that goes
 * wrong reaches the transfer. What comes while an earlier step is still being written is gathered and written together.
 *
 * A job whose request this phone did not record is not recorded either.
 */
internal class SxmicJobRecorder(
    private val recorder: SxmicTransactionRecorder,
    private val songs: () -> SxmicJobTransactionDao,
    /** The names of these songs as they are now; one that is gone is left out. */
    private val names: suspend (List<String>) -> Map<String, SxmicSongName>,
    private val clock: () -> Long = System::currentTimeMillis,
) : SxmicJobObserver {
    private class Gathered {
        var job: Pair<SxmicJob, Boolean>? = null
        val songs = LinkedHashMap<String, SxmicSongResult>()
    }

    private val monitor = Any()
    private val gathered = LinkedHashMap<String, Gathered>()
    private val unwritten = HashMap<String, LinkedHashMap<String, SxmicSongResult>>()

    override fun progress(job: SxmicJob, lost: Boolean) = gather(job.requestId) { this.job = job to lost }

    override fun songs(requestId: String, results: List<SxmicSongResult>) =
        gather(requestId) { results.forEach { songs[it.songId] = it } }

    private fun gather(id: String, note: Gathered.() -> Unit) {
        synchronized(monitor) {
            val waiting = id in gathered
            gathered.getOrPut(id) { Gathered().apply { unwritten.remove(id)?.let(songs::putAll) } }.note()
            if (waiting) return
        }
        recorder.record { write(it, id) }
    }

    private suspend fun write(dao: SxmicTransactionDao, id: String) {
        val found = synchronized(monitor) { gathered.remove(id) } ?: return
        val row = try {
            val row = openRow(dao, id) ?: return
            putSongs(id, found.songs.values.toList())
            row
        } catch (e: IOException) {
            keep(id, found)
            throw e
        } catch (e: SQLException) {
            keep(id, found)
            throw e
        }
        val (job, lost) = found.job ?: return
        val left = row.counts.copy(
            skipped = songs().skipped(id, missing = true),
            unsent = songs().skipped(id, missing = false),
        )
        apply(dao, row, SxmicJobSituation.of(job, left, lost, songs().skippedBytes(id)))
    }

    /** The songs of a failed write go with the next one. */
    private fun keep(id: String, failed: Gathered) = synchronized(monitor) {
        val unwritten = unwritten.getOrPut(id, ::LinkedHashMap)
        unwritten += failed.songs
    }

    /** This phone stopped the job, or its computer paused it: nothing moves until it goes on. */
    fun paused(id: String, reason: String) = recorder.record { dao ->
        val row = openRow(dao, id) ?: return@record
        if (row.acceptedAt != null) apply(dao, row, SxmicJobSituation(row.counts, pauses = withOpen(row, reason)))
    }

    /** What the computer says of an open job while this phone does not work on it. */
    fun mirrored(answer: SxmicWholeTransaction) = recorder.record { dao ->
        val row = openRow(dao, answer.wire.id) ?: return@record
        val counts = answer.wire.counts?.let(row.counts::after) ?: return@record
        // It answers this phone, so what it says of a missing connection is over.
        val reason = answer.wire.reason.takeIf { answer.wire.state == SxmicTransactionState.PAUSED.wire && it !in AWAY }
        apply(dao, row, SxmicJobSituation(counts, pauses = reason?.let { withOpen(row, it) }.orEmpty()))
    }

    /** [reason] before what interrupts the job already: nothing says that computing goes on meanwhile. */
    private suspend fun withOpen(row: SxmicTransactionEntity, reason: String): List<String> =
        listOf(reason) + openPauses(eventsOf(row)).filter { it == SxmicJobPause.COMPUTE_PAUSED && it != reason }

    /** What an older sXmic says of an open job: whether it is paused. */
    fun mirrored(id: String, state: SxmicRequestState, reason: String?) = recorder.record { dao ->
        val row = openRow(dao, id) ?: return@record
        val pauses = listOfNotNull((reason ?: SxmicJobPause.PROBLEM).takeIf { state == SxmicRequestState.PAUSED })
        apply(dao, row, SxmicJobSituation(row.counts, pauses = pauses))
    }

    /** What the computer recorded of a job that is over. */
    fun settled(answer: SxmicWholeTransaction, aheadMillis: Long) = recorder.record { settle(it, answer, aheadMillis) }

    /**
     * The run ended with [outcome] (null: none was there to end), and the computer gave [answer] about it (null: it was not asked). Returns the
     * transaction if it is over now.
     */
    suspend fun ended(
        id: String,
        outcome: SxmicRunOutcome?,
        answer: SxmicOutcome<SxmicWholeTransaction>?,
        aheadMillis: Long,
    ): SxmicTransactionEntity? {
        val end = CompletableDeferred<SxmicTransactionEntity?>()
        recorder.record { dao ->
            try {
                when {
                    answer is SxmicOutcome.Ok -> settle(dao, answer.value, aheadMillis)

                    outcome is SxmicRunOutcome.Finished && answer?.hasNoRecord() == true -> derive(dao, outcome.job)

                    outcome is SxmicRunOutcome.Stopped ->
                        openRow(dao, id)?.let {
                            apply(dao, it, SxmicJobSituation(it.counts, pauses = listOf(SxmicJobPause.PROBLEM)))
                        }
                }
                if (answer is SxmicOutcome.Failed || outcome in GONE) recorder.unconfirm(dao, id)
                end.complete(dao.read(id)?.takeIf { it.current.isOver })
            } finally {
                end.complete(null)
            }
        }
        return end.await()
    }

    private suspend fun settle(dao: SxmicTransactionDao, answer: SxmicWholeTransaction, aheadMillis: Long) {
        val wire = answer.wire
        val state = SxmicTransactionState.fromWire(wire.state)?.takeIf { it.isOver } ?: return
        val row = unsettledRow(dao, wire.id) ?: return
        putSongs(
            wire.id,
            answer.reasons.mapNotNull { song ->
                SxmicSongStep.fromWire(song.result)?.let { SxmicSongResult(song.id, it, song.reason) }
            },
        )
        val counts = wire.counts?.let(row.counts::after) ?: row.counts
        finish(row.copy(job = counts), state)
        recorder.settle(dao, wire, aheadMillis) { copy(job = counts) }
    }

    /** An older sXmic keeps no record: how the job ended follows from its last answer and what this phone left out. */
    private suspend fun derive(dao: SxmicTransactionDao, job: SxmicJob) {
        val row = openRow(dao, job.requestId) ?: return
        val counts = row.counts.copy(
            skipped = songs().skipped(row.id, missing = true),
            unsent = songs().skipped(row.id, missing = false),
        ).after(job, songs().skippedBytes(row.id))
        val cancelled = job.state == SxmicRequestState.CANCELLED
        val delivered = job.state == SxmicRequestState.DONE && job.outcome == OUTCOME_DELIVERED
        val state =
            if (cancelled) SxmicTransactionState.CANCELLED else sxmicJobResult(row.type, delivered, counts)
        finish(row.copy(job = counts), state)
        recorder.move(dao, row.id, state) {
            copy(
                job = counts,
                reason = job.reason,
                cancelledBy = "computer".takeIf { cancelled },
                finishedAt = clock(),
            )
        }
    }

    /** The last lines of the timeline, and no song left behind by a success. */
    private suspend fun finish(row: SxmicTransactionEntity, state: SxmicTransactionState) {
        if (row.acceptedAt == null) return
        val before = eventsOf(row)
        val now = clock()
        val last = sxmicTimeline(row.id, before, SxmicJobSituation(row.counts, pauses = openPauses(before)), now)
        songs().replaceEvents(
            row.id,
            last + SxmicJobEventEntity(row.id, last.last().position + 1, now, SxmicJobEvent.ENDED.wire),
        )
        if (state == SxmicTransactionState.SUCCESS) songs().allOnPhone(row.id)
    }

    private suspend fun apply(dao: SxmicTransactionDao, row: SxmicTransactionEntity, situation: SxmicJobSituation) {
        val accepted = if (row.current == SxmicTransactionState.WAITING) {
            row.movedTo(SxmicTransactionState.RUNNING) { copy(acceptedAt = acceptedAt ?: clock()) } ?: return
        } else {
            row
        }
        val before = eventsOf(accepted)
        val events = sxmicTimeline(row.id, before, situation, clock())
        if (events != before || events.size == 1) songs().replaceEvents(row.id, events)
        val moved = if (accepted.current == situation.state) accepted else accepted.movedTo(situation.state)
        val after = moved?.copy(job = situation.counts, reason = situation.reason) ?: return
        if (after != row) dao.update(after)
    }

    private suspend fun eventsOf(row: SxmicTransactionEntity): List<SxmicJobEventEntity> =
        songs().events(row.id).ifEmpty {
            listOf(SxmicJobEventEntity(row.id, 0, row.acceptedAt ?: clock(), SxmicJobEvent.ACCEPTED.wire))
        }

    /** What is known of a song never goes back, and its title stays as it was first. */
    private suspend fun putSongs(id: String, results: List<SxmicSongResult>) {
        for (part in results.chunked(PART)) {
            val known = songs().songsOf(id, part.map { it.songId }).associateBy { it.songId }
            val new = names(part.map { it.songId }.filter { it !in known })
            songs().putSongs(
                part.mapNotNull { result ->
                    val old = known[result.songId] ?: new[result.songId].let { name ->
                        SxmicJobSongEntity(id, result.songId, name?.title, name?.artist, result.size, "", null)
                    }
                    val done = SxmicSongStep.fromWire(old.step)
                    if (done != null && done >= result.step) return@mapNotNull null
                    old.copy(step = result.step.wire, reason = result.reason, size = old.size ?: result.size)
                },
            )
        }
    }

    private suspend fun openRow(dao: SxmicTransactionDao, id: String): SxmicTransactionEntity? =
        unsettledRow(dao, id)?.takeIf { it.current.isOpen }

    private suspend fun unsettledRow(dao: SxmicTransactionDao, id: String): SxmicTransactionEntity? =
        dao.read(id)?.takeIf { it.type in SxmicTransactionType.JOBS && !it.current.isOver }

    private companion object {
        const val PART = 200
        const val OUTCOME_DELIVERED = "delivered"
        val AWAY = setOf(SxmicJobPause.CONNECTION_LOST, SxmicJobPause.WAITING_FOR_PHONE)
        val GONE = setOf(SxmicRunOutcome.JobGone, SxmicRunOutcome.PairingLost)
    }
}

private val SxmicTransactionEntity.counts: SxmicJobCounts get() = job ?: SxmicJobCounts()
