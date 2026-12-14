package com.v1per.synthx.data.sxmic

import com.v1per.synthx.data.sxmic.sync.SxmicCoverThumbnails
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures
import com.v1per.synthx.ui.testing.TestTimeouts
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The covers of the song information (PROTOCOL.md 7.15, "Covers") against sXmic's test vectors: the cover ID is the
 * SHA-256 of the bytes, the phone's JPEG check is the PC's, and each cover example goes over the wire exactly as the
 * vectors show it (path, `image/jpeg`, `Content-Length`, the bytes), its answers and errors read back.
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
            assertEquals(cover.str("sha256"), SxmicCoverThumbnails.sha256Hex(bytes))
            assertEquals(cover.str("cover_id"), SxmicCoverThumbnails.sha256Hex(bytes))
            assertTrue(SxmicCoverThumbnails.isJpeg(bytes), cover.str("name"))
        }
        assertEquals(section.str("min_bytes").toInt(), SxmicCoverThumbnails.MIN_COVER_BYTES)
    }

    @Test fun invalidCoversFailThePhonesCheckToo() {
        val invalid = section.getValue("invalid").jsonArray.map { it.jsonObject }
        assertEquals(listOf("too_short", "not_jpeg_start", "no_jpeg_end"), invalid.map { it.str("name") })
        for (case in invalid) assertFalse(SxmicCoverThumbnails.isJpeg(hex(case.str("hex"))), case.str("name"))
    }

    @Test fun theSongsCoversAreTheDistinctCoverIdsInEntryOrder() {
        val songs = vectors.getValue("songs").jsonObject
        val named = songs.getValue("entries").jsonArray
            .mapNotNull { decode(it, SongsEntryWire.serializer()).coverId }
            .distinct()
        assertEquals(songs.getValue("covers").jsonArray.map { it.jsonPrimitive.content }, named)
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
            fun send(name: String, answeredBy: String = name): SxmicOutcome<SongsCoverAnswer> {
                answer = answeredBy
                val request = examples.getValue(name).getValue("request").jsonObject
                val target = request.str("target")
                val requestId = target.split('/')[4]
                val outcome = runBlocking {
                    client.songsCover(requestId, target.substringAfterLast('/'), hex(request.str("body_hex")))
                }
                val sent = seen.last()
                assertEquals(request.str("method") to target, sent.method to sent.path, name)
                val headers = request.getValue("headers").jsonObject
                assertEquals(headers.str("Content-Type"), sent.headers["content-type"], name)
                assertEquals(headers.str("Content-Length"), sent.headers["content-length"], name)
                assertEquals(headers.str("Authorization"), sent.headers["authorization"], name)
                assertEquals(SxmicCoverThumbnails.sha256Hex(hex(request.str("body_hex"))), sent.sha256, name)
                return outcome
            }

            val first = assertIs<SxmicOutcome.Ok<SongsCoverAnswer>>(send("songs_cover")).value
            assertEquals(SongsCoverAnswer(duplicate = false, receivedCovers = 1, referencedCovers = 2), first)
            assertTrue(assertIs<SxmicOutcome.Ok<SongsCoverAnswer>>(send("songs_cover_repeated")).value.duplicate)
            assertEquals(2, assertIs<SxmicOutcome.Ok<SongsCoverAnswer>>(send("songs_cover_last")).value.receivedCovers)
            for ((name, code) in listOf(
                "error_cover_not_referenced" to SxmicErrorCode.COVER_NOT_REFERENCED,
                "error_cover_invalid" to SxmicErrorCode.COVER_INVALID,
                "error_cover_mismatch" to SxmicErrorCode.COVER_MISMATCH,
            )) {
                val failed = assertIs<SxmicOutcome.Failed>(send("songs_cover", answeredBy = name))
                val failure = assertIs<SxmicFailure.Server>(failed.failure)
                assertEquals(code, failure.code, name)
            }
            assertEquals(6, seen.size)
        }
    }

    @Test fun theMissingCoversOfACompletionAreRead() {
        for (name in listOf("songs_complete_missing_covers", "error_covers_incomplete")) {
            val body = examples.getValue(name).getValue("response").jsonObject.getValue("body")
            val error = decode(body, ErrorEnvelope.serializer()).error
            assertEquals(SxmicErrorCode.COVERS_INCOMPLETE, SxmicErrorCode.fromWire(error.code), name)
            assertTrue(error.retryable, name)
            assertTrue(error.missingCovers.isNotEmpty() && error.missingCovers.all { it.length == 64 }, name)
        }
        val missing = examples.getValue("songs_complete_missing_covers").getValue("response").jsonObject
        val failure = serverFailure(
            SxmicHttpResponse(409, missing.getValue("body").toString().toByteArray(), ByteArray(32)),
        )
        val second = vectors.getValue("songs").jsonObject.getValue("covers").jsonArray[1].jsonPrimitive.content
        assertEquals(listOf(second), failure.missingCovers)
    }

    @Test fun aMalformedCoverIdNeverReachesAPath() {
        val client = SxmicSyncClient(SxmicSyncFixtures.PAIRING)
        for (bad in listOf("A".repeat(64), "a".repeat(63), "../" + "a".repeat(61), "g".repeat(64))) {
            val outcome = runBlocking { client.songsCover(SxmicSyncFixtures.REQUEST_ID, bad, ByteArray(200)) }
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
