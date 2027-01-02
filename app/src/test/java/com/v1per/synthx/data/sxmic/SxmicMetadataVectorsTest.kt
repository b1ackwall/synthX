package com.v1per.synthx.data.sxmic

import com.v1per.synthx.data.db.SxmicSongArtistRow
import com.v1per.synthx.data.db.ServicePlaysRow
import com.v1per.synthx.data.db.SxmicSongDetailRow
import com.v1per.synthx.data.db.SxmicSongDetails
import com.v1per.synthx.data.sxmic.sync.NO_ART
import com.v1per.synthx.data.sxmic.sync.FakeMetadataSource
import com.v1per.synthx.data.sxmic.sync.FakeSyncApi
import com.v1per.synthx.data.sxmic.sync.FakeVectorStore
import com.v1per.synthx.data.sxmic.sync.SxmicCover
import com.v1per.synthx.data.sxmic.sync.SxmicCoverReader
import com.v1per.synthx.data.sxmic.sync.SxmicFileInfo
import com.v1per.synthx.data.sxmic.sync.SxmicMetadataSendState
import com.v1per.synthx.data.sxmic.sync.SxmicMetadataSender
import com.v1per.synthx.data.sxmic.sync.SxmicMetadataSnapshot
import com.v1per.synthx.ui.testing.TestTimeouts
import kotlinx.coroutines.Dispatchers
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
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Reproduces the `metadata` part of sXmic's test vectors (PROTOCOL.md 7.5) byte for byte: the truncation, the split
 * cut before any file is looked at, and a whole streaming send from database rows, provider answers and stored art
 * to the examples' chunk bodies, the covers after each chunk, and the completion; and the same for a request whose
 * `fields` list a subset (`metadata.fields_subset`).
 */
class SxmicMetadataVectorsTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm()

    private val vectors: JsonObject = Json.parseToJsonElement(
        checkNotNull(javaClass.getResource("/sxmic/test-vectors.json")).readText(),
    ).jsonObject
    private val metadata = vectors.getValue("metadata").jsonObject
    private val examples = vectors.getValue("examples").jsonArray.map { it.jsonObject }
    private val limits = SxmicMetadataLimits.of(
        chunkEntries = metadata.int("chunk_entries"),
        maxEntries = null,
        maxBodyBytes = null,
        fillBytes = metadata.int("fill_bytes"),
        maxString = metadata.int("max_string_bytes"),
        maxCoverBytes = null,
        fields = metadata.strings("fields"),
    )
    private val subset = metadata.getValue("fields_subset").jsonObject
    private val entries = metadata.getValue("entries").jsonArray.map { decode(it, MetadataEntryWire.serializer()) }
    private val covers = vectors.getValue("covers").jsonObject.getValue("covers").jsonArray
        .map { it.jsonObject }
        .associate { it.str("cover_id") to hex(it.str("jpeg_hex")) }

    @Test fun everyTruncationVectorMatches() {
        val cases = metadata.getValue("truncation").jsonArray.map { it.jsonObject }
        assertEquals(6, cases.size)
        for (case in cases) {
            val truncated = SxmicMetadataSnapshot.truncate(case.str("text"), case.int("max_bytes"))
            assertEquals(case.str("truncated"), truncated, case.str("text").take(24))
        }
    }

    /**
     * The database rows, in the vector's order (long title untruncated, artists stored out of order), give the
     * entries before file lookup.
     */
    @Test fun theEntriesAreBuiltFromDatabaseRowsAndSplitAsTheVector() {
        val songs = SxmicMetadataSnapshot.songs(details(), heldVersions(), limits)
        assertEquals(
            entries.map { it.copy(size = null, ext = null, coverId = null) },
            songs.map { it.entry },
        )
        assertNull(songs.single { it.entry.missing }.fileUri, "a missing song's file is never asked for")
        val plan = assertNotNull(SxmicMetadataSnapshot.plan(songs, limits))
        val split = metadata.getValue("split").jsonArray.map { it.jsonPrimitive.content.toInt() }
        assertEquals(split, plan.map { it.size }, "cut by bytes with the file fields reserved, not by count alone")
        assertEquals(5, SxmicMetadataSnapshot.count(details(), limits))
        val reserved = SxmicMetadataSnapshot.reserved(entries.first())
        assertEquals(
            metadata.getValue("reserved").jsonObject.let {
                Triple(it.str("size").toLong(), it.str("ext"), it.str("cover_id"))
            },
            Triple(reserved.size, reserved.ext, reserved.coverId),
            "size, ext and cover_id counted at their longest",
        )
    }

    /**
     * A request listing a subset of the fields, in another order and with one this phone does not know: each entry is
     * `id` plus the listed fields this phone knows, in the spec's order; the split counts only the fields sent
     * (`cover_id` included), and the whole send is the vector's chunks byte for byte.
     */
    @Test fun aFieldsSubsetSendsIdAndOnlyTheListedFieldsByteForByte() {
        val listed = subset.strings("fields")
        val subsetLimits = limits.copy(
            fields = SxmicMetadataLimits.of(null, null, null, null, null, null, listed).fields,
        )
        assertEquals(METADATA_FIELDS.filter { it in listed }, subsetLimits.fields)
        assertTrue(
            "bpm" in listed && "bpm" !in subsetLimits.fields,
            "a listed field this phone does not know is ignored",
        )
        val songs = SxmicMetadataSnapshot.songs(details(), heldVersions(), subsetLimits)
        val plan = assertNotNull(SxmicMetadataSnapshot.plan(songs, subsetLimits))
        assertEquals(subset.ints("split"), plan.map { it.size })
        assertTrue(subset.ints("split") != subset.ints("split_without_cover_id"), "cover_id's reservation matters here")

        val api = FakeSyncApi()
        val bodies = mutableListOf<String>()
        api.onMetadataChunk = { _, chunk ->
            bodies += SxmicJson.encodeToString(MetadataChunkWire.serializer(), chunk)
            SxmicOutcome.Ok(MetadataChunkAnswer())
        }
        api.onCover = { _, _ -> SxmicOutcome.Ok(CoverAnswer()) }
        val store = FakeVectorStore().apply {
            heldVersions().forEach { (id, version) ->
                rows[id] =
                    version to ByteArray(0)
            }
        }
        val request = decode(example("metadata_accept").obj("response").getValue("body"), RequestWire.serializer())
            .toDomain().copy(metadataLimits = subsetLimits)
        val sender =
            SxmicMetadataSender(
                api,
                FakeMetadataSource(
                    details(),
                    fileInfo(),
                ),
                store,
                coverReader(),
                NO_ART,
                Dispatchers.Unconfined,
                sleep = {
                },
            )
        assertIs<SxmicMetadataSendState.Done>(runBlocking { sender.run(request) })
        val expected = subset.getValue("chunks").jsonArray.map {
            SxmicJson.encodeToString(JsonElement.serializer(), it)
        }
        assertEquals(expected, bodies)
        for (entry in subset.getValue("entries").jsonArray) {
            assertEquals(listOf("id") + subsetLimits.fields, entry.jsonObject.keys.toList())
        }
    }

    /** Without `size`, `ext` or `cover_id` listed, no file is asked about and no art is read or sent. */
    @Test fun unlistedFileAndCoverFieldsAreNeitherLookedUpNorSent() {
        val bare = limits.copy(fields = listOf("title", "artists", "duration_ms", "missing"))
        val api = FakeSyncApi()
        val bodies = mutableListOf<String>()
        api.onMetadataChunk = { _, chunk ->
            bodies += SxmicJson.encodeToString(MetadataChunkWire.serializer(), chunk)
            SxmicOutcome.Ok(MetadataChunkAnswer())
        }
        var artReads = 0
        val reader = SxmicCoverReader { songId, max ->
            artReads++
            coverReader().read(songId, max)
        }
        val source = FakeMetadataSource(details(), fileInfo())
        val request = decode(example("metadata_accept").obj("response").getValue("body"), RequestWire.serializer())
            .toDomain().copy(metadataLimits = bare)
        val sender =
            SxmicMetadataSender(api, source, FakeVectorStore(), reader, NO_ART, Dispatchers.Unconfined, sleep = {})
        assertIs<SxmicMetadataSendState.Done>(runBlocking { sender.run(request) })
        assertEquals(0, artReads)
        assertEquals(emptyList(), source.asked)
        assertTrue(api.calls.none { it.startsWith("cover") })
        assertTrue(bodies.none { "\"size\"" in it || "\"ext\"" in it || "\"cover_id\"" in it || "\"album\"" in it })
    }

    /** The whole send: each chunk's body is the example's byte for byte, and each chunk's new covers follow it. */
    @Test fun aStreamingSendIsTheExamplesByteForByte() {
        val api = FakeSyncApi()
        val bodies = mutableListOf<String>()
        api.onMetadataChunk = { _, chunk ->
            bodies += SxmicJson.encodeToString(MetadataChunkWire.serializer(), chunk)
            SxmicOutcome.Ok(MetadataChunkAnswer())
        }
        val sentCovers = mutableListOf<Pair<String, ByteArray>>()
        api.onCover = { id, jpeg ->
            sentCovers += id to jpeg
            SxmicOutcome.Ok(CoverAnswer())
        }
        val source = FakeMetadataSource(details(), fileInfo())
        val store = FakeVectorStore().apply {
            heldVersions().forEach { (id, version) ->
                rows[id] =
                    version to ByteArray(0)
            }
        }
        val request = decode(example("metadata_accept").obj("response").getValue("body"), RequestWire.serializer())
            .toDomain().copy(metadataLimits = limits)
        val sender = SxmicMetadataSender(api, source, store, coverReader(), NO_ART, Dispatchers.Unconfined, sleep = {})
        val done = assertIs<SxmicMetadataSendState.Done>(runBlocking { sender.run(request) })
        assertEquals(1, source.reads, "the database is read once")

        val expected = listOf("metadata_chunk", "metadata_chunk_middle", "metadata_chunk_last").map {
            example(it).obj("request").str("body_text")
        }
        assertEquals(expected, bodies)
        val perChunk = metadata.getValue("chunk_covers").jsonArray.map { list ->
            list.jsonArray.map { it.jsonPrimitive.content }
        }
        val order = api.calls.filter { it.startsWith("metadata chunk") || it.startsWith("cover") }
        val expectedOrder = perChunk.flatMapIndexed { index, ids ->
            listOf("metadata chunk $index") + ids.map { "cover ${it.take(8)}" }
        }
        assertEquals(expectedOrder, order, "each chunk's new covers right after it")
        sentCovers.forEach { (id, jpeg) -> assertTrue(jpeg.contentEquals(covers.getValue(id)), "sent as stored") }
        assertEquals(
            example("metadata_cover").obj("request").str("body_hex"),
            sentCovers.first().second.joinToString("") { "%02x".format(it) },
        )
        assertEquals(
            example("metadata_complete").obj("request").str("body_text"),
            SxmicJson.encodeToString(MetadataCompleteBody.serializer(), MetadataCompleteBody(entries.size)),
        )
        assertEquals("metadata complete ${entries.size}", api.calls.last())
        assertEquals(5, done.summary.entries)
    }

    @Test fun theMetadataRequestAndItsAnswersDecode() {
        val ping = decode(example("ping_with_request").obj("response").getValue("body"), PingResponse.serializer())
        val request = ping.requests.single().toDomain()
        assertEquals(SxmicRequestKind.METADATA, request.kind)
        assertEquals(SxmicMetadataLimits(3, 100_000, 16_384, 1168, 512, 262_144), request.metadataLimits)
        val accepted = decode(example("metadata_accept").obj("response").getValue("body"), RequestWire.serializer())
        assertEquals(SxmicRequestState.ACCEPTED, accepted.toDomain().state)
        assertNull(accepted.toDomain().job)
        val done =
            decode(example("metadata_complete").obj("response").getValue("body"), MetadataCompleteAnswer.serializer())
        assertEquals(MetadataCompleteAnswer("done", 5, 1, 2, 3), done)
        val timedOut =
            decode(example("metadata_request_timed_out").obj("response").getValue("body"), RequestWire.serializer())
        assertEquals("metadata_timeout", timedOut.toDomain().reason)
        val missing =
            decode(example("metadata_complete_missing").obj("response").getValue("body"), ErrorEnvelope.serializer())
        assertEquals(SxmicErrorCode.METADATA_INCOMPLETE, SxmicErrorCode.fromWire(missing.error.code))
        assertEquals(listOf(1), missing.error.missingChunks)
        assertEquals(
            example("ping_with_history_services").obj("request").str("body_text"),
            SxmicPairingService.PING_BODY.toString(Charsets.UTF_8),
            "the ping advertises the kinds and the services this phone knows",
        )
    }

    /** An entry is `id` and the listed fields, nothing else: no path, file name or URI can be written. */
    @Test fun theEntryWireClassHasExactlyTheListedFields() {
        val names =
            MetadataEntryWire.serializer().descriptor.let { d -> List(d.elementsCount) { d.getElementName(it) } }
        val fields = metadata.getValue("fields").jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("id") + fields, names)
        val chunk =
            MetadataChunkWire.serializer().descriptor.let { d -> List(d.elementsCount) { d.getElementName(it) } }
        assertEquals(listOf("total_chunks", "total_entries", "entries"), chunk)
    }

    private fun details(): SxmicSongDetails {
        val longTitle = metadata.getValue("truncation").jsonArray[4].jsonObject.str("text")
        val rows = entries.map {
            SxmicSongDetailRow(
                id = it.id,
                title = if (it.title.length > 200) longTitle else it.title,
                albumTitle = it.album,
                duration = it.durationMs,
                filePath = uri(it.id),
                isMissing = it.missing,
                missingSince = it.missingSince,
            )
        }
        val artists = entries.flatMap { entry ->
            entry.artists.mapIndexed { position, name -> SxmicSongArtistRow(entry.id, position, name) }.reversed()
        }
        // The listening history's counts: a song without imported plays has no row, and is sent as 0.
        val plays = entries.mapNotNull { entry ->
            entry.spotifyPlays?.takeIf { it > 0 }?.let { ServicePlaysRow(entry.id, "spotify", it) }
        }
        return SxmicSongDetails(rows, artists, plays)
    }

    private fun heldVersions(): Map<String, String> =
        entries.mapNotNull { entry -> entry.vector?.let { entry.id to it } }.toMap()

    /** The provider's answers: an invented file name with the extension in capitals; none for unknown details. */
    private fun fileInfo(): Map<String, SxmicFileInfo> = entries
        .filter { it.size != null && it.ext != null }
        .associate { uri(it.id) to SxmicFileInfo(it.size, "Invented Name.${it.ext!!.uppercase()}") }

    private fun coverReader() = SxmicCoverReader { songId, _ ->
        entries.single { it.id == songId }.coverId?.let { SxmicCover(it, covers.getValue(it)) }
    }

    private fun uri(id: String) = "content://invented/$id"

    private fun example(name: String): JsonObject = examples.single { it.str("name") == name }

    private fun <T> decode(element: JsonElement, serializer: KSerializer<T>): T =
        SxmicJson.decodeFromJsonElement(serializer, element)

    private fun JsonObject.obj(key: String): JsonObject = getValue(key).jsonObject

    private fun JsonObject.str(key: String): String = getValue(key).jsonPrimitive.content

    private fun JsonObject.int(key: String): Int = str(key).toInt()

    private fun JsonObject.strings(key: String): List<String> = getValue(key).jsonArray.map { it.jsonPrimitive.content }

    private fun JsonObject.ints(key: String): List<Int> = strings(key).map { it.toInt() }

    private fun hex(text: String) = ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
