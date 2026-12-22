package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicHistoryParams
import com.v1per.synthx.data.sxmic.LibraryChangeWire
import com.v1per.synthx.data.sxmic.LibraryFingerprintWire
import com.v1per.synthx.data.sxmic.SxmicHistoryReceipt
import com.v1per.synthx.data.sxmic.SxmicHistoryRow
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicProblem
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import com.v1per.synthx.data.sxmic.SxmicRequestState
import com.v1per.synthx.data.sxmic.SxmicUndoParams
import com.v1per.synthx.ui.testing.TestTimeouts
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Rule

/**
 * [SxmicHistoryReceiver] against a fake PC that answers the protocol's example chunks byte for byte, and a fake
 * database: a good delivery is written once and its receipt sent; a bad chunk, a bad row or a row of a song the phone
 * does not hold is reported `history_invalid` with nothing written; a failed write is reported
 * `history_write_failed`; an undo deletes its delivery and sends its receipt. The staging is empty afterwards.
 */
class SxmicHistoryReceiverTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm()

    private val vectors = Json.parseToJsonElement(
        checkNotNull(javaClass.getResource("/sxmic/test-vectors.json")).readText(),
    ).jsonObject
    private val history = vectors.getValue("history").jsonObject
    private val chunkBodies = vectors.getValue("examples").jsonArray.map { it.jsonObject }
        .filter { it.getValue("name").jsonPrimitive.content.startsWith("history_chunk_") }
        .mapNotNull { it.getValue("response").jsonObject["body_text"]?.jsonPrimitive?.content }
    private val params = history.getValue("params").jsonObject.let { p ->
        fun int(name: String) = p.getValue(name).jsonPrimitive.content.toInt()
        SxmicHistoryParams(
            deliveryId = p.getValue("delivery_id").jsonPrimitive.content,
            plays = int("plays"),
            songs = int("songs"),
            chunks = int("chunks"),
            chunkRows = int("chunk_rows"),
            maxChunkBytes = int("max_chunk_bytes"),
            sha256 = p.getValue("sha256").jsonPrimitive.content,
        )
    }
    private val dir: File = Files.createTempDirectory("sxmic-history-test").toFile()
    private val api = FakeSyncApi().apply { onHistoryChunk = { SxmicOutcome.Ok(chunkBodies[it].toByteArray()) } }
    private val store = FakeHistoryStore(history.getValue("songs").jsonArray.map { it.jsonPrimitive.content }.toSet())

    @AfterTest fun tearDown() {
        dir.deleteRecursively()
    }

    private class FakeHistoryStore(var songs: Set<String>) : SxmicHistoryStore {
        val written = mutableListOf<Pair<String, List<SxmicHistoryRow>>>()
        val undone = mutableListOf<String>()
        var failWrite = false
        var change: LibraryChangeWire? = LibraryChangeWire(
            LibraryFingerprintWire(1, "a".repeat(64)),
            LibraryFingerprintWire(1, "b".repeat(64)),
        )

        override suspend fun songIds() = songs

        override suspend fun write(
            deliveryId: String,
            rows: List<SxmicHistoryRow>,
        ): SxmicLibraryWritten<SxmicHistoryReceipt> {
            if (failWrite) error("disk full")
            written += deliveryId to rows
            return SxmicLibraryWritten(SxmicHistoryReceipt(rows.size - 1, 1), change)
        }

        override suspend fun undo(deliveryId: String): SxmicLibraryWritten<Int> {
            undone += deliveryId
            return SxmicLibraryWritten(4, change)
        }
    }

    private fun receiver() = SxmicHistoryReceiver(
        api = api,
        store = store,
        staging = SxmicHistoryStaging(dir),
        io = Dispatchers.Unconfined,
        clock = { history.getValue("now_ms").jsonPrimitive.long },
        sleep = {},
    )

    private fun request(history: SxmicHistoryParams? = params) = SxmicSyncFixtures.request(
        SxmicRequestKind.HISTORY,
        SxmicRequestState.ACCEPTED,
    ).copy(history = history)

    private fun run(request: com.v1per.synthx.data.sxmic.SxmicRequest = request()) =
        runBlocking { receiver().run(request) }

    private fun stagingIsEmpty() = assertTrue(dir.listFiles().orEmpty().isEmpty(), "staging left behind")

    @Test fun aGoodDeliveryIsWrittenOnceAndItsReceiptSent() {
        val id = SxmicSyncFixtures.REQUEST_ID
        assertEquals(SxmicHistoryRunState.Added(id, 5, 1), run())
        val (deliveryId, rows) = store.written.single()
        assertEquals(params.deliveryId, deliveryId)
        assertEquals(history.getValue("rows").jsonArray.size, rows.size)
        assertEquals(listOf("history chunk 0", "history chunk 1", "history receipt 5 1"), api.calls)
        assertEquals(listOf(store.change), api.changes)
        stagingIsEmpty()
    }

    @Test fun aCorruptChunkIsReportedInvalidAndNothingIsWritten() {
        api.onHistoryChunk = { SxmicOutcome.Ok(chunkBodies[it].replace("215000", "215001").toByteArray()) }
        assertEquals(
            SxmicHistoryRunState.Failed(SxmicSyncFixtures.REQUEST_ID, null, SxmicProblem.HISTORY_INVALID),
            run(),
        )
        assertEquals(emptyList(), store.written)
        assertTrue("report ${SxmicSyncFixtures.REQUEST_ID} history_invalid" in api.calls, "${api.calls}")
        stagingIsEmpty()
    }

    @Test fun aChunkOverTheLimitOrNotJsonIsInvalid() {
        api.onHistoryChunk = { SxmicOutcome.Ok("not json".toByteArray()) }
        assertEquals(SxmicProblem.HISTORY_INVALID, (run() as SxmicHistoryRunState.Failed).reported)
        api.onHistoryChunk = { SxmicOutcome.Ok(chunkBodies[it].toByteArray()) }
        assertEquals(
            SxmicProblem.HISTORY_INVALID,
            (run(request(params.copy(maxChunkBytes = 100))) as SxmicHistoryRunState.Failed).reported,
        )
        assertEquals(emptyList(), store.written)
    }

    @Test fun aSetThatDoesNotAddUpIsInvalid() {
        for (bad in listOf(params.copy(plays = params.plays + 1), params.copy(sha256 = "0".repeat(64)))) {
            api.calls.clear()
            assertEquals(SxmicProblem.HISTORY_INVALID, (run(request(bad)) as SxmicHistoryRunState.Failed).reported)
        }
        assertEquals(emptyList(), store.written)
    }

    @Test fun aRowOfASongThePhoneDoesNotHoldIsInvalid() {
        store.songs = store.songs.drop(1).toSet()
        assertEquals(SxmicProblem.HISTORY_INVALID, (run() as SxmicHistoryRunState.Failed).reported)
        assertEquals(emptyList(), store.written)
        stagingIsEmpty()
    }

    @Test fun aFailedWriteIsReportedAndNoReceiptSent() {
        store.failWrite = true
        assertEquals(SxmicProblem.HISTORY_WRITE_FAILED, (run() as SxmicHistoryRunState.Failed).reported)
        assertTrue(api.calls.none { it.startsWith("history receipt") }, "${api.calls}")
        stagingIsEmpty()
    }

    @Test fun missingParametersAreInvalid() {
        assertEquals(
            SxmicProblem.HISTORY_INVALID,
            (run(request(history = null)) as SxmicHistoryRunState.Failed).reported,
        )
        assertTrue(api.calls.none { it.startsWith("history chunk") })
    }

    @Test fun aClosedRequestEndsTheRun() {
        api.onHistoryChunk = {
            SxmicOutcome.Failed(
                SxmicFailure.Server(com.v1per.synthx.data.sxmic.SxmicErrorCode.REQUEST_CLOSED, 409, false),
            )
        }
        assertEquals(SxmicHistoryRunState.Closed(SxmicSyncFixtures.REQUEST_ID), run())
        assertEquals(emptyList(), store.written)
    }

    @Test fun anUndoDeletesItsDeliveryAndSendsItsReceipt() {
        val undo = SxmicSyncFixtures.request(SxmicRequestKind.HISTORY_UNDO, SxmicRequestState.ACCEPTED)
            .copy(undo = SxmicUndoParams(params.deliveryId, 6, null))
        assertEquals(SxmicHistoryRunState.Removed(SxmicSyncFixtures.REQUEST_ID, 4), run(undo))
        assertEquals(listOf(params.deliveryId), store.undone)
        assertEquals(listOf("history undo receipt 4"), api.calls)
        assertEquals(listOf(store.change), api.changes)
    }
}
