package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.sxmic.SxmicErrorCode
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicHistoryRow
import com.v1per.synthx.data.sxmic.SxmicProblem
import java.io.IOException

/** Stopped before anything was written. */
internal val NOTHING_WRITTEN = SxmicPlaysEnd(problem = SxmicProblem.PHONE_ERROR.wire)

/** The write did not take place. */
internal val NOT_SAVED = SxmicPlaysEnd(problem = SxmicProblem.HISTORY_WRITE_FAILED.wire)

/**
 * How [found] ended, by what is kept of it and the listening history. A write is one transaction, so it took place in
 * full or not at all: a delivery whose plays are all there, or of which one row carries its ID, was written; an undo of
 * which no row is left was done. Changes nothing. Throws when the history cannot be read.
 */
internal suspend fun sxmicTruth(
    found: SxmicKeptPlays,
    history: SxmicHistoryStore,
    rows: (SxmicKeptPlays) -> Sequence<List<SxmicHistoryRow>>,
): SxmicPlaysEnd {
    found.end?.let { return it }
    if (!found.writing) return NOTHING_WRITTEN
    val delivery = found.history
    if (delivery == null) {
        val left = history.held(checkNotNull(found.undo).deliveryId)
        return if (left.isEmpty()) SxmicPlaysEnd.removed(found.removing.orEmpty(), change = null) else NOT_SAVED
    }
    return try {
        val recount = history.recount(delivery.deliveryId, rows(found))
        if (recount.written) SxmicPlaysEnd.added(recount.songs, change = null) else NOT_SAVED
    } catch (_: IOException) {
        // The kept rows are damaged: the rows that carry the ID still tell, without the numbers per song.
        val added = history.held(delivery.deliveryId).sumOf { it.removed.values.sum() }
        if (added > 0) SxmicPlaysEnd(added = added, present = (delivery.plays - added).coerceAtLeast(0)) else NOT_SAVED
    }
}

/** The computer will never take this result: it ended the request and is an older one, or does not know it. */
internal fun SxmicFailure.isFinal(): Boolean = this is SxmicFailure.Server && code in FINAL

private val FINAL = setOf(
    SxmicErrorCode.REQUEST_CLOSED,
    SxmicErrorCode.NOT_FOUND,
    SxmicErrorCode.METHOD_NOT_ALLOWED,
    SxmicErrorCode.NOT_ACCEPTED,
    SxmicErrorCode.NOT_A_HISTORY_REQUEST,
    SxmicErrorCode.BAD_REQUEST,
    SxmicErrorCode.RECEIPT_MISMATCH,
)
