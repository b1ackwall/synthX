package com.v1per.synthx.data.sxmic

import com.v1per.synthx.data.sxmic.sync.SxmicStoredCovers
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures
import com.v1per.synthx.ui.testing.TestTimeouts
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The covers of the library information (PROTOCOL.md 7.5, "Covers") against sXmic's test vectors: the cover ID is
 * the SHA-256 of the bytes, the phone's JPEG check is the PC's, the phone's rule for its stored art, and each cover
 * example goes over the wire exactly as the vectors show it (path, `image/jpeg`, `Content-Length`, the bytes), its
 * answers and errors read back.
 */
class SxmicCoverVectorsTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm(seconds = 120)

    private val vectors: JsonObject = Json.parseToJsonElement(
        checkNotNull(javaClass.getResource("/sxmic/test-vectors.json")).readText(),
    ).jsonObject
    private val section = vectors.getValue("covers").jsonObject
    private val examples = vectors.getValue("examples").jsonArray.map { it.jsonObject }.associateBy { it.str("name") }

    @Test fun eachCoverIdIsTheSha256OfItsBytesAndPassesTheJpegCheck() {
        val covers = section.getValue("covers").jsonArray.map { it.jsonObject }
        assertEquals(2, covers.size)
        for (cover in covers) {
            val bytes = hex(cover.str("jpeg_hex"))
            assertEquals(cover.str("bytes").toInt(), bytes.size)
            assertEquals(cover.str("sha256"), SxmicStoredCovers.sha256Hex(bytes))
            assertEquals(cover.str("cover_id"), SxmicStoredCovers.sha256Hex(bytes))
            assertTrue(SxmicStoredCovers.isJpeg(bytes), cover.str("name"))
        }
        assertEquals(section.str("min_bytes").toInt(), SxmicStoredCovers.MIN_COVER_BYTES)
    }

    @Test fun invalidCoversFailThePhonesCheckToo() {
        val invalid = section.getValue("invalid").jsonArray.map { it.jsonObject }
        assertEquals(listOf("too_short", "not_jpeg_start", "no_jpeg_end"), invalid.map { it.str("name") })
        for (case in invalid) assertFalse(SxmicStoredCovers.isJpeg(hex(case.str("hex"))), case.str("name"))
    }

    @Test fun eachChunksCoversAreTheCoverIdsNoEarlierChunkNamed() {
        val metadata = vectors.getValue("metadata").jsonObject
        val seen = mutableSetOf<String>()
        val perChunk = metadata.getValue("chunks").jsonArray.map { chunk ->
            decode(chunk, MetadataChunkWire.serializer()).entries
                .mapNotNull { it["cover_id"]?.jsonPrimitive?.contentOrNull }
                .filter(seen::add)
        }
        val expected = metadata.getValue("chunk_covers").jsonArray.map { list ->
            list.jsonArray.map { it.jsonPrimitive.content }
        }
        assertEquals(expected, perChunk)
    }

    /** The phone's rule for its stored art: as it is, or null when over the limit or failing the PC's check. */
    @Test fun thePhonesCoverRuleMatchesEveryCase() {
        val max = section.str("max_cover_bytes").toInt()
        assertEquals(SxmicHttpClient.MAX_COVER_BYTES, max)
        val cases = section.getValue("phone_rule").jsonArray.map { it.jsonObject }
        assertEquals(5, cases.size)
        for (case in cases) {
            val length = case["length"]?.jsonPrimitive?.content?.toIntOrNull()
            val art = length?.let { size -> ByteArray(size) }?.also { bytes ->
                bytes[0] = 0xFF.toByte()
                bytes[1] = 0xD8.toByte()
                bytes[2] = 0xFF.toByte()
                if (case.str("name") != "no_jpeg_end") {
                    bytes[bytes.size - 2] = 0xFF.toByte()
                    bytes[bytes.size - 1] = 0xD9.toByte()
                }
            }
            val expected = case["cover_id"]?.jsonPrimitive?.takeIf { it.isString }?.content
            assertEquals(expected, SxmicStoredCovers.coverOf(art, max)?.id, case.str("name"))
        }
    }

    @Test fun everyCoverExampleGoesOverTheWireAsShown() {
        val seen = mutableListOf<SxmicTestServer.Request>()
        var answer = ""
        SxmicTestServer(listOf(certificate), handler = { request, _ ->
            seen += request
            val response = examples.getValue(answer).getValue("response").jsonObject
            SxmicTestServer.Response(response.str("status").toInt(), response["body"]?.toString().orEmpty())
        }).use { server ->
            val client = SxmicSyncFixtures.PAIRING.let {
                SxmicSyncClient(
                    SxmicPairing(
                        it.deviceId,
                        it.deviceName,
                        certificate.fingerprint,
                        server.endpoint,
                        10,
                        it.deviceKey,
                    ),
                )
            }

            /** Sends [name]'s request and answers it with [answeredBy]'s response (error examples have no request). */
            fun send(name: String, answeredBy: String = name): SxmicOutcome<CoverAnswer> {
                answer = answeredBy
                val request = examples.getValue(name).getValue("request").jsonObject
                val target = request.str("target")
                val requestId = target.split('/')[4]
                val outcome = runBlocking {
                    client.cover(requestId, target.substringAfterLast('/'), hex(request.str("body_hex")))
                }
                val sent = seen.last()
                assertEquals(request.str("method") to target, sent.method to sent.path, name)
                val headers = request.getValue("headers").jsonObject
                assertEquals(headers.str("Content-Type"), sent.headers["content-type"], name)
                assertEquals(headers.str("Content-Length"), sent.headers["content-length"], name)
                assertEquals(headers.str("Authorization"), sent.headers["authorization"], name)
                assertEquals(SxmicStoredCovers.sha256Hex(hex(request.str("body_hex"))), sent.sha256, name)
                return outcome
            }

            val first = assertIs<SxmicOutcome.Ok<CoverAnswer>>(send("metadata_cover")).value
            assertEquals(CoverAnswer(duplicate = false, receivedCovers = 1, referencedCovers = 1), first)
            assertTrue(assertIs<SxmicOutcome.Ok<CoverAnswer>>(send("metadata_cover_repeated")).value.duplicate)
            assertEquals(2, assertIs<SxmicOutcome.Ok<CoverAnswer>>(send("metadata_cover_last")).value.receivedCovers)
            for ((name, code) in listOf(
                "error_cover_not_referenced" to SxmicErrorCode.COVER_NOT_REFERENCED,
                "error_cover_invalid" to SxmicErrorCode.COVER_INVALID,
                "error_cover_mismatch" to SxmicErrorCode.COVER_MISMATCH,
            )) {
                val failed = assertIs<SxmicOutcome.Failed>(send("metadata_cover", answeredBy = name))
                val failure = assertIs<SxmicFailure.Server>(failed.failure)
                assertEquals(code, failure.code, name)
            }
            assertEquals(6, seen.size)
        }
    }

    @Test fun theMissingCoversOfACompletionAreRead() {
        for (name in listOf("metadata_complete_missing_covers", "error_covers_incomplete")) {
            val body = examples.getValue(name).getValue("response").jsonObject.getValue("body")
            val error = decode(body, ErrorEnvelope.serializer()).error
            assertEquals(SxmicErrorCode.COVERS_INCOMPLETE, SxmicErrorCode.fromWire(error.code), name)
            assertTrue(error.retryable, name)
            assertTrue(error.missingCovers.isNotEmpty() && error.missingCovers.all { it.length == 64 }, name)
        }
        val missing = examples.getValue("metadata_complete_missing_covers").getValue("response").jsonObject
        val failure = serverFailure(
            SxmicHttpResponse(409, missing.getValue("body").toString().toByteArray(), ByteArray(32)),
        )
        val second = section.getValue("covers").jsonArray[1].jsonObject.str("cover_id")
        assertEquals(listOf(second), failure.missingCovers)
    }

    @Test fun aMalformedCoverIdNeverReachesAPath() {
        val client = SxmicSyncClient(SxmicSyncFixtures.PAIRING)
        for (bad in listOf("A".repeat(64), "a".repeat(63), "../" + "a".repeat(61), "g".repeat(64))) {
            val outcome = runBlocking { client.cover(SxmicSyncFixtures.REQUEST_ID, bad, ByteArray(200)) }
            assertEquals(SxmicFailure.MalformedResponse, assertIs<SxmicOutcome.Failed>(outcome).failure, bad)
        }
    }

    private fun <T> decode(element: JsonElement, serializer: KSerializer<T>): T =
        SxmicJson.decodeFromJsonElement(serializer, element)

    private companion object {
        val certificate: SxmicTestCertificate by lazy { SxmicTestCertificate.generate() }

        fun JsonObject.str(key: String): String = getValue(key).jsonPrimitive.content

        fun hex(text: String) = ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
}
