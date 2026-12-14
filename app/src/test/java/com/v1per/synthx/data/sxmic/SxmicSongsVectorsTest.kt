package com.v1per.synthx.data.sxmic

import com.v1per.synthx.data.db.SxmicSongArtistRow
import com.v1per.synthx.data.db.SxmicSongDetailRow
import com.v1per.synthx.data.db.SxmicSongDetails
import com.v1per.synthx.data.sxmic.sync.SxmicSongsSnapshot
import com.v1per.synthx.ui.testing.TestTimeouts
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Reproduces the `songs` part of sXmic's test vectors (PROTOCOL.md 7.15) byte for byte. */
class SxmicSongsVectorsTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm()

    private val vectors: JsonObject = Json.parseToJsonElement(
        checkNotNull(javaClass.getResource("/sxmic/test-vectors.json")).readText(),
    ).jsonObject
    private val songs = vectors.getValue("songs").jsonObject
    private val examples = vectors.getValue("examples").jsonArray.map { it.jsonObject }
    private val limits = SxmicSongsLimits.of(
        chunkEntries = songs.int("chunk_entries"),
        maxEntries = null,
        maxBodyBytes = null,
        fillBytes = songs.int("fill_bytes"),
        maxString = songs.int("max_string_bytes"),
        maxCoverBytes = vectors.getValue("covers").jsonObject.int("max_cover_bytes"),
        coverPx = vectors.getValue("covers").jsonObject.int("cover_px"),
    )
    private val entries = songs.getValue("entries").jsonArray.map { decode(it, SongsEntryWire.serializer()) }

    @Test fun everyTruncationVectorMatches() {
        val cases = songs.getValue("truncation").jsonArray.map { it.jsonObject }
        assertEquals(6, cases.size)
        for (case in cases) {
            val truncated = SxmicSongsSnapshot.truncate(case.str("text"), case.int("max_bytes"))
            assertEquals(case.str("truncated"), truncated, case.str("text").take(24))
        }
    }

    @Test fun theVectorEntriesSplitIntoTheVectorChunks() {
        val expected = songs.getValue("chunks").jsonArray.map { decode(it, SongsChunkWire.serializer()) }
        val chunks = assertNotNull(SxmicSongsSnapshot.chunks(entries, limits))
        assertEquals(listOf(2, 2, 1), chunks.map { it.entries.size }, "split by bytes, not by count alone")
        assertEquals(expected, chunks)
        val bodies = listOf("songs_chunk", "songs_chunk_middle", "songs_chunk_last").map {
            example(it).obj("request").str("body_text")
        }
        assertEquals(bodies, chunks.map { SxmicJson.encodeToString(SongsChunkWire.serializer(), it) })
        assertEquals(
            example("songs_complete").obj("request").str("body_text"),
            SxmicJson.encodeToString(
                SongsCompleteBody.serializer(),
                SongsCompleteBody(
                    chunks.sumOf {
                        it.entries.size
                    },
                ),
            ),
        )
    }

    /**
     * From database rows (the long title untruncated, artists stored out of order) and each song's cover ID to the
     * vector's entries.
     */
    @Test fun theVectorEntriesAreBuiltFromDatabaseRows() {
        val longTitle = songs.getValue("truncation").jsonArray[4].jsonObject.str("text")
        val rows = entries.map {
            SxmicSongDetailRow(
                id = it.id,
                title = if (it.title.length > 200) longTitle else it.title,
                albumTitle = it.album,
                duration = it.durationMs,
                filePath = if (it.missing) "content://gone/${it.id}" else "content://song/${it.id}",
                isMissing = it.missing,
                missingSince = it.missingSince,
            )
        }
        val artists = entries.flatMap { entry ->
            entry.artists.mapIndexed { position, name -> SxmicSongArtistRow(entry.id, position, name) }.reversed()
        }
        val details = SxmicSongDetails(rows.reversed(), artists)
        val coverIds = entries.mapNotNull { entry -> entry.coverId?.let { entry.id to it } }.toMap()
        assertEquals(entries.sortedBy { it.id }.map { it.id }, SxmicSongsSnapshot.songIds(details, limits))
        val built = SxmicSongsSnapshot.entries(details, limits, coverIds)
        assertEquals(entries.sortedBy { it.id }, built)
        assertEquals(5, SxmicSongsSnapshot.count(rows, limits))
    }

    @Test fun theSongsRequestAndItsAnswersDecode() {
        val ping =
            decode(example("ping_with_songs_request").obj("response").getValue("body"), PingResponse.serializer())
        val request = ping.requests.single().toDomain()
        assertEquals(SxmicRequestKind.SONGS, request.kind)
        assertEquals(SxmicSongsLimits(3, 100_000, 16_384, 800, 512, 16_384, 160), request.songsLimits)
        val accepted = decode(example("songs_accept").obj("response").getValue("body"), RequestWire.serializer())
        assertEquals(SxmicRequestState.ACCEPTED, accepted.toDomain().state)
        assertNull(accepted.toDomain().job)
        val done = decode(example("songs_complete").obj("response").getValue("body"), SongsCompleteAnswer.serializer())
        assertEquals(SongsCompleteAnswer("done", 5, 1, 2), done)
        val timedOut =
            decode(example("songs_request_timed_out").obj("response").getValue("body"), RequestWire.serializer())
        assertEquals("songs_timeout", timedOut.toDomain().reason)
        val missing =
            decode(example("songs_complete_missing").obj("response").getValue("body"), ErrorEnvelope.serializer())
        assertEquals(SxmicErrorCode.SONGS_INCOMPLETE, SxmicErrorCode.fromWire(missing.error.code))
        assertEquals(listOf(1), missing.error.missingChunks)
    }

    /** The entry is exactly the eight fields of 7.15: of the art only its cover ID; never a path, URI or colour. */
    @Test fun theEntryWireClassHasExactlyTheAllowedFields() {
        val names = SongsEntryWire.serializer().descriptor.let { d -> List(d.elementsCount) { d.getElementName(it) } }
        assertEquals(
            listOf("id", "title", "artists", "album", "duration_ms", "missing", "missing_since", "cover_id"),
            names,
        )
        val chunk = SongsChunkWire.serializer().descriptor.let { d -> List(d.elementsCount) { d.getElementName(it) } }
        assertEquals(listOf("total_chunks", "total_entries", "entries"), chunk)
    }

    private fun example(name: String): JsonObject = examples.single { it.str("name") == name }

    private fun <T> decode(element: JsonElement, serializer: kotlinx.serialization.KSerializer<T>): T =
        SxmicJson.decodeFromJsonElement(serializer, element)

    private fun JsonObject.obj(key: String): JsonObject = getValue(key).jsonObject

    private fun JsonObject.str(key: String): String = getValue(key).jsonPrimitive.content

    private fun JsonObject.int(key: String): Int = str(key).toInt()
}
