package com.v1per.synthx.data.sxmic

import com.v1per.synthx.data.db.SongFileRow
import com.v1per.synthx.data.sxmic.sync.FakeLibraryFiles
import com.v1per.synthx.data.sxmic.sync.FakeSongFiles
import com.v1per.synthx.data.sxmic.sync.FakeVectorStore
import com.v1per.synthx.data.sxmic.sync.SxmicFileInfo
import com.v1per.synthx.data.sxmic.sync.SxmicJobRunner
import com.v1per.synthx.data.sxmic.sync.SxmicLibraryCheck
import com.v1per.synthx.data.sxmic.sync.SxmicLibraryCheckState
import com.v1per.synthx.data.sxmic.sync.SxmicRunOutcome
import com.v1per.synthx.ui.testing.TestTimeouts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assume.assumeTrue
import org.junit.Rule
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The sync legs against the real sXmic backend, on the JVM: a library check the PC's page asks for, then, if the
 * PC holds vectors the phone lacks, a delivery run by this app's job runner into an in-memory vector store.
 * Skipped unless SXMIC_WIRE_UI_PORT and SXMIC_WIRE_SYNC_PORT name a running sXmic whose sync service is started.
 *
 * The manifest is made of synthetic songs, so the PC classifies them all as unknown and has nothing to deliver;
 * SXMIC_WIRE_MUSIC_DIR names a folder of real songs (read only, hashed by this test) to send instead, so the
 * delivery leg has vectors to pull. Without them the delivery leg is skipped with the PC's reason.
 */
class SxmicWireSyncTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm(seconds = 900)

    private val uiPort = System.getenv("SXMIC_WIRE_UI_PORT")?.toIntOrNull()
    private val syncPort = System.getenv("SXMIC_WIRE_SYNC_PORT")?.toIntOrNull()
    private val service = SxmicPairingService()

    @Test fun aLibraryCheckThenADeliveryAgainstTheRealPc() {
        assumeTrue("SXMIC_WIRE_UI_PORT and SXMIC_WIRE_SYNC_PORT are not set", uiPort != null && syncPort != null)
        val code = control("POST", "/api/sync/pairing").second.obj("pairing").str("code")
        val endpoint = SxmicEndpoint("127.0.0.1", checkNotNull(syncPort))
        val result = assertIs<SxmicOutcome.Ok<SxmicPairingResult>>(
            runBlocking {
                service.pair(endpoint, code, "Wire sync phone", "debug")
            },
        ).value
        val pairing =
            SxmicPairing(
                result.deviceId,
                "Wire sync phone",
                result.fingerprint,
                result.endpoint,
                result.heartbeatSeconds,
                result.deviceKey,
            )
        val client = SxmicSyncClient(pairing)
        try {
            val (status, _) = control("POST", "/api/sync/devices/${result.deviceId}/library")
            assertEquals(200, status)
            val library = openRequest(pairing, SxmicRequestKind.LIBRARY)
            val files = libraryFiles()
            val vectors = FakeVectorStore()
            val check = runBlocking { SxmicLibraryCheck(client, files, vectors, Dispatchers.IO).run(library) {} }
            val done = assertIs<SxmicLibraryCheckState.Done>(check, "$check")
            assertEquals(files.rows.size.toLong(), done.summary.entries.toLong())
            println("library check: ${files.rows.size} songs sent, PC summary ${done.summary}")
            assertEquals(
                SxmicRequestState.DONE,
                assertIs<SxmicOutcome.Ok<SxmicRequest>>(
                    runBlocking {
                        client.request(library.id)
                    },
                ).value.state,
            )

            val (deliverStatus, deliverAnswer) = control("POST", "/api/sync/devices/${result.deviceId}/deliver")
            assumeTrue("the PC has nothing to deliver: ${deliverAnswer["code"]}", deliverStatus == 200)
            val deliver = openRequest(pairing, SxmicRequestKind.DELIVER)
            assertEquals(
                SxmicRequestState.PICKED_UP,
                assertIs<SxmicOutcome.Ok<SxmicRequest>>(
                    runBlocking {
                        client.pickup(deliver.id)
                    },
                ).value.state,
            )
            val accepted = assertIs<SxmicOutcome.Ok<SxmicRequest>>(runBlocking { client.accept(deliver.id) }).value
            val jobId = assertNotNull(accepted.job).id
            val started = System.nanoTime()
            var outcome: SxmicRunOutcome
            do {
                outcome = runBlocking { SxmicJobRunner(client, FakeSongFiles(), vectors).run(jobId) }
                // A download job may hand the phone off while the PC computes; this test just asks again.
                if (outcome == SxmicRunOutcome.MayDisconnect) Thread.sleep(5_000)
            } while (outcome == SxmicRunOutcome.MayDisconnect)
            assertIs<SxmicRunOutcome.Finished>(outcome, "$outcome")
            println(
                "delivery: ${vectors.rows.size} vectors stored and acknowledged in ${(System.nanoTime() - started) / 1_000_000} ms",
            )
            assertTrue(vectors.rows.isNotEmpty())
            assertTrue(
                vectors.rows.values.all {
                    it.first == SxmicVectorMessage.VECTOR_VERSION &&
                        it.second.size == SxmicVectorMessage.ROW_BYTES
                },
            )
            assertEquals(
                SxmicRequestState.DONE,
                assertIs<SxmicOutcome.Ok<SxmicRequest>>(
                    runBlocking {
                        client.request(deliver.id)
                    },
                ).value.state,
            )
        } finally {
            control("DELETE", "/api/sync/devices/${result.deviceId}")
        }
    }

    private fun openRequest(pairing: SxmicPairing, kind: SxmicRequestKind): SxmicRequest {
        val ping = assertIs<SxmicOutcome.Ok<SxmicPing>>(runBlocking { service.ping(pairing) }).value
        return ping.requests.single { it.kind == kind }
    }

    /** SXMIC_WIRE_MUSIC_DIR's songs, hashed here; otherwise five synthetic songs the PC does not know. */
    private fun libraryFiles(): FakeLibraryFiles {
        val dir = System.getenv("SXMIC_WIRE_MUSIC_DIR")?.let(::File)?.takeIf(File::isDirectory)
        if (dir == null) {
            val rows = List(5) { SongFileRow(synthetic(it), "song$it") }
            return FakeLibraryFiles(
                rows,
                rows.associate {
                    it.filePath to
                        SxmicFileInfo(1_000_000L + it.id.length, "${it.filePath}.flac")
                },
            )
        }
        val extensions = setOf("aif", "aiff", "flac", "mp3", "oga", "ogg", "opus", "wav")
        val songs = dir.walkTopDown().filter {
            it.isFile && it.extension.lowercase() in extensions && it.length() > 0
        }.take(MAX_REAL_SONGS).toList()
        val rows = songs.map { file ->
            val builder = SxmicSongIdBuilder(file.length())
            file.inputStream().use { input ->
                val buffer = ByteArray(1 shl 16)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    builder.update(buffer, 0, n)
                }
            }
            SongFileRow(checkNotNull(builder.finish()), file.path)
        }
        return FakeLibraryFiles(rows, songs.associate { it.path to SxmicFileInfo(it.length(), it.name) })
    }

    private fun synthetic(i: Int) =
        MessageDigest.getInstance("SHA-256").digest("wire song $i".toByteArray()).joinToString("") {
            "%02x".format(it)
        }

    /** sXmic's localhost control API, the way its page calls it: status and JSON body. */
    private fun control(method: String, path: String): Pair<Int, JsonObject> {
        val connection = URI("http://127.0.0.1:$uiPort$path").toURL().openConnection() as HttpURLConnection
        try {
            connection.requestMethod = method
            val status = connection.responseCode
            val body = (if (status >= 400) connection.errorStream else connection.inputStream)
                ?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
            return status to
                (
                    body.takeIf { it.isNotBlank() }?.let { Json.parseToJsonElement(it).jsonObject }
                        ?: JsonObject(emptyMap())
                    )
        } finally {
            connection.disconnect()
        }
    }

    private fun JsonObject.obj(key: String): JsonObject = getValue(key).jsonObject

    private fun JsonObject.str(key: String): String = (getValue(key) as JsonPrimitive).content

    private companion object {
        const val MAX_REAL_SONGS = 50
    }
}
