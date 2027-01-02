package com.v1per.synthx.data.sxmic

import com.v1per.synthx.playback.ListenReason
import com.v1per.synthx.ui.testing.TestTimeouts
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Rule

/**
 * Delivered plays against test-vectors.json's `history` section (PROTOCOL.md 7.16 and 7.17): the canonical lines and
 * the set's SHA-256, each chunk byte for byte and its own checks, every row check with the field it fails on, the
 * receipts, and the parameters of the example requests.
 */
class SxmicHistoryVectorsTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm()

    private val vectors = Json.parseToJsonElement(
        checkNotNull(javaClass.getResource("/sxmic/test-vectors.json")).readText(),
    ).jsonObject
    private val history = vectors.getValue("history").jsonObject
    private val examples = vectors.getValue("examples").jsonArray.map { it.jsonObject }
        .associateBy { it.getValue("name").jsonPrimitive.content }
    private val rows = history.getValue("rows").jsonArray.map { it.jsonObject }
    private val params = history.getValue("params").jsonObject

    private fun example(name: String) = examples.getValue(name)

    @Test fun theRowFieldsAndReasonsAreTheSpecsAndSynthXs() {
        assertEquals(history.getValue("row_fields").jsonArray.map { it.jsonPrimitive.content }, SxmicHistoryRows.FIELDS)
        val reasons = history.getValue("reasons").jsonArray.map { it.jsonPrimitive.content }.toSet()
        assertEquals(reasons, SxmicHistoryRows.REASONS)
        assertEquals(ListenReason.entries.map { it.storedValue }.toSet(), SxmicHistoryRows.REASONS)
    }

    @Test fun theSetsHashIsTheVectors() {
        assertEquals(history.getValue("sha256").jsonPrimitive.content, SxmicHistoryRows.sha256(rows))
        assertEquals(params.getValue("sha256").jsonPrimitive.content, SxmicHistoryRows.sha256(rows))
        // Field order in the received object does not matter: the line follows the table.
        val reordered = rows.map { row -> JsonObject(row.entries.reversed().associate { it.key to it.value }) }
        assertEquals(SxmicHistoryRows.sha256(rows), SxmicHistoryRows.sha256(reordered))
    }

    @Test fun theExampleChunksPassTheirChecksAndHoldTheSet() {
        val chunkRows = params.getValue("chunk_rows").jsonPrimitive.content.toInt()
        val received = (0 until params.getValue("chunks").jsonPrimitive.content.toInt()).flatMap { index ->
            val body = example("history_chunk_$index").getValue("response").jsonObject
                .getValue("body_text").jsonPrimitive.content
            assertEquals(history.getValue("chunks").jsonArray[index], Json.parseToJsonElement(body))
            assertNotNull(SxmicHistoryRows.chunkRows(Json.parseToJsonElement(body).jsonObject, index, chunkRows))
        }
        assertEquals(rows, received)
    }

    @Test fun aChunkFailsItsChecksWhenAnythingIsOff() {
        val chunk = history.getValue("chunks").jsonArray[0].jsonObject
        val chunkRows = params.getValue("chunk_rows").jsonPrimitive.content.toInt()
        assertNotNull(SxmicHistoryRows.chunkRows(chunk, 0, chunkRows))
        assertNull(SxmicHistoryRows.chunkRows(chunk, 1, chunkRows), "another index")
        assertNull(SxmicHistoryRows.chunkRows(chunk, 0, 1), "more rows than chunk_rows")
        val first = chunk.getValue("rows").jsonArray[0].jsonObject
        val changed =
            JsonObject(first + ("ms_played" to JsonPrimitive(first.getValue("ms_played").jsonPrimitive.long + 1)))
        val tampered = JsonObject(
            chunk +
                (
                    "rows" to
                        kotlinx.serialization.json.JsonArray(listOf(changed) + chunk.getValue("rows").jsonArray.drop(1))
                    ),
        )
        assertNull(SxmicHistoryRows.chunkRows(tampered, 0, chunkRows), "a row changed after the hash")
    }

    @Test fun everyRowCheckFailsOnItsField() {
        val songs = history.getValue("songs").jsonArray.map { it.jsonPrimitive.content }.toSet()
        val now = history.getValue("now_ms").jsonPrimitive.long
        val checks = history.getValue("checks").jsonArray.map { it.jsonObject }
        assertEquals(21, checks.size)
        for (check in checks) {
            val expected = (check.getValue("problem") as? JsonPrimitive)?.takeIf { it.isString }?.content
            val row = check.getValue("row").jsonObject
            assertEquals(
                expected,
                SxmicHistoryRows.problem(row, songs, now),
                check.getValue("note").jsonPrimitive.content,
            )
        }
        for (row in rows) assertNull(SxmicHistoryRows.problem(row, songs, now))
    }

    @Test fun aCheckedRowParsesToItsValues() {
        val row = SxmicHistoryRows.parse(rows.first())
        assertEquals(rows.first().getValue("song_id").jsonPrimitive.content, row.songId)
        assertEquals(rows.first().getValue("ended_at").jsonPrimitive.long, row.endedAt)
        assertEquals(rows.first().getValue("spotify_track_uri").jsonPrimitive.content, row.spotifyTrackUri)
    }

    @Test fun theReceiptsAddUpAsTheVectorsSay() {
        for (receipt in history.getValue("receipts").jsonArray.map { it.jsonObject }) {
            fun int(name: String) = receipt.getValue(name).jsonPrimitive.content.toInt()
            assertEquals(
                receipt.getValue("accepted").jsonPrimitive.content.toBoolean(),
                SxmicHistoryRows.receiptAddsUp(int("plays"), int("added"), int("present")),
                "$receipt",
            )
        }
        // A negative count never adds up, even when the sum does.
        assertEquals(false, SxmicHistoryRows.receiptAddsUp(6, -1, 7))
        assertEquals(false, SxmicHistoryRows.receiptAddsUp(6, 7, -1))
    }

    @Test fun theExampleRequestsCarryTheirParameters() {
        val accepted = SxmicJson.decodeFromJsonElement(
            RequestWire.serializer(),
            example("history_accept").getValue("response").jsonObject.getValue("body"),
        ).toDomain()
        assertEquals(SxmicRequestKind.HISTORY, accepted.kind)
        assertEquals(
            SxmicHistoryParams(
                deliveryId = params.getValue("delivery_id").jsonPrimitive.content,
                plays = 6,
                songs = 3,
                chunks = 2,
                chunkRows = 4,
                maxChunkBytes = 855,
                sha256 = params.getValue("sha256").jsonPrimitive.content,
            ),
            accepted.history,
        )
        val undo = SxmicJson.decodeFromJsonElement(
            PingResponse.serializer(),
            example("ping_with_history_undo").getValue("response").jsonObject.getValue("body"),
        ).requests.single().toDomain()
        assertEquals(SxmicRequestKind.HISTORY_UNDO, undo.kind)
        assertEquals(SxmicUndoParams(params.getValue("delivery_id").jsonPrimitive.content, 6, 1_767_229_200), undo.undo)
    }

    private val services = vectors.getValue("history_services").jsonObject

    /** All three services: the digest, the parameters with the numbers per service, and the row checks of their keys. */
    @Test fun theThreeServicesAreTheVectors() {
        val all = services.getValue("rows").jsonArray.map { it.jsonObject }
        val digest = SxmicHistoryDigest().apply { all.forEach(::add) }
        assertEquals(services.getValue("sha256").jsonPrimitive.content, digest.hex())
        assertEquals(
            listOf("spotify", "tidal", "spotify", "apple_music", "tidal", "apple_music", "apple_music").sorted(),
            all.map { SxmicHistoryRows.parse(it).service.wire }.sorted(),
        )
        val asked = SxmicJson.decodeFromJsonElement(RequestParamsWire.serializer(), services.getValue("params"))
            .toHistoryParams()
        assertEquals(mapOf("spotify" to 2, "apple_music" to 3, "tidal" to 2), asked?.services)
        assertEquals(2, asked?.resultSongs)

        val songs = history.getValue("songs").jsonArray.map { it.jsonPrimitive.content }.toSet()
        val now = history.getValue("now_ms").jsonPrimitive.long
        val checks = services.getValue("checks").jsonArray.map { it.jsonObject }
        assertEquals(15, checks.size)
        for (check in checks) {
            val expected = (check.getValue("problem") as? JsonPrimitive)?.takeIf { it.isString }?.content
            val note = check.getValue("note").jsonPrimitive.content
            assertEquals(expected, SxmicHistoryRows.problem(check.getValue("row").jsonObject, songs, now), note)
        }
    }

    /** The three key formats and nothing else. */
    @Test fun onlyTheThreeKeyFormatsAreKeys() {
        val uri = "spotify:track:InventedTrackNumber001"
        val good = listOf(
            uri to null,
            "apple:1700000000000" to 1_700_000_000_000,
            "tidal:1700000000000" to 1_700_000_000_001,
        )
        for ((key, end) in good) assertEquals(true, SxmicPlayKeys.isValid(key, end ?: 1_700_000_000_000), key)
        for (bad in listOf(
            "", "spotify:track:short", "$uri ", "spotify:episode:InventedTrackNumber001", "apple:", "apple:-5",
            "apple:01700000000000", "apple:1700000000000.0", "Apple:1700000000000", "apple_music:1700000000000",
            "tidal:1700000000000\n", "tidal: 1700000000000", "deezer:1700000000000", "apple:1700000000002",
        )) {
            assertEquals(false, SxmicPlayKeys.isValid(bad, 1_700_000_000_001), "'$bad'")
        }
    }

    @Test fun badParametersAreNoParameters() {
        val good = RequestParamsWire(
            deliveryId = "h_Dv5nR1sKp8Wy",
            plays = 6,
            songs = 3,
            chunks = 2,
            chunkRows = 4,
            maxChunkBytes = 855,
            sha256 = "0".repeat(64),
        )
        assertNotNull(good.toHistoryParams())
        for (bad in listOf(
            good.copy(deliveryId = "r_Dv5nR1sKp8Wy"),
            good.copy(deliveryId = "h_Dv5nR1sKp8W"),
            good.copy(plays = 0),
            good.copy(chunks = 7),
            good.copy(chunkRows = 501),
            good.copy(maxChunkBytes = 131_073),
            good.copy(sha256 = "0".repeat(63)),
            good.copy(songs = 7),
        )) {
            assertNull(bad.toHistoryParams(), "$bad")
        }
        assertNull(good.copy(deliveryId = null).toUndoParams())
    }
}
