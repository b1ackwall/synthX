package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.sxmic.SxmicHistoryLimits
import com.v1per.synthx.data.sxmic.DeliveryCountWire
import com.v1per.synthx.data.db.SxmicImportedPlaysRow
import com.v1per.synthx.data.db.SxmicDeliveryRowsRow
import com.v1per.synthx.data.db.SxmicSongArtistRow
import com.v1per.synthx.data.db.SxmicSongDetailRow
import com.v1per.synthx.data.db.SxmicSongDetails
import com.v1per.synthx.data.sxmic.CoverAnswer
import com.v1per.synthx.data.sxmic.MetadataChunkAnswer
import com.v1per.synthx.data.sxmic.MetadataChunkWire
import com.v1per.synthx.data.sxmic.MetadataEntryWire
import com.v1per.synthx.data.sxmic.SxmicErrorCode
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicJson
import com.v1per.synthx.data.sxmic.SxmicMetadataLimits
import com.v1per.synthx.data.sxmic.SxmicMetadataSummary
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicProblem
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import com.v1per.synthx.data.sxmic.SxmicRequestState
import com.v1per.synthx.ui.testing.TestTimeouts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.Rule
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The streaming library information send (PROTOCOL.md 7.5 and 10.15) over a scripted PC and synthetic songs. */
class SxmicMetadataSenderTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm()

    private val api = FakeSyncApi()
    private val log = mutableListOf<String>()
    private val art = mutableMapOf<String, ByteArray>()
    private val coverReads = mutableListOf<String>()
    private var stamps = emptyMap<String, String>()

    private fun id(n: Int) = MessageDigest.getInstance("SHA-256").digest(byteArrayOf(n.toByte()))
        .joinToString("") { "%02x".format(it) }

    private fun uri(n: Int) = "content://invented/song-$n"

    private fun details(count: Int, missing: Set<Int> = emptySet()) = SxmicSongDetails(
        songs = List(count) {
            SxmicSongDetailRow(id(it), "Invented $it", null, 1_000L * it, uri(it), it in missing, null)
        },
        artists = List(count) { SxmicSongArtistRow(id(it), 0, "Invented Artist") },
    )

    private fun jpeg(seed: Int, size: Int = 200) = ByteArray(size) { (seed + it).toByte() }.also {
        it[0] = 0xFF.toByte()
        it[1] = 0xD8.toByte()
        it[2] = 0xFF.toByte()
        it[size - 2] = 0xFF.toByte()
        it[size - 1] = 0xD9.toByte()
    }

    private val reader = SxmicCoverReader { songId, maxBytes ->
        coverReads += songId
        SxmicStoredCovers.coverOf(art[songId], maxBytes)
    }

    private fun source(details: SxmicSongDetails) = object : SxmicMetadataSource {
        val inner = FakeMetadataSource(
            details,
            details.songs.associate { it.filePath to SxmicFileInfo(4_000, "invented.FLAC") },
        )

        override suspend fun read() = inner.read()

        override fun info(fileUri: String): SxmicFileInfo? {
            log += "info $fileUri"
            return inner.info(fileUri)
        }
    }

    private fun request(chunkEntries: Int = 2) = SxmicSyncFixtures.request(
        kind = SxmicRequestKind.METADATA,
        state = SxmicRequestState.ACCEPTED,
    ).copy(metadataLimits = SxmicMetadataLimits.of(chunkEntries, null, null, null, null, null, null))

    private fun sender(source: SxmicMetadataSource, store: FakeVectorStore = FakeVectorStore()) =
        SxmicMetadataSender(api, source, store, reader, { stamps }, Dispatchers.Unconfined, sleep = {})

    private val chunks = mutableMapOf<Int, MetadataChunkWire>()

    /** A sent entry read back: every field is listed by default, so each one is there. */
    private fun entry(json: JsonObject): MetadataEntryWire =
        SxmicJson.decodeFromJsonElement(MetadataEntryWire.serializer(), json)

    init {
        api.onMetadataChunk = { index, chunk ->
            log += "chunk $index"
            chunks[index] = chunk
            SxmicOutcome.Ok(MetadataChunkAnswer())
        }
        api.onCover = { id, _ ->
            log += "cover ${id.take(8)}"
            SxmicOutcome.Ok(CoverAnswer())
        }
    }

    /** Files are asked about chunk by chunk, after the previous chunk went out; missing songs never. */
    @Test fun eachChunksFilesAreLookedUpJustBeforeItIsSent() {
        val run = runBlocking { sender(source(details(5, missing = setOf(3)))).run(request()) }
        assertIs<SxmicMetadataSendState.Done>(run)
        val ids = (0 until 5).toList()
        val expected = ids.chunked(2).flatMapIndexed { index, part ->
            part.filter { it != 3 }.map { "info ${uri(it)}" } + "chunk $index"
        }
        assertEquals(expected, log)
        val sent = chunks.toSortedMap().values.flatMap { it.entries }.map(::entry)
        assertEquals(ids.map { id(it) }, sent.map { it.id })
        val missing = sent.single { it.id == id(3) }
        assertTrue(missing.missing)
        assertNull(missing.size)
        assertNull(missing.ext)
        assertTrue(sent.filter { !it.missing }.all { it.size == 4_000L && it.ext == "flac" })
        assertEquals("metadata complete 5", api.calls.last())
    }

    /**
     * The completion carries the fingerprint of exactly the library this send read (PROTOCOL.md 7.18): a tag or art
     * changed while it runs is not in it, so the next check says "changed".
     */
    @Test fun theCompletionCarriesTheFingerprintOfTheLibraryItRead() {
        val read = details(3)
        val source = FakeMetadataSource(read)
        val store = FakeVectorStore().apply { rows[id(1)] = "v1" to ByteArray(0) }
        stamps = mapOf(id(0) to "200:1")
        val before = SxmicLibraryState.of(read, SxmicLibraryRest(stamps, mapOf(id(1) to "v1"))).fingerprint()
        val answer = api.onMetadataChunk
        api.onMetadataChunk = { index, chunk ->
            source.details = details(4)
            stamps = mapOf(id(0) to "200:2")
            store.rows.clear()
            answer(index, chunk)
        }
        assertIs<SxmicMetadataSendState.Done>(runBlocking { sender(source, store).run(request()) })
        assertEquals(listOf<Any?>(before), api.completedFingerprints)
        assertEquals(1, source.reads)
    }

    /** Identical art is one cover, sent once after the chunk that first names it; bad art is a null cover_id. */
    @Test fun coversAreSentOnceAsStoredAndBadArtIsNull() {
        val shared = jpeg(1)
        val ids = (0 until 4).toList()
        art[id(ids[0])] = shared
        art[id(ids[3])] = shared.copyOf()
        art[id(ids[1])] = jpeg(2).also { it[it.size - 1] = 0 }
        art[id(ids[2])] = jpeg(3, size = SxmicMetadataLimits.DEFAULT.maxCoverBytes + 1)
        assertIs<SxmicMetadataSendState.Done>(runBlocking { sender(source(details(4))).run(request()) })
        val coverId = SxmicStoredCovers.sha256Hex(shared)
        assertEquals(listOf("cover ${coverId.take(8)}"), log.filter { it.startsWith("cover") })
        assertEquals(log.indexOf("chunk 0") + 1, log.indexOf("cover ${coverId.take(8)}"))
        val sent = chunks.toSortedMap().values.flatMap { it.entries }.map(::entry)
        assertEquals(listOf(coverId, null, null, coverId), sent.map { it.coverId })
    }

    @Test fun onlyTheChunksAndCoversThePcNamesAreSentAgain() {
        val ids = (0 until 4).toList()
        art[id(ids[2])] = jpeg(5)
        val coverId = SxmicStoredCovers.sha256Hex(jpeg(5))
        val answers = ArrayDeque(
            listOf(
                SxmicOutcome.Failed(SxmicFailure.Server(SxmicErrorCode.METADATA_INCOMPLETE, 409, true, listOf(1, 9))),
                SxmicOutcome.Failed(
                    SxmicFailure.Server(SxmicErrorCode.COVERS_INCOMPLETE, 409, true, missingCovers = listOf(coverId)),
                ),
                SxmicOutcome.Ok(SxmicMetadataSummary(4, 0, 1, 4)),
            ),
        )
        api.onMetadataComplete = { answers.removeFirst() }
        val done = runBlocking { sender(source(details(4))).run(request()) }
        assertEquals(SxmicMetadataSummary(4, 0, 1, 4), assertIs<SxmicMetadataSendState.Done>(done).summary)
        val cover = "cover ${coverId.take(8)}"
        assertEquals(
            listOf("chunk 0", "chunk 1", cover, "chunk 1", cover),
            log.filter { it.startsWith("chunk") || it.startsWith("cover") },
            "only chunk 1 (index 9 does not exist), then only the named cover",
        )
    }

    @Test fun aCoverThatChangedOnTheDiskEndsTheSendWithAReport() {
        val ids = (0 until 2).toList()
        art[id(ids[0])] = jpeg(7)
        val coverId = SxmicStoredCovers.sha256Hex(jpeg(7))
        api.onMetadataComplete = {
            art[id(ids[0])] = jpeg(8)
            SxmicOutcome.Failed(
                SxmicFailure.Server(SxmicErrorCode.COVERS_INCOMPLETE, 409, true, missingCovers = listOf(coverId)),
            )
        }
        val failed = runBlocking { sender(source(details(2))).run(request()) }
        assertEquals(SxmicProblem.PHONE_ERROR, assertIs<SxmicMetadataSendState.Failed>(failed).reported)
    }

    @Test fun anEmptyLibraryCompletesWithNoChunk() {
        val done = runBlocking { sender(source(SxmicSongDetails(emptyList(), emptyList()))).run(request()) }
        assertIs<SxmicMetadataSendState.Done>(done)
        assertEquals(listOf("metadata complete 0"), api.calls)
    }

    @Test fun aClosedRequestOrADatabaseUnderRestoreEndsTheSend() {
        api.onMetadataChunk = { _, _ ->
            SxmicOutcome.Failed(SxmicFailure.Server(SxmicErrorCode.REQUEST_CLOSED, 409, false))
        }
        assertIs<SxmicMetadataSendState.Closed>(runBlocking { sender(source(details(3))).run(request()) })
        val closed = FakeMetadataSource(details(3), closedForRestore = true)
        val failed = assertIs<SxmicMetadataSendState.Failed>(runBlocking { sender(closed).run(request()) })
        assertNull(failed.failure)
        assertEquals(1, api.calls.size, "nothing more after the database refused")
    }

    /** No path, file name or URI is in any body: only the entry's fields are written. */
    @Test fun noFileUriOrNameEverReachesABody() {
        val store = FakeVectorStore().apply { rows[id(0)] = "mulan-l10-ms-v1" to ByteArray(0) }
        runBlocking { sender(source(details(4)), store).run(request(chunkEntries = 100)) }
        val bodies = chunks.values.map { SxmicJson.encodeToString(MetadataChunkWire.serializer(), it) }
        assertTrue(bodies.isNotEmpty())
        for (body in bodies) {
            assertFalse("content://" in body || "invented/song" in body || "invented.FLAC" in body, body)
        }
        assertEquals("mulan-l10-ms-v1", chunks.getValue(0).entries.map(::entry).single { it.id == id(0) }.vector)
    }

    /**
     * Each song carries its imported plays (0 when it has none), and the completion lists the deliveries the history
     * holds: each once, valid IDs with rows only, at most 400; none at all leaves `deliveries` out.
     */
    @Test fun importedPlaysAndDeliveriesGoWithTheLibraryInformation() {
        val held =
            List(SxmicHistoryLimits.MAX_DELIVERIES + 2) {
                SxmicDeliveryRowsRow("h_Delivery%04d".format(it).take(14), 3)
            }
        val details = details(3).copy(
            importedPlays = listOf(SxmicImportedPlaysRow(id(1), 7)),
            deliveries = listOf(
                SxmicDeliveryRowsRow("h_NotAnId", 2),
                SxmicDeliveryRowsRow("h_Dv5nR1sKp8Wy", 0),
            ) + held + held.take(1),
        )
        assertIs<SxmicMetadataSendState.Done>(runBlocking { sender(source(details)).run(request(chunkEntries = 3)) })
        assertEquals(listOf(0, 7, 0), chunks.getValue(0).entries.map { entry(it).spotifyPlays })
        val sent = api.completedDeliveries.single()
        assertEquals(SxmicHistoryLimits.MAX_DELIVERIES, sent.size)
        assertEquals(held.take(SxmicHistoryLimits.MAX_DELIVERIES).map { DeliveryCountWire(it.deliveryId, 3) }, sent)

        api.completedDeliveries.clear()
        assertIs<SxmicMetadataSendState.Done>(runBlocking { sender(source(details(2))).run(request()) })
        assertEquals(listOf(emptyList()), api.completedDeliveries)
    }

    /** PROTOCOL.md 7.5, `needed_covers`: every entry still names its cover, and only the listed ones are sent. */
    @Test fun onlyTheCoversThePcNeedsAreSent() {
        (0 until 4).forEach { art[id(it)] = jpeg(it) }
        val ids = (0 until 4).map { SxmicStoredCovers.sha256Hex(jpeg(it)) }
        val answer = api.onMetadataChunk
        api.onMetadataChunk = { index, chunk ->
            answer(index, chunk)
            SxmicOutcome.Ok(MetadataChunkAnswer(neededCovers = ids.filter { it == ids[2] }))
        }
        val done = assertIs<SxmicMetadataSendState.Done>(runBlocking { sender(source(details(4))).run(request()) })
        assertEquals(1 to 3, done.coversSent to done.coversHeld)
        assertEquals(listOf("cover ${ids[2].take(8)}"), log.filter { it.startsWith("cover") })
        assertEquals(ids, chunks.toSortedMap().values.flatMap { it.entries }.map { entry(it).coverId })
    }

    @Test fun anSxmicThatDoesNotSayWhatItNeedsGetsEveryCover() {
        (0 until 3).forEach { art[id(it)] = jpeg(it) }
        val done = assertIs<SxmicMetadataSendState.Done>(runBlocking { sender(source(details(3))).run(request()) })
        assertEquals(3, log.count { it.startsWith("cover") })
        assertEquals(3 to 0, done.coversSent to done.coversHeld)
    }
}
