package com.v1per.synthx.ui.screens.sxmic

import com.v1per.synthx.R
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicHistoryParams
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicRequest
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import com.v1per.synthx.data.sxmic.SxmicRequestState
import com.v1per.synthx.data.sxmic.SxmicUndoParams
import com.v1per.synthx.data.sxmic.TransactionWire
import com.v1per.synthx.data.sxmic.sync.SxmicHistoryRunState
import com.v1per.synthx.data.sxmic.sync.SxmicPlayCounts
import com.v1per.synthx.data.sxmic.sync.SxmicPlaysEnd
import com.v1per.synthx.data.sxmic.sync.SxmicServicePlays
import com.v1per.synthx.data.sxmic.sync.SxmicSongPlays
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures.PAIRING
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures.REQUEST_ID
import com.v1per.synthx.data.sxmic.sync.SxmicTransactionEntity
import com.v1per.synthx.data.sxmic.sync.SxmicTransactionRules
import com.v1per.synthx.data.sxmic.sync.SxmicTransactionState
import com.v1per.synthx.data.sxmic.sync.SxmicTransactionType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Deliveries of plays and undos in the record of transactions, by this phone's own numbers, in every state. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class SxmicPlayTransactionTest : SxmicViewModelTestBase() {
    private val params = SxmicHistoryParams("h_Sv3nT6wQx9Ya", 7, 3, 2, 4, 131_072, "0".repeat(64))

    private fun history(state: SxmicRequestState) =
        SxmicSyncFixtures.request(SxmicRequestKind.HISTORY, state).copy(history = params)

    private fun undo(state: SxmicRequestState) = SxmicSyncFixtures.request(SxmicRequestKind.HISTORY_UNDO, state)
        .copy(undo = SxmicUndoParams(params.deliveryId, 5, createdAtSeconds = 50))

    private fun row(): SxmicTransactionEntity = assertNotNull(transactionRows.row(REQUEST_ID))

    private fun asked(request: (SxmicRequestState) -> SxmicRequest = ::history): SxmicViewModel {
        store.pairing = PAIRING
        answer(request(SxmicRequestState.PENDING))
        api.onPickup = { SxmicOutcome.Ok(request(SxmicRequestState.PICKED_UP)) }
        api.onAccept = { SxmicOutcome.Ok(request(SxmicRequestState.ACCEPTED)) }
        return viewModel()
    }

    private fun accepted(
        request: (SxmicRequestState) -> SxmicRequest = ::history,
        end: SxmicPlaysEnd?,
        write: Boolean = true,
    ) {
        historyResult = { id ->
            runBlocking {
                if (write) session!!.plays.writing(id)
                end?.let { session!!.plays.end(id, it) }
            }
            SxmicHistoryRunState.Unknown(id)
        }
        val vm = asked(request)
        val visible = vm.show()
        assertEquals(SxmicTransactionState.WAITING, row().current)
        answer(request(SxmicRequestState.ACCEPTED))
        vm.acceptTransfer()
        visible.cancel()
    }

    private val songs = listOf(
        SxmicSongPlays("song-a", added = mapOf("tidal" to 1), present = mapOf("spotify" to 1)),
        SxmicSongPlays("song-b", added = mapOf("apple_music" to 4), present = mapOf("spotify" to 1)),
    )

    @Test fun aDeliveryIsRecordedWithThePhonesNumbers() {
        accepted(end = SxmicPlaysEnd.added(songs, null))
        assertEquals(SxmicTransactionType.ADD_PLAYS, row().type)
        assertEquals(SxmicTransactionState.SUCCESS, row().current)
        assertEquals(SxmicPlayCounts(params.deliveryId, 7, null, added = 5, present = 2, removed = 0), row().plays)
        assertEquals(4, playRows.songs.value.size, "one row per song and service")
        assertEquals(
            listOf(4, 0),
            playRows.songs.value.single {
                it.service == "apple_music"
            }.run { listOf(added, present) },
        )
    }

    @Test fun anUndoIsRecordedWithWhatItRemovedAndWhen() {
        accepted(::undo, SxmicPlaysEnd.removed(listOf(SxmicSongPlays("song-a", removed = mapOf("tidal" to 5))), null))
        assertEquals(SxmicTransactionType.UNDO_PLAYS, row().type)
        assertEquals(SxmicPlayCounts(params.deliveryId, 5, 51_000, 0, 0, removed = 5), row().plays)
    }

    @Test fun whatWasNotWrittenIsFailedOrCancelledOnTheComputer() {
        accepted(end = SxmicPlaysEnd(problem = "history_invalid"), write = false)
        assertEquals(SxmicTransactionState.FAILED, row().current)
        assertEquals("history_invalid", row().reason)
    }

    @Test fun aCancelOnTheComputerThatCameInTimeIsCancelled() {
        accepted(
            end = SxmicPlaysEnd(
                problem = "history_write_failed",
                closedAs = "cancelled",
                closedReason = "pc_cancelled",
            ),
        )
        assertEquals(SxmicTransactionState.CANCELLED, row().current)
        assertEquals(listOf("pc_cancelled", "computer"), listOf(row().reason, row().cancelledBy))
    }

    /** While this phone does not know yet, the computer's word does not count; once it does, its own numbers do. */
    @Test fun aDeliveryUnderWayIsNotAskedAbout() {
        val done = CompletableDeferred<Unit>()
        historyResult = { SxmicHistoryRunState.Running(it) }
        accepted(end = null)
        assertEquals(SxmicTransactionState.RUNNING, row().current)
        api.onTransaction = { SxmicOutcome.Ok(TransactionWire(it, "add_plays", "failed", "history_timeout", null)) }
        val visible = viewModel().show()
        answer(null)
        session!!.pingSoon()
        assertEquals(0, api.calls.count { it.startsWith("transaction") })
        runBlocking { session!!.plays.end(REQUEST_ID, SxmicPlaysEnd.added(songs, null)) }
        assertEquals(SxmicTransactionState.SUCCESS, row().current)
        done.complete(Unit)
        visible.cancel()
    }

    @Test fun declinedIsDeclined() {
        val vm = asked()
        val visible = vm.show()
        answer(null)
        vm.declineTransfer()
        assertEquals(SxmicTransactionState.DECLINED, row().current)
        assertEquals(emptyList(), historyRuns)
        visible.cancel()
    }

    /** The answer to the accept is lost: nothing runs, and the computer is asked what it has before it is told. */
    @Test fun aLostAcceptStartsNothing() {
        val vm = asked()
        api.onAccept = { SxmicOutcome.Failed(SxmicFailure.Unreachable) }
        api.onRequest = { SxmicOutcome.Failed(SxmicFailure.Unreachable) }
        val visible = vm.show()
        vm.acceptTransfer()
        assertEquals(emptyList(), historyRuns)
        assertTrue(runBlocking { session!!.plays.isKept(REQUEST_ID) })
        visible.cancel()
    }

    @Test fun neitherTypeIsEverPartialOrPaused() {
        for (type in SxmicTransactionType.PLAYS) {
            val running = SxmicTransactionState.RUNNING
            val next = SxmicTransactionState.entries.filter {
                SxmicTransactionRules.mayChange(type, running, it)
            }.toSet()
            assertTrue(SxmicTransactionState.SUCCESS in next && SxmicTransactionState.UNCONFIRMED in next)
            assertTrue(SxmicTransactionState.PARTIAL !in next && SxmicTransactionState.PAUSED !in next)
        }
    }

    private fun shown(type: String, state: SxmicTransactionState, plays: SxmicPlayCounts?) = SxmicTransactionRow(
        id = REQUEST_ID,
        type = type,
        state = state,
        phoneName = "Example phone",
        computerName = "PC",
        askedAt = 1,
        plays = plays,
    )

    @Test fun nothingWasAddedIsSaidOnlyWhenItIsCertain() {
        val certain = setOf(
            SxmicTransactionState.FAILED,
            SxmicTransactionState.CANCELLED,
            SxmicTransactionState.DECLINED,
            SxmicTransactionState.EXPIRED,
            SxmicTransactionState.PARTIAL,
        )
        for (state in SxmicTransactionState.entries) {
            val add = SxmicPlayTransactionText.nothingDone(shown(SxmicTransactionType.ADD_PLAYS, state, null))
            val undo = SxmicPlayTransactionText.nothingDone(shown(SxmicTransactionType.UNDO_PLAYS, state, null))
            assertEquals(R.string.sxmic_plays_none_added.takeIf { state in certain }, add, "$state")
            assertEquals(R.string.sxmic_plays_none_removed.takeIf { state in certain }, undo, "$state")
        }
    }

    @Test fun theResultLineIsTheNumbers() {
        val counts = SxmicPlayCounts("h_1", 7, null, added = 5, present = 2, removed = 0)
        fun line(type: String, counts: SxmicPlayCounts, state: SxmicTransactionState = SxmicTransactionState.SUCCESS) =
            SxmicPlayTransactionText.result(shown(type, state, counts))?.text
        val add = SxmicTransactionType.ADD_PLAYS
        val undo = SxmicTransactionType.UNDO_PLAYS
        assertEquals(R.plurals.sxmic_plays_added_present, line(add, counts))
        assertEquals(R.plurals.sxmic_plays_added, line(add, counts.copy(present = 0)))
        assertEquals(R.plurals.sxmic_plays_adding, line(add, counts, SxmicTransactionState.RUNNING))
        assertEquals(R.plurals.sxmic_plays_removed, line(undo, counts.copy(removed = 4)))
        assertEquals(R.string.sxmic_plays_already_undone, line(undo, counts))
        assertNull(line(add, counts.copy(added = null)), "settled by the computer alone")
        assertNull(line(add, counts, SxmicTransactionState.UNCONFIRMED))
        assertEquals(
            R.plurals.sxmic_plays_service_added_present,
            SxmicPlayTransactionText.service(SxmicServicePlays("tidal", 1, 2, 0), "Tidal")?.text,
        )
        assertNull(SxmicPlayTransactionText.service(SxmicServicePlays("tidal", 0, 0, 0), "Tidal"))
    }
}
