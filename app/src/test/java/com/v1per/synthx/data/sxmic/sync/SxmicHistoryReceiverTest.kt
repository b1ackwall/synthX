package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.sxmic.AddedSongsBody
import com.v1per.synthx.data.sxmic.RemovedSongsBody
import com.v1per.synthx.data.sxmic.SxmicErrorCode
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicJson
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicProblem
import com.v1per.synthx.data.sxmic.SxmicRequestState
import com.v1per.synthx.ui.testing.TestTimeouts
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [SxmicHistoryReceiver] against a fake computer that answers the protocol's example of all three services, and a
 * history in memory under the app's own write code: a good delivery is written once and its numbers are the vectors';
 * anything wrong with it, or a request that is no longer open, leaves the history as it was.
 */
class SxmicHistoryReceiverTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm()

    @get:Rule
    val folder = TemporaryFolder()

    private val phone by lazy { SxmicPlaysFixture(folder.root) }
    private val id = SxmicSyncFixtures.REQUEST_ID

    private fun failsWith(problem: SxmicProblem, run: suspend () -> SxmicHistoryRunState): Unit = runBlocking {
        val before = phone.table()
        assertEquals(SxmicHistoryRunState.Failed(id, problem), run())
        assertEquals(before, phone.table())
        assertEquals(0, phone.store.writes)
        assertEquals("report $id ${problem.wire}", phone.api.calls.last())
        assertEquals(emptyList(), phone.keptFolders())
    }

    @Test fun theExampleIsWrittenOnceAndItsResultIsTheVectors(): Unit = runBlocking {
        assertEquals(SxmicHistoryRunState.Added(id, 5, 2), phone.run())
        assertEquals(3 + 5, phone.table().size, "the three held plays and the five new ones")
        val messages = phone.example.getValue("song_messages").jsonArray.map { it.toString() }
        assertEquals(
            messages,
            phone.api.addedSongs.map {
                SxmicJson.encodeToString(AddedSongsBody.serializer(), it)
            },
        )
        assertEquals(
            listOf(
                "history chunk 0",
                "history chunk 1",
                "request $id",
                "history songs 0",
                "history songs 1",
                "history receipt 5 2",
            ),
            phone.api.calls,
        )
        assertEquals(listOf<Int?>(2), phone.api.receiptMessages)
        assertEquals(phone.store.change, phone.api.changes.single())
        assertEquals(emptyList(), phone.keptFolders(), "confirmed: nothing is kept")
    }

    @Test fun theSameDeliveryAgainAddsNothingAndItsUndoRemovesItsOwn(): Unit = runBlocking {
        val before = phone.table()
        phone.run()
        val after = phone.table()
        val again = phone.params.copy(deliveryId = "h_TheSameAgain")
        assertEquals(SxmicHistoryRunState.Added(id, 0, 7), phone.run(phone.request(history = again)))
        assertEquals(after, phone.table())

        val undo = phone.undoRequest()
        assertEquals(SxmicHistoryRunState.Removed(undo.id, 5), phone.run(undo))
        assertEquals(before, phone.table())
        assertEquals(
            phone.example.getValue("undo_song_messages").jsonArray.map { it.toString() },
            phone.api.removedSongs.map { SxmicJson.encodeToString(RemovedSongsBody.serializer(), it) },
        )
        assertEquals("history undo receipt 5", phone.api.calls.last())
        assertEquals(SxmicHistoryRunState.Removed(undo.id, 0), phone.run(undo), "undone already")
        assertEquals(before, phone.table())
    }

    /** What is there is never changed, even when the new one is longer, and a key counts once within a delivery. */
    @Test fun anApplePlayIsTheSameWhateverItsEnd(): Unit = runBlocking {
        phone.store.rows = emptyList()
        val rows = phone.example.getValue("same_key_twice").jsonObject.getValue("rows").jsonArray.map { it.jsonObject }
            // As the computer sends them: a reason it does not know is "unknown", and no shuffle is off.
            .map { row ->
                val reasons = listOf("reason_start", "reason_end").filter { row[it] is JsonNull }
                JsonObject(
                    row + reasons.associateWith { JsonPrimitive("unknown") } +
                        mapOf(
                            "shuffle" to
                                if (row["shuffle"] is JsonNull) JsonPrimitive(false) else row.getValue("shuffle"),
                        ),
                )
            }
        val params = phone.serve(rows)
        val run = phone.run(phone.request(history = params))
        assertEquals(SxmicHistoryRunState.Added(id, 3, rows.size - 3), run)
        val first = phone.store.rows.single { it.spotifyTrackUri == "apple:1700400000000" }
        assertEquals(1_700_400_300_000, first.endedAt, "the first one stays")
    }

    @Test fun aBadChunkIsInvalid() {
        val good = phone.api.onHistoryChunk
        val bodies = listOf<(ByteArray) -> ByteArray>(
            { it.decodeToString().replace("215000", "215001").toByteArray() },
            { "not json".toByteArray() },
            { it + ByteArray(phone.params.maxChunkBytes) { ' '.code.toByte() } },
        )
        for (change in bodies) {
            phone.api.onHistoryChunk = { SxmicOutcome.Ok(change((good(it) as SxmicOutcome.Ok).value)) }
            failsWith(SxmicProblem.HISTORY_INVALID) { phone.run() }
        }
    }

    @Test fun aSetThatDoesNotAddUpIsInvalid() {
        val params = phone.params
        for (bad in listOf(
            params.copy(plays = params.plays + 1),
            params.copy(plays = params.plays - 1),
            params.copy(sha256 = "0".repeat(64)),
            params.copy(services = mapOf("spotify" to 7)),
        )) {
            failsWith(SxmicProblem.HISTORY_INVALID) { phone.run(phone.request(history = bad)) }
        }
        failsWith(SxmicProblem.HISTORY_INVALID) { phone.run(phone.request(history = null)) }
    }

    @Test fun oneBadRowAtTheVeryEndRejectsEverything() {
        val rows = phone.example.getValue("rows").jsonArray.map { it.jsonObject }
        val bad = JsonObject(rows.last() + ("reason_end" to JsonPrimitive("bored")))
        val params = phone.serve(rows.dropLast(1) + bad)
        failsWith(SxmicProblem.HISTORY_INVALID) { phone.run(phone.request(history = params)) }
    }

    @Test fun aSongThePhoneDoesNotHoldIsInvalid() {
        phone.store.songs = phone.store.songs - phone.rows.last().songId
        failsWith(SxmicProblem.HISTORY_INVALID) { phone.run() }
    }

    /** Cancelled or timed out on the computer while the plays arrived. */
    @Test fun nothingIsWrittenForARequestThatHasEnded(): Unit = runBlocking {
        val before = phone.table()
        phone.api.onRequest = {
            SxmicOutcome.Ok(phone.request(SxmicRequestState.CANCELLED).copy(reason = "pc_cancelled"))
        }
        assertEquals(SxmicHistoryRunState.Closed(id), phone.run())
        assertEquals(before, phone.table())
        val end = checkNotNull(phone.results.ends.value.getValue(id).end)
        assertEquals(listOf("cancelled", "pc_cancelled"), listOf(end.closedAs, end.closedReason))
        assertEquals("report $id history_write_failed", phone.api.calls.last(), "certain on the computer too")
    }

    @Test fun nothingIsWrittenWhenTheComputerCannotBeAsked(): Unit = runBlocking {
        phone.api.onRequest = { SxmicOutcome.Failed(SxmicFailure.Unreachable) }
        assertEquals(SxmicHistoryRunState.Failed(id, SxmicProblem.PHONE_ERROR), phone.run())
        assertEquals(0, phone.store.writes)
    }

    @Test fun aFailedWriteIsReportedOnceTheHistoryConfirmsIt(): Unit = runBlocking {
        val before = phone.table()
        phone.store.fault = WriteFault.BEFORE_COMMIT
        assertEquals(SxmicHistoryRunState.Failed(id, SxmicProblem.HISTORY_WRITE_FAILED), phone.run())
        assertEquals(before, phone.table())
        assertTrue(phone.api.calls.none { it.startsWith("history receipt") }, "${phone.api.calls}")
    }

    /** The write threw after it had committed: the plays are there, and that is what both sides are told. */
    @Test fun aWriteThatTookPlaceAllTheSameIsASuccess(): Unit = runBlocking {
        phone.store.fault = WriteFault.AFTER_COMMIT
        assertEquals(SxmicHistoryRunState.Added(id, 5, 2), phone.run())
        val undo = phone.undoRequest()
        assertEquals(SxmicHistoryRunState.Removed(undo.id, 5), phone.run(undo))
        assertEquals(
            listOf("history receipt 5 2", "history undo receipt 5"),
            phone.api.calls.filter {
                "receipt" in it
            },
        )
    }

    @Test fun anUnreadableHistoryAfterTheWriteIsUnknownAndKept(): Unit = runBlocking {
        phone.store.fault = WriteFault.AFTER_COMMIT
        phone.store.duringWrite = { phone.store.unreadable = true }
        assertEquals(SxmicHistoryRunState.Unknown(id), phone.run())
        assertEquals(listOf(id), phone.keptFolders())
        assertTrue(phone.api.calls.none { "receipt" in it || "report" in it })
    }

    @Test fun aLostReceiptIsKeptAndTheRunSaysSo(): Unit = runBlocking {
        phone.api.onHistoryReceipt = { _, _ -> SxmicOutcome.Failed(SxmicFailure.Unreachable) }
        assertEquals(SxmicHistoryRunState.Added(id, 5, 2, told = false), phone.run())
        assertEquals(listOf(id), phone.keptFolders())
    }

    @Test fun aChunkOfAnEndedRequestEndsTheRun(): Unit = runBlocking {
        phone.api.onHistoryChunk = {
            SxmicOutcome.Failed(SxmicFailure.Server(SxmicErrorCode.REQUEST_CLOSED, 409, false))
        }
        phone.api.onRequest = { SxmicOutcome.Ok(phone.request(SxmicRequestState.FAILED)) }
        assertEquals(SxmicHistoryRunState.Closed(id), phone.run())
        assertEquals(0, phone.store.writes)
    }
}
