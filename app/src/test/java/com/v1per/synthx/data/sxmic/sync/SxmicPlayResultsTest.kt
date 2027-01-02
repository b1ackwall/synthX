package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.sxmic.SxmicErrorCode
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicPlayService
import com.v1per.synthx.data.sxmic.SxmicRequest
import com.v1per.synthx.data.sxmic.SxmicRequestState
import com.v1per.synthx.ui.testing.TestTimeouts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * No result is lost ([SxmicPlayResults]): synthX stops at every moment of a delivery and an undo, and the next start
 * tells the computer what the listening history holds, writing nothing itself.
 */
class SxmicPlayResultsTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm()

    @get:Rule
    val folder = TemporaryFolder()

    private val phone by lazy { SxmicPlaysFixture(folder.root) }
    private val id = SxmicSyncFixtures.REQUEST_ID
    private val device = SxmicSyncFixtures.DEVICE_ID

    private suspend fun startAgain(saved: Boolean = true) {
        phone.restart()
        phone.api.calls.clear()
        phone.results.recover { saved }
    }

    private fun said() = phone.api.calls.filter { "receipt" in it || "report" in it }

    /** synthX stops inside the write: with [committed] the transaction was already kept. */
    private suspend fun stopInTheWrite(request: SxmicRequest, committed: Boolean) {
        val before = phone.store.rows
        val files = File(folder.root, request.id)
        val aside = File(folder.root.parentFile, "${folder.root.name}-aside")
        phone.store.duringWrite = { files.copyRecursively(aside, overwrite = true) }
        phone.run(request)
        phone.store.duringWrite = {}
        if (!committed) phone.store.rows = before
        aside.copyRecursively(files, overwrite = true)
        aside.deleteRecursively()
    }

    @Test fun aStopJustAfterTheWriteIsFoundOutFromTheHistory(): Unit = runBlocking {
        stopInTheWrite(phone.request(), committed = true)
        val table = phone.table()
        phone.api.addedSongs.clear()
        startAgain()
        assertNull(phone.results.tell(device))
        assertEquals(listOf("history receipt 5 2"), said())
        assertEquals(3, phone.api.addedSongs.sumOf { it.songs.size }, "the numbers per song too")
        assertEquals(table, phone.table())
        assertEquals(1, phone.store.writes, "nothing is written again")
        assertEquals(emptyList(), phone.keptFolders())
    }

    @Test fun aStopJustBeforeTheWriteIsFoundOutToo(): Unit = runBlocking {
        val before = phone.table()
        stopInTheWrite(phone.request(), committed = false)
        startAgain()
        phone.results.tell(device)
        assertEquals(listOf("report $id history_write_failed"), said())
        assertEquals(before, phone.table())
    }

    /** Every play was there already, so no row carries the ID: a complete delivery all the same. */
    @Test fun aStopAfterAWriteThatAddedNothingIsASuccess(): Unit = runBlocking {
        phone.run()
        stopInTheWrite(phone.request(history = phone.params.copy(deliveryId = "h_TheSameAgain")), committed = true)
        startAgain()
        phone.results.tell(device)
        assertEquals(listOf("history receipt 0 7"), said())
    }

    @Test fun aStopInAnUndoIsFoundOutEitherWay(): Unit = runBlocking {
        phone.run()
        val undo = phone.undoRequest()
        stopInTheWrite(undo, committed = false)
        val table = phone.table()
        startAgain()
        phone.results.tell(device)
        assertEquals(listOf("report ${undo.id} history_write_failed"), said())
        assertEquals(table, phone.table())
        stopInTheWrite(undo, committed = true)
        startAgain()
        phone.results.tell(device)
        assertEquals(listOf("history undo receipt 5"), said(), "what was there just before it")
    }

    /** The kept plays are damaged: the rows that carry the delivery's ID still say that it was written. */
    @Test fun damagedFilesStillGiveTheNumbersInAll(): Unit = runBlocking {
        stopInTheWrite(phone.request(), committed = true)
        File(folder.root, "$id/1.chunk").writeText("{}")
        startAgain()
        phone.api.addedSongs.clear()
        phone.results.tell(device)
        assertEquals(listOf("history receipt 5 2"), said())
        assertEquals(emptyList(), phone.api.addedSongs)
    }

    @Test fun aStopBeforeTheWriteSaysThatNothingWasWritten(): Unit = runBlocking {
        phone.accept(phone.request())
        phone.results.writeChunk(id, 0, "x".toByteArray())
        startAgain()
        phone.results.tell(device)
        assertEquals(listOf("report $id phone_error"), said())
    }

    /** The accept may not have arrived: then the computer's question still stands and nothing is reported. */
    @Test fun aStopAroundTheAcceptAsksTheComputerFirst(): Unit = runBlocking {
        phone.results.begin(id, device)
        startAgain()
        phone.api.onRequest = { SxmicOutcome.Ok(phone.request(SxmicRequestState.PICKED_UP)) }
        phone.results.tell(device)
        assertEquals(emptyList(), said())
        assertEquals(emptyList(), phone.keptFolders())

        phone.results.begin(id, device)
        startAgain()
        phone.api.onRequest = { SxmicOutcome.Ok(phone.request(SxmicRequestState.ACCEPTED)) }
        phone.results.tell(device)
        assertEquals(listOf("report $id phone_error"), said())
    }

    /** The answer to the accept is lost, and the user accepts again while the computer is being asked. */
    @Test fun aSecondAcceptWaitsForWhatIsSaidAboutTheFirst(): Unit = runBlocking {
        phone.results.begin(id, device)
        phone.results.notAccepted(id, SxmicFailure.Unreachable)
        val asked = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        phone.api.onRequest = {
            asked.complete(Unit)
            runBlocking { answer.await() }
            SxmicOutcome.Ok(phone.request(SxmicRequestState.PICKED_UP))
        }
        val telling = async(Dispatchers.IO) { phone.results.tell(device) }
        asked.await()
        val again = async(Dispatchers.IO) { phone.results.begin(id, device) }
        kotlinx.coroutines.delay(100)
        assertFalse(again.isCompleted)
        answer.complete(Unit)
        telling.await()
        assertTrue(again.await())
        assertTrue(phone.results.isKept(id), "the second accept's record is not dropped with the first's")
        assertEquals(listOf(id), phone.keptFolders())
    }

    @Test fun aRefusedAcceptLeavesNothing(): Unit = runBlocking {
        phone.results.begin(id, device)
        phone.results.notAccepted(id, SxmicFailure.Server(SxmicErrorCode.REQUEST_CLOSED, 409, false))
        assertFalse(phone.results.isKept(id))
        assertEquals(emptyList(), phone.keptFolders())
    }

    @Test fun anUnconfirmedResultIsToldAgainUntilItIsConfirmed(): Unit = runBlocking {
        phone.api.onHistoryReceipt = { _, _ -> SxmicOutcome.Failed(SxmicFailure.Unreachable) }
        phone.run()
        startAgain()
        assertEquals(SxmicFailure.Unreachable, phone.results.tell(device))
        assertEquals(listOf(id), phone.keptFolders())
        phone.api.onHistoryReceipt = { added, present ->
            SxmicOutcome.Ok(com.v1per.synthx.data.sxmic.SxmicHistoryReceipt(added, present))
        }
        phone.api.calls.clear()
        assertNull(phone.results.tell(device))
        assertNull(phone.results.tell(device))
        assertEquals(listOf("history receipt 5 2"), said(), "once it is confirmed it is not said again")
    }

    @Test fun eachComputerHearsItsOwnResultOnly(): Unit = runBlocking {
        phone.api.onHistoryReceipt = { _, _ -> SxmicOutcome.Failed(SxmicFailure.Unreachable) }
        phone.run()
        phone.api.calls.clear()
        assertNull(phone.results.tell("d_LaptopLapt0"))
        assertEquals(emptyList(), phone.api.calls)
        assertEquals(listOf(id), phone.keptFolders())
        phone.results.forget("d_LaptopLapt0")
        assertEquals(listOf(id), phone.keptFolders())
        phone.results.forget(device)
        assertEquals(emptyList(), phone.keptFolders())
    }

    /** An older sXmic refuses a result for a request that has ended, or knows no results per song. */
    @Test fun aComputerThatCannotTakeItIsNotAskedForEver(): Unit = runBlocking {
        for (code in listOf(SxmicErrorCode.REQUEST_CLOSED, SxmicErrorCode.NOT_FOUND)) {
            phone.api.onHistoryReceipt = { _, _ -> SxmicOutcome.Failed(SxmicFailure.Server(code, 409, false)) }
            phone.run()
            assertEquals(emptyList(), phone.keptFolders(), code.wire)
        }
    }

    @Test fun songResultsThatAreMissingAreSentAgainAndMismatchedOnesLeftOut(): Unit = runBlocking {
        var refusals = 1
        phone.api.onHistoryReceipt = { added, present ->
            if (refusals-- > 0) {
                SxmicOutcome.Failed(
                    SxmicFailure.Server(SxmicErrorCode.RESULTS_INCOMPLETE, 409, true, missingChunks = listOf(1)),
                )
            } else {
                SxmicOutcome.Ok(com.v1per.synthx.data.sxmic.SxmicHistoryReceipt(added, present))
            }
        }
        phone.run()
        assertEquals(listOf("0", "1", "1"), phone.api.calls.filter { "songs" in it }.map { it.takeLast(1) })

        phone.api.receiptMessages.clear()
        phone.api.onHistoryReceipt = { added, present ->
            if (phone.api.receiptMessages.last() != null) {
                SxmicOutcome.Failed(SxmicFailure.Server(SxmicErrorCode.RECEIPT_MISMATCH, 422, false))
            } else {
                SxmicOutcome.Ok(com.v1per.synthx.data.sxmic.SxmicHistoryReceipt(added, present))
            }
        }
        phone.run()
        assertEquals(listOf(2, null), phone.api.receiptMessages)
        assertEquals(emptyList(), phone.keptFolders())
    }

    /** Android's time limit or a closing app cancels the run: before the write nothing was written, in it it goes on. */
    @Test fun aStoppedRunIsCertain(): Unit = runBlocking {
        phone.api.onHistoryChunk = { throw CancellationException("stopped") }
        phone.accept(phone.request())
        runCatching { phone.receiver().run(phone.request()) }
        assertEquals("phone_error", phone.results.ends.value.getValue(id).end?.problem)

        val fresh = SxmicPlaysFixture(folder.newFolder())
        stopWhileWriting(fresh)
        assertEquals(5, fresh.results.ends.value.getValue(id).end?.added)
        assertEquals(8, fresh.table().size)
    }

    /** Cancels the run while its write is open, and lets the write go on only then. */
    private suspend fun stopWhileWriting(phone: SxmicPlaysFixture) = coroutineScope {
        val writing = CompletableDeferred<Unit>()
        val goOn = CompletableDeferred<Unit>()
        phone.store.duringWrite = {
            writing.complete(Unit)
            goOn.await()
        }
        val run = launch(Dispatchers.IO) { phone.run() }
        writing.await()
        run.cancel()
        goOn.complete(Unit)
        run.join()
    }

    /** Stopped in a write whose outcome cannot be read: nobody is told that nothing was written. */
    @Test fun aStoppedRunWithAnUnknownWriteStaysOpen(): Unit = runBlocking {
        phone.store.fault = WriteFault.AFTER_COMMIT
        phone.api.onRequest = {
            phone.store.unreadable = true
            SxmicOutcome.Ok(phone.request(SxmicRequestState.IN_PROGRESS))
        }
        stopWhileWriting(phone)
        phone.results.abandon(id)
        assertNull(phone.results.ends.value[id])
        assertEquals(listOf(id), phone.keptFolders())
        phone.store.unreadable = false
        startAgain()
        phone.results.tell(device)
        assertEquals(listOf("history receipt 5 2"), said())
    }

    /** What was found wrong is not in the history: a restart must still know it. */
    @Test fun theReasonOfAFailureOutlivesARestart(): Unit = runBlocking {
        phone.api.onHistoryChunk = { SxmicOutcome.Ok("{}".toByteArray()) }
        phone.api.onReport = { SxmicOutcome.Failed(SxmicFailure.Unreachable) }
        phone.run()
        assertEquals(listOf(id), phone.keptFolders())
        phone.api.onReport = { SxmicOutcome.Ok(phone.request(SxmicRequestState.FAILED)) }
        startAgain()
        phone.results.tell(device)
        assertEquals(listOf("report $id history_invalid"), said())
    }

    /** The same delivery ID once more, not only the same plays: its own result, and no play more. */
    @Test fun aRepeatedDeliveryIdGivesItsFirstResult(): Unit = runBlocking {
        phone.run()
        val table = phone.table()
        phone.api.calls.clear()
        phone.run()
        assertEquals(listOf("history receipt 5 2"), said())
        assertEquals(table, phone.table())
    }

    /** A Spotify play with another end time is another play, so finding that one proves no write. */
    @Test fun anotherEndOfTheSameTrackProvesNothing(): Unit = runBlocking {
        val play = phone.rows.first { it.service == SxmicPlayService.SPOTIFY }
        val other = play.copy(endedAt = play.endedAt + 1)
        phone.store.rows = listOf(SxmicHistoryWrite.entity(other, "h_EarlierDeliv"))
        assertFalse(phone.store.recount(phone.params.deliveryId, sequenceOf(listOf(play))).written)
        assertTrue(phone.store.recount(phone.params.deliveryId, sequenceOf(listOf(other))).written)
    }

    @Test fun whatAnUnsavedComputerLeftIsRecordedAndDropped(): Unit = runBlocking {
        stopInTheWrite(phone.request(), committed = true)
        startAgain(saved = false)
        assertEquals(5, phone.results.ends.value.getValue(id).end?.added)
        assertEquals(emptyList(), phone.keptFolders())
    }

    /** The history cannot be read at the start: nothing is claimed, and the next start looks again. */
    @Test fun anUnreadableHistoryLeavesItForTheNextStart(): Unit = runBlocking {
        stopInTheWrite(phone.request(), committed = true)
        phone.store.unreadable = true
        startAgain()
        phone.results.tell(device)
        assertEquals(emptyList(), said())
        assertTrue(phone.results.isKept(id))
        phone.store.unreadable = false
        startAgain()
        phone.results.tell(device)
        assertEquals(listOf("history receipt 5 2"), said())
    }

    /** Replace Song moved the delivery's plays to another song meanwhile: they still carry its ID. */
    @Test fun movedRowsStillCount(): Unit = runBlocking {
        stopInTheWrite(phone.request(), committed = true)
        val song = phone.rows.last().songId
        phone.store.rows = phone.store.rows.map { if (it.songId == song) it.copy(songId = "replaced") else it }
        startAgain()
        phone.results.tell(device)
        assertEquals(listOf("history receipt 5 2"), said())
    }

    @Test fun aFolderWithoutARecordIsDeleted(): Unit = runBlocking {
        File(folder.root, "r_Unreadable00").mkdirs()
        File(folder.root, "r_Unreadable00/record.json").writeText("{")
        startAgain()
        assertEquals(emptyList(), phone.keptFolders())
        assertFalse(phone.results.begin("../outside", device))
    }
}
