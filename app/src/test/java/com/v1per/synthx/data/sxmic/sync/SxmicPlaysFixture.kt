package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.sxmic.RequestParamsWire
import com.v1per.synthx.data.sxmic.SxmicBackoff
import com.v1per.synthx.data.sxmic.SxmicHistoryParams
import com.v1per.synthx.data.sxmic.SxmicHistoryRow
import com.v1per.synthx.data.sxmic.SxmicHistoryRows
import com.v1per.synthx.data.sxmic.SxmicJson
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicRequest
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import com.v1per.synthx.data.sxmic.SxmicRequestState
import com.v1per.synthx.data.sxmic.SxmicUndoParams
import com.v1per.synthx.data.sxmic.toHistoryParams
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.io.File

/**
 * A phone and a computer for deliveries of plays: the protocol's example with all three services (`history_services`
 * of test-vectors.json), a history in memory that holds the vector's plays, and the files under [directory], which a
 * [restart] of synthX keeps.
 */
internal class SxmicPlaysFixture(private val directory: File) {
    private val vectors = Json.parseToJsonElement(
        checkNotNull(javaClass.getResource("/sxmic/test-vectors.json")).readText(),
    ).jsonObject
    val example: JsonObject = vectors.getValue("history_services").jsonObject
    private val history = vectors.getValue("history").jsonObject
    val now = history.getValue("now_ms").jsonPrimitive.long
    val rows: List<SxmicHistoryRow> = rowsOf("rows")
    val params: SxmicHistoryParams = checkNotNull(
        SxmicJson.decodeFromJsonElement(RequestParamsWire.serializer(), example.getValue("params")).toHistoryParams(),
    )
    private val chunks = example.getValue("chunks").jsonArray.map { it.toString().toByteArray() }

    val api = FakeSyncApi().apply {
        onHistoryChunk = { SxmicOutcome.Ok(chunks[it]) }
        onRequest = { SxmicOutcome.Ok(request(state = SxmicRequestState.IN_PROGRESS)) }
    }
    val store = FakeHistoryStore(history.getValue("songs").jsonArray.map { it.jsonPrimitive.content }.toSet()).apply {
        rows = rowsOf("held").map { SxmicHistoryWrite.entity(it, "h_EarlierDeliv").copy(deliveryId = null) }
    }
    val files = SxmicKeptPlaysStore(directory)
    var results = newResults()

    private fun newResults() = SxmicPlayResults(files, store, Dispatchers.Unconfined) { api }

    /** synthX stopped and starts again: only what is on the storage is left. */
    fun restart() {
        results = newResults()
    }

    fun rowsOf(name: String): List<SxmicHistoryRow> =
        example.getValue(name).jsonArray.map { SxmicHistoryRows.parse(it.jsonObject) }

    fun request(state: SxmicRequestState = SxmicRequestState.ACCEPTED, history: SxmicHistoryParams? = params) =
        SxmicSyncFixtures.request(SxmicRequestKind.HISTORY, state).copy(history = history)

    fun undoRequest(id: String = UNDO_ID) =
        SxmicSyncFixtures.request(SxmicRequestKind.HISTORY_UNDO, SxmicRequestState.ACCEPTED, id = id)
            .copy(undo = SxmicUndoParams(params.deliveryId, rows = 5, createdAtSeconds = null, resultSongs = 2))

    /** As after the user pressed Accept and the computer took it. */
    suspend fun accept(request: SxmicRequest) {
        check(results.begin(request.id, SxmicSyncFixtures.DEVICE_ID))
        results.accepted(request)
    }

    fun receiver() = SxmicHistoryReceiver(
        api = api,
        store = store,
        results = results,
        io = Dispatchers.Unconfined,
        clock = { now },
        backoff = SxmicBackoff(maxAttempts = 2),
        sleep = {},
    )

    suspend fun run(request: SxmicRequest = request()): SxmicHistoryRunState {
        accept(request)
        return receiver().run(request)
    }

    /** What the history holds, without the row IDs. */
    fun table(): Set<String> = store.rows.map {
        "${it.songId} ${it.spotifyTrackUri} ${it.endedAt} ${it.msPlayed} ${it.deliveryId}"
    }.toSet().also { check(it.size == store.rows.size) { "a play is there twice" } }

    fun keptFolders(): List<String> = directory.listFiles().orEmpty().map { it.name }

    /** The delivery with [change] made to its rows, sealed again so that only the row checks can find it. */
    fun serve(rows: List<JsonObject>): SxmicHistoryParams {
        val parts = rows.chunked(params.chunkRows)
        api.onHistoryChunk = { index ->
            val sha = SxmicHistoryRows.sha256(parts[index])
            val body = Json.parseToJsonElement(chunks[0].decodeToString()).jsonObject +
                mapOf(
                    "index" to Json.parseToJsonElement("$index"),
                    "rows" to kotlinx.serialization.json.JsonArray(parts[index]),
                    "sha256" to Json.parseToJsonElement("\"$sha\""),
                )
            SxmicOutcome.Ok(JsonObject(body).toString().toByteArray())
        }
        return params.copy(
            plays = rows.size,
            chunks = parts.size,
            sha256 = SxmicHistoryRows.sha256(rows),
            services = null,
        )
    }

    companion object {
        const val UNDO_ID = "r_UndoUndoUnd0"
    }
}
