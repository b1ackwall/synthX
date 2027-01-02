package com.v1per.synthx.data.sxmic

import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures
import com.v1per.synthx.ui.testing.TestTimeouts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Rule
import java.io.InputStream
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [SxmicSyncClient] over real TLS on loopback ([SxmicTestServer]): every route sends the example request of
 * test-vectors.json byte for byte and reads its answer; uploads stream (a 256 MiB generated song costs no memory),
 * a stalled upload is cut by the watchdog, cancelling closes the connection, and a 401 during a streamed upload is
 * read as unauthenticated.
 */
class SxmicSyncClientTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm(seconds = 180)

    private val examples: Map<String, JsonObject> = Json.parseToJsonElement(
        checkNotNull(javaClass.getResource("/sxmic/test-vectors.json")).readText(),
    ).jsonObject.getValue("examples").jsonArray.map { it.jsonObject }.associateBy { it.str("name") }

    /** Replays [names] in order; a request that differs from its example is recorded and answered 500. */
    private class Replay(private val examples: Map<String, JsonObject>) {
        @Volatile var current: String = ""
        val mismatches = mutableListOf<String>()

        fun answer(request: SxmicTestServer.Request): SxmicTestServer.Response {
            val example = checkNotNull(examples[current]) { current }
            val expected = example.getValue("request").jsonObject
            // The phone always names `max` on a pull; the example of an empty pull leaves it out.
            val target = expected.str("target").let { if (it.endsWith("/vectors")) "$it?max=16" else it }
            if (request.method != expected.str("method") || request.path != target) {
                mismatches += "$current: ${request.method} ${request.path} instead of ${expected.str("method")} $target"
            }
            expected["body_text"]?.jsonPrimitive?.content?.let {
                if (it != request.body) mismatches += "$current: body ${request.body} instead of $it"
            }
            if (request.headers["authorization"] != "Bearer ${SxmicSyncFixtures.PAIRING.deviceKey}") {
                mismatches += "$current: no bearer"
            }
            val response = example.getValue("response").jsonObject
            val status = response.str("status").toInt()
            return response["body_hex"]?.let { hex ->
                SxmicTestServer.Response(status, binary = hex(hex.jsonPrimitive.content))
            } ?: response["body_text"]?.let { SxmicTestServer.Response(status, it.jsonPrimitive.content) }
                ?: SxmicTestServer.Response(status, response["body"]?.toString().orEmpty())
        }
    }

    @Test fun everyRouteMatchesItsExample() = withReplay { client, replay ->
        val metadataRequest = examples.getValue("metadata_chunk").request().str("target").split('/')[4]
        val request = SxmicSyncFixtures.REQUEST_ID
        val job = SxmicSyncFixtures.JOB_ID
        fun <T> run(name: String, call: suspend () -> SxmicOutcome<T>): SxmicOutcome<T> {
            replay.current = name
            return runBlocking { call() }
        }

        assertEquals(SxmicRequestState.PICKED_UP, run("request_pickup") { client.pickup(metadataRequest) }.ok().state)
        assertEquals(SxmicRequestKind.METADATA, run("request_get") { client.request(metadataRequest) }.ok().kind)
        assertEquals(SxmicRequestState.ACCEPTED, run("metadata_accept") { client.accept(metadataRequest) }.ok().state)
        run("metadata_accept_always") { client.accept(metadataRequest, SxmicAcceptedBy.ALWAYS) }.ok()
        val ended = listOf("transaction", "transaction_expired", "transaction_cancelled").map { name ->
            val id = examples.getValue(name).request().str("target").substringAfterLast('/')
            run(name) { client.transaction(id) }.ok()
        }
        assertEquals(listOf("success", "expired", "cancelled"), ended.map { it.state })
        assertEquals("library_info", ended[0].type)
        assertNotNull(ended[0].songs)
        assertNotNull(ended[0].coversHeld)
        assertNotNull(ended[1].reason)
        assertNotNull(ended[2].cancelledBy)
        for (name in listOf(
            "metadata_chunk",
            "metadata_chunk_repeated",
            "metadata_chunk_last",
            "metadata_chunk_middle",
        )) {
            val target = examples.getValue(name).request().str("target")
            val chunk = SxmicJson.decodeFromString(
                MetadataChunkWire.serializer(),
                examples.getValue(name).request().str("body_text"),
            )
            run(name) { client.metadataChunk(metadataRequest, target.substringAfterLast('/').toInt(), chunk) }.ok()
        }
        val missing = run("metadata_complete_missing") { client.metadataComplete(metadataRequest, 5) }.failure()
        assertEquals(SxmicErrorCode.METADATA_INCOMPLETE, missing.code)
        assertEquals(listOf(1), missing.missingChunks)
        assertTrue(missing.retryable)
        val summary = run("metadata_complete") { client.metadataComplete(metadataRequest, 5) }.ok()
        assertEquals(SxmicMetadataSummary(5, 1, 2, 3), summary)
        val delivery = "h_Dv5nR1sKp8Wy"
        run("metadata_complete_with_deliveries") {
            client.metadataComplete(metadataRequest, 5, listOf(DeliveryCountWire(delivery, 6)))
        }.ok()

        fun change(name: String): LibraryChangeWire = SxmicJson.decodeFromJsonElement(
            LibraryChangeWire.serializer(),
            Json.parseToJsonElement(examples.getValue(name).request().str("body_text"))
                .jsonObject.getValue("library_change"),
        )
        val delivered = change("history_receipt_with_library_change")
        run("metadata_complete_with_fingerprint") {
            client.metadataComplete(metadataRequest, 5, listOf(DeliveryCountWire(delivery, 6)), delivered.before)
        }.ok()
        val check = examples.getValue("library_check").request().str("target").split('/')[4]
        run("library_check") { client.libraryCheck(check, delivered.after) }.ok()

        val history = examples.getValue("history_accept").request().str("target").split('/')[4]
        val accepted = run("history_accept") { client.accept(history) }.ok()
        assertEquals(SxmicRequestKind.HISTORY, accepted.kind)
        val maxBytes = checkNotNull(accepted.history).maxChunkBytes
        for (index in 0..1) {
            val body = run("history_chunk_$index") { client.historyChunk(history, index, maxBytes) }.ok()
            assertEquals(
                examples.getValue("history_chunk_$index").getValue("response").jsonObject.str("body_text"),
                body.toString(Charsets.UTF_8),
            )
        }
        assertEquals(
            SxmicErrorCode.NOT_FOUND,
            run("history_chunk_out_of_range") { client.historyChunk(history, 2, maxBytes) }.failure().code,
        )
        assertEquals(
            SxmicHistoryReceipt(6, 0),
            run("history_receipt") { client.historyReceipt(history, delivery, 6, 0) }.ok(),
        )
        run("history_receipt_with_library_change") { client.historyReceipt(history, delivery, 6, 0, delivered) }.ok()
        assertEquals(
            SxmicErrorCode.RECEIPT_MISMATCH,
            run("history_receipt_mismatch") { client.historyReceipt(history, delivery, 5, 0) }.failure().code,
        )
        assertEquals(
            SxmicRequestState.FAILED,
            run("history_report_invalid") { client.report(history, SxmicProblem.HISTORY_INVALID) }.ok().state,
        )
        val undo = examples.getValue("history_undo_receipt").request().str("target").split('/')[4]
        assertEquals(6, run("history_undo_receipt") { client.historyUndoReceipt(undo, delivery, 6) }.ok())
        val undone = change("history_undo_receipt_with_library_change")
        run("history_undo_receipt_with_library_change") { client.historyUndoReceipt(undo, delivery, 6, undone) }.ok()

        assertEquals(SxmicRequestState.IN_PROGRESS, run("request_accept") { client.accept(request) }.ok().state)
        assertNotNull(run("request_accept") { client.accept(request) }.ok().job)
        assertEquals(
            "declined",
            run("request_decline") {
                client.decline(examples.getValue("request_decline").request().str("target").split('/')[4])
            }.ok().reason,
        )
        assertIs<SxmicNextAction.Pull>(run("job") { client.job(job) }.ok().next)
        val upload = assertIs<SxmicNextAction.Upload>(run("job_upload") { client.job(job) }.ok().next)
        assertEquals(2, upload.songs.size)

        val large = SxmicSyncFixtures.pattern(8, 300_000)
        val song = SxmicUploadSong(assertNotNull(SxmicSongId.of(large)), large.size.toLong(), "mp3")
        val reader = SxmicUploadReader(song, large.inputStream())
        assertEquals(SxmicUploadState.RECEIVED, run("upload") { client.upload(job, song, reader) }.ok())
        assertEquals(sha256(large), reader.sha256Hex)
        run("upload_complete") { client.completeSong(job, song.id, assertNotNull(reader.sha256Hex)) }.ok()
        val mismatch = run("upload_complete_mismatch") { client.completeSong(job, song.id, "0".repeat(64)) }
        assertEquals(SxmicErrorCode.CONTENT_MISMATCH, mismatch.failure().code)
        val other = SxmicSyncFixtures.pattern(7, 131_073)
        val otherSong = SxmicUploadSong(assertNotNull(SxmicSongId.of(other)), other.size.toLong(), "opus")
        val idMismatch =
            run("upload_id_mismatch") {
                client.upload(job, otherSong, SxmicUploadReader(otherSong, other.inputStream()))
            }
        assertEquals(SxmicErrorCode.ID_MISMATCH, idMismatch.failure().code)
        val skipped = examples.getValue("upload_skip").request().str("target").split('/')[6]
        run("upload_skip") { client.skipSong(job, skipped, SxmicSkipReason.MISSING) }.ok()

        assertEquals(
            "fgs_timeout",
            run("request_pause") {
                client.pause(request, SxmicPauseReason.FGS_TIMEOUT)
            }.ok().reason,
        )
        assertEquals("phone_cancelled", run("request_cancel") { client.cancel(request) }.ok().reason)
        assertEquals(SxmicRequestState.IN_PROGRESS, run("request_resume") { client.resume(request) }.ok().state)
        assertEquals(
            SxmicRequestState.FAILED,
            run("request_report") {
                client.report(request, SxmicProblem.PHONE_STORAGE_FULL)
            }.ok().state,
        )

        val message = assertNotNull(run("vectors_pull") { client.pullVectors(job, 16) }.ok())
        val batch = assertIs<SxmicVectorMessage.Result.Accepted>(SxmicVectorMessage.decode(message)).batch
        assertNull(run("vectors_none") { client.pullVectors(job, 16) }.ok())
        assertEquals(1, run("vectors_ack") { client.ack(job, batch.checksumHex, batch.ids) }.ok().acked)
        val held = Json.parseToJsonElement(examples.getValue("reconcile_chunk").request().str("body_text"))
            .jsonObject.getValue("held").jsonArray.map { it.jsonPrimitive.content }
        run("reconcile_chunk") { client.reconcileChunk(job, 0, 1, 1, held) }.ok()
        assertEquals(2, run("reconcile_complete_gap") { client.reconcileComplete(job, 1) }.ok().round)
        assertTrue(run("reconcile_complete") { client.reconcileComplete(job, 2) }.ok().complete)
        assertEquals(emptyList(), replay.mismatches)
    }

    @Test fun idsThatAreNotIdsNeverReachAPath() = withReplay { client, _ ->
        runBlocking {
            assertEquals(
                SxmicFailure.MalformedResponse,
                assertIs<SxmicOutcome.Failed>(client.pickup("r_../../x")).failure,
            )
            assertEquals(SxmicFailure.MalformedResponse, assertIs<SxmicOutcome.Failed>(client.job("j_short")).failure)
            assertEquals(
                SxmicFailure.MalformedResponse,
                assertIs<SxmicOutcome.Failed>(
                    client.skipSong(SxmicSyncFixtures.JOB_ID, "XYZ", SxmicSkipReason.MISSING),
                ).failure,
            )
        }
    }

    /** 256 MiB generated by the song-ID pattern, never held in memory: the PC receives exactly those bytes. */
    @Test fun aLargeSongStreamsInOnePass() = withServer({ request ->
        SxmicTestServer.Response(200, """{"state":"received","bytes":${request.bodyBytes}}""")
    }) { server, client ->
        val size = 256L * 1024 * 1024
        val id =
            assertNotNull(
                SxmicSongIdBuilder(size).also { builder ->
                    pump(PatternStream(9, size)) { b, n -> builder.update(b, 0, n) }
                }.finish(),
            )
        val expected = MessageDigest.getInstance("SHA-256").also { digest ->
            pump(PatternStream(9, size)) { b, n -> digest.update(b, 0, n) }
        }
            .digest().joinToString("") { "%02x".format(it) }
        val song = SxmicUploadSong(id, size, "flac")
        val reader = SxmicUploadReader(song, PatternStream(9, size))
        val outcome = runBlocking { client.upload(SxmicSyncFixtures.JOB_ID, song, reader) }
        assertEquals(SxmicUploadState.RECEIVED, assertIs<SxmicOutcome.Ok<SxmicUploadState>>(outcome).value)
        val received = server.requests.single()
        assertEquals(size, received.bodyBytes)
        assertEquals(expected, received.sha256)
        assertEquals(expected, reader.sha256Hex)
        assertEquals(size.toString(), received.headers["content-length"])
        assertEquals("application/octet-stream", received.headers["content-type"])
    }

    /** A file that changed since the check is cut before its body completes: the PC never sees a whole body. */
    @Test fun aChangedFileIsAbortedBeforeTheBodyCompletes() = withServer({
        SxmicTestServer.Response(200, """{"state":"received"}""")
    }) { server, client ->
        val original = SxmicSyncFixtures.pattern(5, 200_000)
        val song = SxmicUploadSong(assertNotNull(SxmicSongId.of(original)), original.size.toLong(), "mp3")
        val changed = original.copyOf().also { it[it.size - 10] = (it[it.size - 10] + 1).toByte() }
        val failure =
            runCatching {
                runBlocking {
                    client.upload(SxmicSyncFixtures.JOB_ID, song, SxmicUploadReader(song, changed.inputStream()))
                }
            }
        assertEquals(SxmicSkipReason.CHANGED, assertIs<SxmicSourceException>(failure.exceptionOrNull()).reason)
        assertTrue(server.requests.isEmpty(), "the PC must not receive a complete body")
        val shorter = original.copyOf(original.size - 1)
        val short =
            runCatching {
                runBlocking {
                    client.upload(SxmicSyncFixtures.JOB_ID, song, SxmicUploadReader(song, shorter.inputStream()))
                }
            }
        assertIs<SxmicSourceException>(short.exceptionOrNull())
        val longer = original + byteArrayOf(1)
        val long =
            runCatching {
                runBlocking {
                    client.upload(SxmicSyncFixtures.JOB_ID, song, SxmicUploadReader(song, longer.inputStream()))
                }
            }
        assertIs<SxmicSourceException>(long.exceptionOrNull())
        assertTrue(server.requests.isEmpty())
    }

    @Test fun aStalledUploadIsCutByTheWatchdog() = withServer(
        handler = { SxmicTestServer.Response(200, """{"state":"received"}""") },
        early = { request ->
            if ("/songs/" in
                request.path
            ) {
                SxmicTestServer.Response(200, stallAfter = 1L shl 20)
            } else {
                null
            }
        },
        stallMs = 1_500,
    ) { server, client ->
        val size = 64L * 1024 * 1024
        val song = SxmicUploadSong("ab".repeat(32), size, "flac")
        val started = System.nanoTime()
        val outcome =
            runBlocking {
                client.upload(SxmicSyncFixtures.JOB_ID, song, SxmicUploadReader(song, PatternStream(1, size)))
            }
        val seconds = (System.nanoTime() - started) / 1e9
        assertEquals(SxmicFailure.Unreachable, assertIs<SxmicOutcome.Failed>(outcome).failure)
        assertEquals(1, server.stalled.get())
        assertTrue(seconds < 15, "cut after the stall limit, not a timeout ($seconds s)")
    }

    @Test fun cancellingAnUploadClosesItsConnectionAtOnce() = withServer(
        handler = { SxmicTestServer.Response(200, """{"state":"received"}""") },
        early = { request ->
            if ("/songs/" in
                request.path
            ) {
                SxmicTestServer.Response(200, stallAfter = 1L shl 20)
            } else {
                null
            }
        },
        stallMs = 120_000,
    ) { server, client ->
        val size = 64L * 1024 * 1024
        val song = SxmicUploadSong("ab".repeat(32), size, "flac")
        runBlocking {
            val upload = async(Dispatchers.Default) {
                client.upload(SxmicSyncFixtures.JOB_ID, song, SxmicUploadReader(song, PatternStream(1, size)))
            }
            withTimeout(10_000) { while (server.stalled.get() == 0) kotlinx.coroutines.delay(20) }
            // Long enough for the socket buffers to fill, so the write is blocked when the cancel comes.
            kotlinx.coroutines.delay(1_500)
            val started = System.nanoTime()
            upload.cancel()
            runCatching { upload.await() }
            assertTrue(System.nanoTime() - started < 5_000_000_000L, "cancel must not wait for a timeout")
        }
    }

    /**
     * On the JVM, a 401 during a fixed-length upload surfaces as HttpRetryException (Android's connection returns
     * the status instead); both read as `unauthenticated`, so the pairing is dropped either way.
     */
    @Test fun aStreamed401IsUnauthenticated() = withServer(
        handler = { SxmicTestServer.Response(200, """{"state":"received"}""") },
        early = { request ->
            if ("/songs/" in request.path) {
                SxmicTestServer.Response(
                    401,
                    """{"error":{"code":"unauthenticated","message":"x","retryable":false}}""",
                )
            } else {
                null
            }
        },
    ) { _, client ->
        val bytes = SxmicSyncFixtures.pattern(2, 1000)
        val song = SxmicUploadSong(assertNotNull(SxmicSongId.of(bytes)), 1000, "mp3")
        val outcome =
            runBlocking { client.upload(SxmicSyncFixtures.JOB_ID, song, SxmicUploadReader(song, bytes.inputStream())) }
        val failure = assertIs<SxmicFailure.Server>(assertIs<SxmicOutcome.Failed>(outcome).failure)
        assertEquals(SxmicErrorCode.UNAUTHENTICATED, failure.code)
        assertEquals(401, failure.httpStatus)
    }

    /** sXmic answers `verified` from the headers alone for a song it already holds; the phone reads that answer. */
    @Test fun anEarlyAnswerIsRead() = withServer(
        handler = { SxmicTestServer.Response(500) },
        early = { request ->
            if ("/songs/" in
                request.path
            ) {
                SxmicTestServer.Response(200, """{"state":"verified"}""")
            } else {
                null
            }
        },
    ) { _, client ->
        val bytes = SxmicSyncFixtures.pattern(2, 1000)
        val song = SxmicUploadSong(assertNotNull(SxmicSongId.of(bytes)), 1000, "mp3")
        val outcome =
            runBlocking { client.upload(SxmicSyncFixtures.JOB_ID, song, SxmicUploadReader(song, bytes.inputStream())) }
        assertEquals(SxmicUploadState.VERIFIED, assertIs<SxmicOutcome.Ok<SxmicUploadState>>(outcome).value)
    }

    @Test fun anOversizedJsonAnswerIsRefused() = withServer({
        SxmicTestServer.Response(
            200,
            "{\"x\":\"" + "a".repeat(20_000) + "\"}",
        )
    }) { _, client ->
        val outcome = runBlocking { client.job(SxmicSyncFixtures.JOB_ID) }
        assertEquals(SxmicFailure.MalformedResponse, assertIs<SxmicOutcome.Failed>(outcome).failure)
    }

    private fun withReplay(block: (SxmicSyncClient, Replay) -> Unit) {
        val replay = Replay(examples)
        withServer({ replay.answer(it) }) { _, client -> block(client, replay) }
    }

    @Test fun oneClientFollowsItsComputerToANewAddress() = withServer(
        handler = { SxmicTestServer.Response(204, "") },
    ) { server, _ ->
        var pairing = SxmicSyncFixtures.PAIRING.let {
            val gone = SxmicEndpoint("127.0.0.1", 1)
            SxmicPairing(it.deviceId, it.deviceName, certificate.fingerprint, gone, 10, it.deviceKey)
        }
        val client = SxmicSyncClient({ pairing })
        val body = SxmicUploadBody { _, _ -> }
        val song = SxmicUploadSong("a".repeat(64), 0, "mp3")
        runBlocking {
            assertEquals(SxmicOutcome.Failed(SxmicFailure.Unreachable), client.job(SxmicSyncFixtures.JOB_ID))
            assertEquals(
                SxmicOutcome.Failed(SxmicFailure.Unreachable),
                client.upload(SxmicSyncFixtures.JOB_ID, song, body),
            )
            pairing = pairing.withEndpoint(server.endpoint)
            assertNotEquals(SxmicOutcome.Failed(SxmicFailure.Unreachable), client.job(SxmicSyncFixtures.JOB_ID))
            assertNotEquals(
                SxmicOutcome.Failed(SxmicFailure.Unreachable),
                client.upload(SxmicSyncFixtures.JOB_ID, song, body),
            )
        }
    }

    private fun withServer(
        handler: (SxmicTestServer.Request) -> SxmicTestServer.Response,
        early: (SxmicTestServer.Request) -> SxmicTestServer.Response? = { null },
        stallMs: Long = SxmicSyncLimits.UPLOAD_STALL_MS,
        block: (SxmicTestServer, SxmicSyncClient) -> Unit,
    ) {
        SxmicTestServer(listOf(certificate), early = early, handler = { request, _ ->
            handler(request)
        }).use { server ->
            val pairing = SxmicSyncFixtures.PAIRING.let {
                SxmicPairing(it.deviceId, it.deviceName, certificate.fingerprint, server.endpoint, 10, it.deviceKey)
            }
            block(server, SxmicSyncClient(pairing, stallMs = stallMs))
        }
    }

    /** The song-ID byte rule as a stream of any length. */
    private class PatternStream(private val seed: Int, private val size: Long) : InputStream() {
        private var position = 0L

        override fun read(): Int {
            if (position >= size) return -1
            val i = position++
            return ((seed + 31 * i + 7 * (i shr 8)) and 0xFF).toInt()
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (position >= size) return -1
            val n = minOf(len.toLong(), size - position).toInt()
            for (k in 0 until n) {
                val i = position + k
                b[off + k] = ((seed + 31 * i + 7 * (i shr 8)) and 0xFF).toByte()
            }
            position += n
            return n
        }
    }

    private fun pump(input: InputStream, sink: (ByteArray, Int) -> Unit) {
        val buffer = ByteArray(1 shl 16)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) return
            sink(buffer, n)
        }
    }

    private fun <T> SxmicOutcome<T>.ok(): T = assertIs<SxmicOutcome.Ok<T>>(this, "$this").value

    private fun <T> SxmicOutcome<T>.failure(): SxmicFailure.Server =
        assertIs<SxmicFailure.Server>(assertIs<SxmicOutcome.Failed>(this, "$this").failure)

    private fun JsonObject.request(): JsonObject = getValue("request").jsonObject

    private companion object {
        val certificate: SxmicTestCertificate by lazy { SxmicTestCertificate.generate() }

        fun JsonObject.str(key: String): String = getValue(key).jsonPrimitive.content

        fun hex(text: String) = ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

        fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
            "%02x".format(it)
        }
    }
}
