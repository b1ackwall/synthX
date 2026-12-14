package com.v1per.synthx.data.sxmic

import com.v1per.synthx.data.db.SongFileRow
import com.v1per.synthx.data.sxmic.sync.SxmicFileInfo
import com.v1per.synthx.data.sxmic.sync.SxmicManifest
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures
import com.v1per.synthx.ui.screens.sxmic.SxmicErrorText
import com.v1per.synthx.ui.testing.TestTimeouts
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Rule
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Reproduces the sync half of sXmic's test vectors (test resources sxmic/test-vectors.json): song IDs, vector
 * messages (and every rejection, in the spec's order), the manifest chunks, and every one of the 95 examples,
 * including each error code's.
 */
class SxmicSyncVectorsTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm()

    private val vectors: JsonObject = Json.parseToJsonElement(
        checkNotNull(javaClass.getResource("/sxmic/test-vectors.json")).readText(),
    ).jsonObject
    private val examples = vectors.getValue("examples").jsonArray.map { it.jsonObject }

    @Test fun everySongIdVectorMatchesWholeAndStreamed() {
        val cases = vectors.obj("song_id").getValue("vectors").jsonArray.map { it.jsonObject }
        assertEquals(11, cases.size)
        for (case in cases) {
            val name = case.str("name")
            val size = case.str("size").toInt()
            val bytes = case["generator"]?.jsonObject?.let { SxmicSyncFixtures.pattern(it.str("seed").toInt(), size) }
                ?: hex(case.str("hex"))
            assertEquals(size, bytes.size, name)
            assertEquals(case.str("content_sha256"), sha256(bytes), name)
            val expected = case.getValue("song_id").let { if (it is JsonNull) null else it.jsonPrimitive.content }
            assertEquals(expected, SxmicSongId.of(bytes), name)
            // Fed in uneven pieces, as an upload reads it.
            for (piece in listOf(1, 7, 4096, 65_535, 65_537)) {
                val builder = SxmicSongIdBuilder(size.toLong())
                var offset = 0
                while (offset < size) {
                    val n = minOf(piece, size - offset)
                    builder.update(bytes, offset, n)
                    offset += n
                }
                assertEquals(expected, builder.finish(), "$name in pieces of $piece")
            }
        }
    }

    @Test fun aWrongByteCountHasNoId() {
        val bytes = SxmicSyncFixtures.pattern(3, 1000)
        val builder = SxmicSongIdBuilder(1001).apply { update(bytes) }
        assertNull(builder.finish())
    }

    @Test fun theFloat32PayloadDecodesWithItsOwnModel() {
        val payload = payload("three_songs_float32")
        val decoded = payload.obj("decoded")
        val bytes = hex(payload.str("hex"))
        assertEquals(payload.str("length").toInt(), bytes.size)
        val result = SxmicVectorMessage.decode(bytes, exampleModel(decoded))
        val batch = assertIs<SxmicVectorMessage.Result.Accepted>(result).batch
        assertEquals(payload.str("checksum_sha256"), batch.checksumHex)
        assertEquals(decoded.getValue("ids").jsonArray.map { it.jsonPrimitive.content }, batch.ids)
        val rows = decoded.getValue("rows").jsonArray.map { row ->
            row.jsonArray.map { it.jsonPrimitive.content.toFloat() }
        }
        rows.forEachIndexed { index, row -> assertEquals(row, floats(batch.rows[index]), "row $index") }
        // The phone's own model is another one: the same payload is refused as a whole.
        assertEquals(SxmicVectorMessage.Rejection.WRONG_MODEL, rejection(bytes))
    }

    @Test fun theFloat64PayloadIsRefused() {
        val payload = payload("two_songs_float64")
        val bytes = hex(payload.str("hex"))
        assertEquals(
            SxmicVectorMessage.Rejection.BAD_ELEMENT_TYPE,
            rejection(bytes, exampleModel(payload.obj("decoded"))),
        )
    }

    /** One fault per mutated copy, and with two faults the earlier check in PROTOCOL.md 8's order wins. */
    @Test fun everyMutationIsRefusedInTheSpecsOrder() {
        val good = hex(payload("three_songs_float32").str("hex"))
        val model = exampleModel(payload("three_songs_float32").obj("decoded"))
        val header = assertNotNull(SxmicVectorMessage.readHeader(good))
        val ids = header.idsOffset
        val matrix = ids + 3 * 32
        fun refused(bytes: ByteArray) = rejection(bytes, model)

        assertEquals(SxmicVectorMessage.Rejection.TOO_SHORT, refused(good.copyOf(60)))
        assertEquals(SxmicVectorMessage.Rejection.BAD_MAGIC, refused(good.copyOf().also { it[0] = 'X'.code.toByte() }))
        assertEquals(SxmicVectorMessage.Rejection.BAD_FORMAT_VERSION, refused(resealed(good) { it[8] = 2 }))
        assertEquals(SxmicVectorMessage.Rejection.BAD_CHECKSUM, refused(good.copyOf().also { it[matrix] = 1 }))
        assertEquals(SxmicVectorMessage.Rejection.BAD_CHECKSUM, refused(good.copyOf(good.size - 1)))
        assertEquals(SxmicVectorMessage.Rejection.BAD_LENGTH, refused(resealed(good) { it[16] = 4 }))
        assertEquals(SxmicVectorMessage.Rejection.BAD_LENGTH, refused(resealed(good) { it[10] = 2 }))
        assertEquals(SxmicVectorMessage.Rejection.BAD_ELEMENT_TYPE, refused(resealed(good) { it[10] = 9 }))
        assertEquals(SxmicVectorMessage.Rejection.UNKNOWN_FLAGS, refused(resealed(good) { it[11] = 5 }))
        assertEquals(
            SxmicVectorMessage.Rejection.IDS_NOT_ASCENDING,
            refused(
                resealed(good) {
                    swap(it, ids, ids + 32)
                },
            ),
        )
        assertEquals(
            SxmicVectorMessage.Rejection.IDS_NOT_ASCENDING,
            refused(
                resealed(good) {
                    copy(it, ids, ids + 32)
                },
            ),
        )
        assertEquals(
            SxmicVectorMessage.Rejection.NOT_FINITE,
            refused(
                resealed(good) {
                    putFloat(it, matrix, Float.NaN)
                },
            ),
        )
        assertEquals(
            SxmicVectorMessage.Rejection.NOT_FINITE,
            refused(resealed(good) { putFloat(it, matrix + 44, Float.NEGATIVE_INFINITY) }),
        )
        assertEquals(SxmicVectorMessage.Rejection.WRONG_MODEL, refused(resealed(good) { it[11] = 3 }))

        // Two faults: the earlier check decides.
        assertEquals(
            SxmicVectorMessage.Rejection.BAD_CHECKSUM,
            refused(good.copyOf().also { it[10] = 9 }),
            "an unsealed change is a checksum failure before anything else",
        )
        assertEquals(
            SxmicVectorMessage.Rejection.IDS_NOT_ASCENDING,
            refused(
                resealed(good) {
                    swap(it, ids, ids + 32)
                    putFloat(it, matrix, Float.NaN)
                },
            ),
        )
        assertEquals(
            SxmicVectorMessage.Rejection.UNKNOWN_FLAGS,
            refused(
                resealed(good) {
                    it[11] = 4
                    swap(it, ids, ids + 32)
                },
            ),
        )
        // A model string running past the body is a length failure, not an exception.
        assertEquals(SxmicVectorMessage.Rejection.BAD_LENGTH, refused(resealed(good) { it[20] = 0xFF.toByte() }))
        assertEquals(
            SxmicVectorMessage.Rejection.BAD_LENGTH,
            refused(
                resealed(good) {
                    it[20] = 0
                    it[21] = 0
                },
            ),
        )
    }

    @Test fun theRealSizedMessageDecodesToTheExactRows() {
        val message = vectors.obj("vector_message")
        val bytes = hex(message.str("message_hex"))
        assertEquals(message.str("length").toInt(), bytes.size)
        val batch = assertIs<SxmicVectorMessage.Result.Accepted>(SxmicVectorMessage.decode(bytes)).batch
        assertEquals(message.str("checksum"), batch.checksumHex)
        assertEquals(listOf(message.str("song_id")), batch.ids)
        assertEquals(SxmicVectorMessage.VECTOR_VERSION, batch.version)
        assertContentEquals(hex(message.str("float32_hex")), batch.rows.single())
        assertEquals(SxmicVectorMessage.ROW_BYTES, batch.rows.single().size)
        // The PC's float64 to float32 conversion is IEEE round-to-nearest-even, which Kotlin's toFloat() is.
        val pooled = ByteBuffer.wrap(hex(message.str("pooled_float64_hex"))).order(ByteOrder.LITTLE_ENDIAN)
        val converted = ByteBuffer.allocate(SxmicVectorMessage.ROW_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        repeat(SxmicVectorMessage.DIM) { converted.putFloat(pooled.getDouble().toFloat()) }
        assertContentEquals(converted.array(), batch.rows.single())
        assertTrue(bytes.size <= SxmicVectorMessage.MAX_MESSAGE_BYTES)
    }

    @Test fun theManifestChunksAreTheVectorsByteForByte() {
        val manifest = vectors.obj("manifest")
        val entries =
            decode(
                manifest.getValue("entries"),
                kotlinx.serialization.builtins.ListSerializer(ManifestEntryWire.serializer()),
            )
        val chunks = SxmicManifest.chunks(entries, manifest.str("chunk_entries").toInt())
        val expected = manifest.getValue("chunks").jsonArray
        assertEquals(expected.size, chunks.size)
        chunks.forEachIndexed { index, chunk ->
            assertEquals(
                expected[index],
                SxmicJson.encodeToJsonElement(ManifestChunkWire.serializer(), chunk),
                "chunk $index",
            )
        }
    }

    @Test fun theManifestIsBuiltFromTheLibraryAsTheSpecSays() {
        val ids = vectors.obj("manifest").getValue("entries").jsonArray.map { it.jsonObject.str("id") }
        val rows = ids.map { SongFileRow(it, "content://$it") } + listOf(
            SongFileRow(ids[0], "content://copy"),
            SongFileRow("not-an-id", "content://bad"),
            SongFileRow("a".repeat(64), "content://empty"),
            SongFileRow("b".repeat(64), "content://huge"),
            SongFileRow("c".repeat(64), "content://gone"),
            SongFileRow("d".repeat(64), "content://noext"),
            SongFileRow("e".repeat(64), "content://maxsize"),
        )
        val info = ids.associate { "content://$it" to SxmicFileInfo(1000, "Song.FLAC") } + mapOf(
            "content://copy" to SxmicFileInfo(1000, "copy.flac"),
            "content://bad" to SxmicFileInfo(1000, "bad.flac"),
            "content://empty" to SxmicFileInfo(0, "empty.mp3"),
            "content://huge" to SxmicFileInfo(SxmicSyncLimits.MAX_SONG_BYTES + 1, "huge.wav"),
            "content://noext" to SxmicFileInfo(10, "README"),
            "content://maxsize" to SxmicFileInfo(SxmicSyncLimits.MAX_SONG_BYTES, "big.wav"),
        )
        val entries = SxmicManifest.entries(rows, info::get, mapOf(ids[0] to SxmicVectorMessage.VECTOR_VERSION))
        assertEquals((ids + "e".repeat(64)).sorted(), entries.map { it.id }, "one entry per ID, ascending")
        assertTrue(entries.all { it.ext == "flac" || it.ext == "wav" })
        assertEquals(SxmicVectorMessage.VECTOR_VERSION, entries.first { it.id == ids[0] }.vector)
        assertEquals(SxmicSyncLimits.MAX_SONG_BYTES, entries.first { it.id == "e".repeat(64) }.size)
        assertNull(SxmicManifest.extensionOf("song.toolongext"))
        assertNull(SxmicManifest.extensionOf("song."))
        assertEquals("m4a", SxmicManifest.extensionOf("a.b.M4A"))
    }

    /** Thousands of synthetic songs: one read, a few cheap passes, chunks of 100 with consistent totals. */
    @Test fun aLargeLibraryChunksCleanly() {
        val rows = List(12_345) { i -> SongFileRow(sha256(i.toString().toByteArray()), "content://$i") }
        val entries = SxmicManifest.entries(rows, { SxmicFileInfo(4_000_000, "x.flac") }, emptyMap())
        val chunks = SxmicManifest.chunks(entries, 100)
        assertEquals(124, chunks.size)
        assertTrue(chunks.all { it.totalChunks == 124 && it.totalEntries == 12_345 && it.entries.size in 1..100 })
        assertEquals(entries, chunks.flatMap { it.entries })
        assertEquals(entries.map { it.id }.sorted(), entries.map { it.id })
        assertEquals(1, SxmicManifest.chunks(entries.take(1), 500).size, "chunks never exceed 100 entries")
        assertEquals(100, SxmicManifest.chunks(entries, 500).first().entries.size)
    }

    @Test fun reconciliationRoundsFollowTheVector() {
        val reconciliation = vectors.obj("reconciliation")
        fun list(key: String) = reconciliation.getValue(key).jsonArray.map { it.jsonPrimitive.content }
        val delivered = list("delivered").toSet()
        assertEquals(list("round_1_missing"), (delivered - list("round_1_held").toSet()).sorted())
        assertEquals(list("round_2_missing"), (delivered - list("round_2_held").toSet()).sorted())
        val held = List(450) { "%064x".format(it) }
        val chunks = held.chunked(SxmicSyncLimits.RECONCILE_CHUNK_IDS)
        assertEquals(listOf(200, 200, 50), chunks.map { it.size })
        val body = SxmicJson.encodeToString(
            ReconcileChunkBody.serializer(),
            ReconcileChunkBody(1, 1, list("round_1_held")),
        )
        assertEquals(example("reconcile_chunk").obj("request").str("body_text"), body)
    }

    @Test fun all103ExamplesAreRead() {
        assertEquals(103, examples.size)
        val read = mutableListOf<String>()
        for (example in examples) {
            val name = example.str("name")
            val response = example.obj("response")
            val body = response["body"]
            when {
                name.startsWith("error_") || (body is JsonObject && "error" in body) -> {
                    val envelope = decode(assertNotNull(body), ErrorEnvelope.serializer())
                    assertNotEquals(SxmicErrorCode.UNKNOWN, SxmicErrorCode.fromWire(envelope.error.code), name)
                }

                name.startsWith("ping") -> decode(assertNotNull(body), PingResponse.serializer()).requests.forEach {
                    assertNotEquals(SxmicRequestKind.UNKNOWN, it.toDomain().kind, name)
                }

                name.startsWith(
                    "request_",
                ) -> assertTrue(
                    decode(assertNotNull(body), RequestWire.serializer()).toDomain().state.wire.isNotEmpty(),
                )

                name == "job" || name == "job_upload" -> decode(assertNotNull(body), JobWire.serializer()).toDomain()

                name.startsWith("manifest_chunk") -> decode(assertNotNull(body), ManifestChunkAnswer.serializer())

                name == "manifest_complete" -> decode(assertNotNull(body), ManifestCompleteAnswer.serializer())

                name.startsWith("songs_chunk") -> decode(assertNotNull(body), SongsChunkAnswer.serializer())

                name == "songs_complete" -> decode(assertNotNull(body), SongsCompleteAnswer.serializer())

                name.startsWith("songs_cover") -> decode(assertNotNull(body), SongsCoverAnswer.serializer())

                name.startsWith("songs_") -> assertTrue(
                    decode(assertNotNull(body), RequestWire.serializer()).toDomain().state.wire.isNotEmpty(),
                    name,
                )

                name == "upload" || name.startsWith("upload_") -> decode(assertNotNull(body), UploadAnswer.serializer())

                name == "vectors_pull" -> assertIs<SxmicVectorMessage.Result.Accepted>(
                    SxmicVectorMessage.decode(hex(response.str("body_hex"))),
                )

                name == "vectors_ack" -> decode(assertNotNull(body), AckAnswer.serializer())

                name == "reconcile_chunk" -> decode(assertNotNull(body), ReconcileChunkAnswer.serializer())

                name.startsWith(
                    "reconcile_complete",
                ) -> decode(assertNotNull(body), ReconcileCompleteAnswer.serializer())

                else -> Unit
            }
            read += name
            // Every request body the phone sends parses as the phone's own wire class encodes it.
            example["request"]?.let { request ->
                if (request is JsonObject) {
                    request["body_text"]?.let {
                        Json.parseToJsonElement(it.jsonPrimitive.content)
                    }
                }
            }
        }
        assertEquals(103, read.size)
    }

    @Test fun everyErrorExampleMapsToItsCodeAndAFixedMessage() {
        val errors = examples.filter { it.str("name").startsWith("error_") }
        assertEquals(
            SxmicErrorCode.entries.filter { it != SxmicErrorCode.UNKNOWN }.map { "error_${it.wire}" }.toSet(),
            errors.map { it.str("name") }.toSet(),
            "one example per code of section 9",
        )
        for (example in errors) {
            val response = example.obj("response")
            val envelope = decode(response.getValue("body"), ErrorEnvelope.serializer())
            val code = SxmicErrorCode.fromWire(envelope.error.code)
            assertEquals(example.str("name").removePrefix("error_"), code.wire)
            val failure = SxmicFailure.Server(code, response.str("status").toInt(), envelope.error.retryable)
            assertNotEquals(0, SxmicErrorText.forFailure(failure))
        }
        val missing =
            decode(example("manifest_complete_missing").obj("response").getValue("body"), ErrorEnvelope.serializer())
        assertEquals(listOf(1), missing.error.missingChunks)
    }

    @Test fun thePhonesRequestBodiesAreTheExamplesByteForByte() {
        fun body(name: String) = example(name).obj("request").str("body_text")
        val chunk = decode(Json.parseToJsonElement(body("manifest_chunk")), ManifestChunkWire.serializer())
        assertEquals(body("manifest_chunk"), SxmicJson.encodeToString(ManifestChunkWire.serializer(), chunk))
        assertEquals(body("request_pause"), json(PauseBody.serializer(), PauseBody(SxmicPauseReason.FGS_TIMEOUT.wire)))
        assertEquals(
            body("request_report"),
            json(ReportBody.serializer(), ReportBody(SxmicProblem.PHONE_STORAGE_FULL.wire)),
        )
        assertEquals(body("upload_skip"), json(SkipSongBody.serializer(), SkipSongBody(SxmicSkipReason.MISSING.wire)))
        assertEquals(body("reconcile_complete_gap"), json(RoundBody.serializer(), RoundBody(1)))
        val ack = example("vectors_ack")
        val stored = listOf(vectors.obj("vector_message").str("song_id"))
        assertEquals(
            ack.obj("request").str("body_text"),
            json(AckBody.serializer(), AckBody(vectors.obj("vector_message").str("checksum"), stored)),
        )
        val large = SxmicSyncFixtures.pattern(8, 300_000)
        assertEquals(body("upload_complete"), json(CompleteSongBody.serializer(), CompleteSongBody(sha256(large))))
    }

    private fun <T> json(serializer: KSerializer<T>, value: T) = SxmicJson.encodeToString(serializer, value)

    private fun <T> decode(element: JsonElement, serializer: KSerializer<T>): T =
        SxmicJson.decodeFromJsonElement(serializer, element)

    private fun rejection(bytes: ByteArray, model: SxmicVectorMessage.Expected = SxmicVectorMessage.Expected()) =
        assertIs<SxmicVectorMessage.Result.Rejected>(SxmicVectorMessage.decode(bytes, model)).reason

    private fun exampleModel(decoded: JsonObject) = SxmicVectorMessage.Expected(
        modelId = decoded.str("model_id"),
        modelRevision = decoded.str("model_revision"),
        method = decoded.str("method"),
        dim = decoded.str("dim").toInt(),
    )

    /** A copy changed by [change] with its checksum made right again, so later checks are reached. */
    private fun resealed(bytes: ByteArray, change: (ByteArray) -> Unit): ByteArray {
        val copy = bytes.copyOf()
        change(copy)
        val digest = MessageDigest.getInstance("SHA-256").apply { update(copy, 0, copy.size - 32) }.digest()
        digest.copyInto(copy, copy.size - 32)
        return copy
    }

    private fun swap(bytes: ByteArray, a: Int, b: Int) {
        val first = bytes.copyOfRange(a, a + 32)
        bytes.copyInto(bytes, a, b, b + 32)
        first.copyInto(bytes, b)
    }

    private fun copy(bytes: ByteArray, from: Int, to: Int) {
        bytes.copyInto(bytes, to, from, from + 32)
    }

    private fun putFloat(bytes: ByteArray, offset: Int, value: Float) {
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putFloat(offset, value)
    }

    private fun floats(row: ByteArray): List<Float> {
        val buffer = ByteBuffer.wrap(row).order(ByteOrder.LITTLE_ENDIAN)
        return List(row.size / 4) { buffer.getFloat() }
    }

    private fun payload(name: String) =
        vectors.getValue("vector_payloads").jsonArray.map { it.jsonObject }.single { it.str("name") == name }

    private fun example(name: String) = examples.single { it.str("name") == name }

    private fun hex(text: String) = ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
        "%02x".format(it)
    }

    private fun JsonObject.obj(key: String): JsonObject = getValue(key).jsonObject

    private fun JsonObject.str(key: String): String = getValue(key).jsonPrimitive.content
}
