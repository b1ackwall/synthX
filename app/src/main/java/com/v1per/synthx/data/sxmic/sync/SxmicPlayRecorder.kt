package com.v1per.synthx.data.sxmic.sync

/**
 * Writes how deliveries of plays and undos ended into their transactions, by this phone's own numbers: what it wrote is
 * the truth, whatever the computer heard. Like [SxmicJobRecorder] it uses [SxmicTransactionRecorder]'s queue: every call
 * returns at once, and nothing that goes wrong reaches the delivery.
 */
internal class SxmicPlayRecorder(
    private val recorder: SxmicTransactionRecorder,
    private val songs: () -> SxmicPlayTransactionDao,
    /** The names of these songs as they are now; one that is gone is left out. */
    private val names: suspend (List<String>) -> Map<String, SxmicSongName>,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** [kept] has ended. Again for the same one changes nothing. */
    fun ended(kept: SxmicKeptPlays) {
        val end = kept.end ?: return
        val now = clock()
        recorder.record { dao ->
            val row = dao.read(kept.requestId) ?: return@record
            if (row.current.isOver) return@record
            if (end.problem != null) {
                recorder.move(dao, row.id, endedAs(end)) { withoutPlays(end, now) }
            } else {
                putSongs(row.id, end.songs.orEmpty())
                recorder.move(dao, row.id, SxmicTransactionState.SUCCESS) {
                    val counts = plays?.copy(added = end.added, present = end.present, removed = end.removed)
                    copy(finishedAt = now, plays = counts)
                }
            }
        }
    }

    /** Nothing was written: a cancel on the computer is the reason if there was one. */
    private fun endedAs(end: SxmicPlaysEnd): SxmicTransactionState =
        if (end.closedAs == CANCELLED) SxmicTransactionState.CANCELLED else SxmicTransactionState.FAILED

    private fun SxmicTransactionEntity.withoutPlays(end: SxmicPlaysEnd, now: Long) = copy(
        reason = if (end.closedAs == null) end.problem else end.closedReason,
        cancelledBy = COMPUTER.takeIf { end.closedAs == CANCELLED },
        finishedAt = now,
    )

    private suspend fun putSongs(id: String, results: List<SxmicSongPlays>) {
        for (part in results.chunked(PART)) {
            val known = names(part.map { it.id })
            songs().putSongs(part.flatMap { rows(id, it, known[it.id]) })
        }
    }

    private fun rows(id: String, song: SxmicSongPlays, name: SxmicSongName?): List<SxmicPlaySongEntity> =
        (song.added.keys + song.present.keys + song.removed.keys).map { service ->
            SxmicPlaySongEntity(
                transactionId = id,
                songId = song.id,
                service = service,
                title = name?.title,
                artist = name?.artist,
                added = song.added[service] ?: 0,
                present = song.present[service] ?: 0,
                removed = song.removed[service] ?: 0,
            )
        }

    private companion object {
        const val PART = 200
        const val CANCELLED = "cancelled"
        const val COMPUTER = "computer"
    }
}
