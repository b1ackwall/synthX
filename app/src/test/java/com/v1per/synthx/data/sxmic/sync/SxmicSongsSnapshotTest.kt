package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.db.SxmicSongArtistRow
import com.v1per.synthx.data.db.SxmicSongDetailRow
import com.v1per.synthx.data.db.SxmicSongDetails
import com.v1per.synthx.data.sxmic.SongsChunkWire
import com.v1per.synthx.data.sxmic.SongsEntryWire
import com.v1per.synthx.data.sxmic.SxmicHttpClient
import com.v1per.synthx.data.sxmic.SxmicSongsLimits
import com.v1per.synthx.ui.testing.TestTimeouts
import org.junit.Rule
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The song information builder and its byte chunker (PROTOCOL.md 7.15) on synthetic edge cases. */
class SxmicSongsSnapshotTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm()

    private val defaults = SxmicSongsLimits.DEFAULT

    private fun id(n: Int) = "%064x".format(n)

    private fun entry(n: Int, title: String = "Song $n", artists: List<String> = listOf("Artist $n")) =
        SongsEntryWire(id(n), title, artists, "Album", 180_000, missing = false, missingSince = null, coverId = null)

    private fun row(
        n: Int,
        title: String = "Song $n",
        isMissing: Boolean = false,
        missingSince: Long? = null,
        filePath: String = "content://song/$n",
        duration: Long = 1_000,
    ) = SxmicSongDetailRow(id(n), title, null, duration, filePath, isMissing, missingSince)

    private fun utf8(text: String) = text.toByteArray(Charsets.UTF_8).size

    /** sXmic's reference.py songs_chunks, re-encoding each trial body: the chunker must split exactly like it. */
    private fun referenceChunks(
        entries: List<SongsEntryWire>,
        chunkEntries: Int,
        fill: Int,
    ): List<List<SongsEntryWire>> {
        val total = entries.size
        val parts = mutableListOf<MutableList<SongsEntryWire>>()
        for (entry in entries) {
            val part = parts.lastOrNull()
            if (part != null && part.size < chunkEntries &&
                SxmicSongsSnapshot.bodyBytes(SongsChunkWire(total, total, part + entry)) <= fill
            ) {
                part += entry
            } else {
                parts += mutableListOf(entry)
            }
        }
        return parts
    }

    @Test fun randomLibrariesSplitLikeTheReference() {
        val random = Random(7)
        val alphabet = "aé漢🎵\"\\ \u0001xyz"
        repeat(40) { round ->
            val count = random.nextInt(1, 400)
            val entries = List(count) { n ->
                val length = random.nextInt(0, 300)
                val title = buildString { repeat(length) { append(alphabet.random(random)) } }
                entry(n, SxmicSongsSnapshot.truncate(title, 512), List(random.nextInt(0, 5)) { "Artist $it" })
            }
            val fill = random.nextInt(200, 15_001)
            val limits = SxmicSongsLimits.of(random.nextInt(1, 101), null, null, fill, null)
            val chunks = assertNotNull(SxmicSongsSnapshot.chunks(entries, limits))
            assertEquals(
                referenceChunks(entries, limits.chunkEntries, fill),
                chunks.map { it.entries },
                "round $round",
            )
            chunks.forEach {
                assertEquals(chunks.size, it.totalChunks)
                assertEquals(count, it.totalEntries)
                assertTrue(SxmicSongsSnapshot.bodyBytes(it) <= limits.maxBodyBytes)
            }
        }
    }

    @Test fun aBodyOfExactlyFillBytesStaysInOneChunk() {
        val entries = listOf(entry(1), entry(2), entry(3))
        val two = SxmicSongsSnapshot.bodyBytes(SongsChunkWire(3, 3, entries.take(2)))
        val exact = SxmicSongsLimits.of(100, null, null, two, null)
        assertEquals(listOf(2, 1), SxmicSongsSnapshot.chunks(entries, exact)?.map { it.entries.size })
        val oneLess = SxmicSongsLimits.of(100, null, null, two - 1, null)
        assertEquals(listOf(1, 1, 1), SxmicSongsSnapshot.chunks(entries, oneLess)?.map { it.entries.size })
    }

    @Test fun chunkEntriesCapsAChunkBelowFillBytes() {
        val entries = List(250) { entry(it) }
        assertEquals(
            listOf(40, 40, 40, 40, 40, 40, 10),
            SxmicSongsSnapshot.chunks(entries, SxmicSongsLimits.of(40, null, null, null, null))
                ?.map { it.entries.size },
        )
    }

    @Test fun anEmptyLibraryHasNoChunks() {
        assertEquals(emptyList(), SxmicSongsSnapshot.entries(SxmicSongDetails(emptyList(), emptyList()), defaults))
        assertEquals(emptyList(), SxmicSongsSnapshot.chunks(emptyList(), defaults))
    }

    /** 21 artists (the most a real library holds) of 512 escaped bytes each pass 16 KiB: trailing ones are dropped. */
    @Test fun aSingleHugeEntryLosesTrailingArtistsUntilItFits() {
        val artists = List(21) { n -> "$n" + "\"".repeat(511 - "$n".length) }
        val huge = entry(1, "t".repeat(512), artists)
        val chunks = assertNotNull(SxmicSongsSnapshot.chunks(listOf(huge, entry(2)), defaults))
        val sent = chunks.first().entries.single()
        assertTrue(sent.artists.size in 1 until 21, "kept ${sent.artists.size}")
        assertEquals(artists.take(sent.artists.size), sent.artists)
        chunks.forEach { assertTrue(SxmicSongsSnapshot.bodyBytes(it) <= SxmicHttpClient.MAX_BODY_BYTES) }
    }

    @Test fun anEntryThatCannotFitEvenWithoutArtistsHasNoChunks() {
        val tiny = SxmicSongsLimits.of(100, null, 120, null, null)
        assertNull(SxmicSongsSnapshot.chunks(listOf(entry(1, "x".repeat(200))), tiny))
    }

    @Test fun twentyOneArtistsKeepTheirPositionOrder() {
        val names = List(21) { "Artist ${'A' + it}" }
        val links = names.mapIndexed { position, name -> SxmicSongArtistRow(id(1), position, name) }.shuffled(Random(3))
        val built = SxmicSongsSnapshot.entries(SxmicSongDetails(listOf(row(1)), links), defaults).single()
        assertEquals(names, built.artists)
        assertEquals(1, SxmicSongsSnapshot.chunks(listOf(built), defaults)?.size)
    }

    @Test fun truncationCutsAtCharacterBoundaries() {
        assertEquals("Caf", SxmicSongsSnapshot.truncate("Café", 4))
        assertEquals("Café", SxmicSongsSnapshot.truncate("Café", 5))
        assertEquals("a", SxmicSongsSnapshot.truncate("a🎵", 4))
        assertEquals("a🎵", SxmicSongsSnapshot.truncate("a🎵", 5))
        assertEquals("漢", SxmicSongsSnapshot.truncate("漢字", 5))
        val long = "é".repeat(300)
        val cut = SxmicSongsSnapshot.truncate(long, 512)
        assertEquals(512, utf8(cut))
        assertEquals(256, cut.length)
        assertEquals("", SxmicSongsSnapshot.truncate("🎵", 3))
        // A lone surrogate is not valid Unicode: it is sent as U+FFFD.
        assertEquals("a�b", SxmicSongsSnapshot.truncate("a\uD83Cb", 512))
        assertEquals("a", SxmicSongsSnapshot.truncate("a\uDFB5", 3))
    }

    @Test fun rowsAreSentAsStoredWithTheMissingRules() {
        val rows = listOf(
            row(1, title = "Unknown Artist", duration = -5),
            row(2, isMissing = true, missingSince = 1_704_067_200_000),
            row(3, filePath = "stale://retag/3", missingSince = null),
            row(4, missingSince = 99),
            SxmicSongDetailRow("not-a-song-id", "Odd", null, 1, "content://x", false, null),
        )
        val built = SxmicSongsSnapshot.entries(SxmicSongDetails(rows, emptyList()), defaults).associateBy { it.id }
        assertEquals(4, built.size, "a row without a valid song ID is not sent")
        assertEquals(0, built.getValue(id(1)).durationMs)
        assertEquals("Unknown Artist", built.getValue(id(1)).title)
        assertEquals(emptyList(), built.getValue(id(1)).artists)
        assertNull(built.getValue(id(1)).album)
        assertEquals(true to 1_704_067_200_000, built.getValue(id(2)).let { it.missing to it.missingSince })
        assertEquals(true to null, built.getValue(id(3)).let { it.missing to it.missingSince })
        assertEquals(false to null, built.getValue(id(4)).let { it.missing to it.missingSince })
        assertEquals(4, SxmicSongsSnapshot.count(rows, defaults))
    }

    @Test fun maxEntriesLimitsTheSongsAndTheCount() {
        val rows = List(30) { row(it) }
        val limits = SxmicSongsLimits.of(null, 25, null, null, null)
        assertEquals(25, SxmicSongsSnapshot.entries(SxmicSongDetails(rows, emptyList()), limits).size)
        assertEquals(25, SxmicSongsSnapshot.count(rows, limits))
    }

    @Test fun limitsTakeTheSpecValuesAndAreClamped() {
        assertEquals(SxmicSongsLimits(100, 100_000, 16_384, 15_000, 512), SxmicSongsLimits.DEFAULT)
        val wild = SxmicSongsLimits.of(500, 0, 1_000_000, 2_000_000, 0)
        assertEquals(SxmicSongsLimits(100, 1, 16_384, 16_384, 1), wild)
    }
}
