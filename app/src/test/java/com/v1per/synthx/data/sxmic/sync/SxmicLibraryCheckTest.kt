package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.db.SongFileRow
import com.v1per.synthx.data.sxmic.SxmicBackoff
import com.v1per.synthx.data.sxmic.SxmicErrorCode
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicLibrarySummary
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicProblem
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import com.v1per.synthx.data.sxmic.SxmicRequestState
import com.v1per.synthx.data.sxmic.SxmicSyncLimits
import com.v1per.synthx.data.sxmic.SxmicVectorMessage
import com.v1per.synthx.ui.testing.TestTimeouts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The library check (PROTOCOL.md 7.5) against a scripted PC: no prompt, one read, chunks, completion, resends. */
class SxmicLibraryCheckTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm()

    private val api = FakeSyncApi()
    private val vectors = FakeVectorStore()
    private val published = mutableListOf<SxmicLibraryCheckState>()

    private fun library(count: Int, size: Long = 5_000_000): FakeLibraryFiles {
        val rows = List(count) { SongFileRow(id(it), "content://song/$it") }
        return FakeLibraryFiles(rows, rows.associate { it.filePath to SxmicFileInfo(size, "Track.flac") })
    }

    private fun run(
        files: FakeLibraryFiles,
        state: SxmicRequestState = SxmicRequestState.PENDING,
        chunkEntries: Int = 100,
        maxEntries: Int = 100_000,
    ): SxmicLibraryCheckState = runBlocking {
        val request = SxmicSyncFixtures.request(kind = SxmicRequestKind.LIBRARY, state = state)
            .copy(chunkEntries = chunkEntries, maxEntries = maxEntries)
        SxmicLibraryCheck(api, files, vectors, Dispatchers.Unconfined, SxmicBackoff(random = { 0.5 }), sleep = {})
            .run(request) { published += it }
    }

    @Test fun aPendingCheckIsPickedUpSentAndCompleted() {
        api.onComplete = { SxmicOutcome.Ok(SxmicLibrarySummary(250, 0, 0, 250, 0)) }
        val files = library(250)
        val done = assertIs<SxmicLibraryCheckState.Done>(run(files))
        assertEquals(250, done.summary.entries)
        assertEquals(
            listOf("pickup ${SxmicSyncFixtures.REQUEST_ID}", "chunk 0", "chunk 1", "chunk 2", "complete"),
            api.calls,
        )
        assertEquals(1, files.reads, "the songs table is read once")
        assertEquals(
            listOf(100, 200, 250),
            published.filterIsInstance<SxmicLibraryCheckState.Sending>().map {
                it.sent
            },
        )
    }

    @Test fun aPickedUpCheckIsNotPickedUpAgain() {
        run(library(3), state = SxmicRequestState.PICKED_UP)
        assertTrue(api.calls.none { it.startsWith("pickup") })
    }

    @Test fun theChunksCarryTheVectorVersionsHeld() {
        val files = library(3)
        vectors.rows[id(1)] = SxmicVectorMessage.VECTOR_VERSION to ByteArray(4)
        val sent = mutableListOf<com.v1per.synthx.data.sxmic.ManifestEntryWire>()
        api.onChunk =
            { _, chunk ->
                sent += chunk.entries
                SxmicOutcome.Ok(com.v1per.synthx.data.sxmic.ManifestChunkAnswer())
            }
        run(files)
        assertEquals(listOf(null, SxmicVectorMessage.VECTOR_VERSION, null), sent.sortedBy { it.id }.map { it.vector })
    }

    @Test fun missingChunksAreSentAgain() {
        var first = true
        api.onComplete = {
            if (first) {
                first = false
                SxmicOutcome.Failed(SxmicFailure.Server(SxmicErrorCode.MANIFEST_INCOMPLETE, 409, true, listOf(1, 7)))
            } else {
                SxmicOutcome.Ok(SxmicLibrarySummary(250, 0, 0, 0, 0))
            }
        }
        assertIs<SxmicLibraryCheckState.Done>(run(library(250)))
        assertEquals(listOf("chunk 0", "chunk 1", "chunk 2", "complete", "chunk 1", "complete"), api.calls.drop(1))
    }

    @Test fun anEmptyLibraryIsReported() {
        val state = assertIs<SxmicLibraryCheckState.Failed>(run(library(0)))
        assertEquals(SxmicProblem.PHONE_LIBRARY_UNAVAILABLE, state.reported)
        assertTrue("report ${SxmicSyncFixtures.REQUEST_ID} phone_library_unavailable" in api.calls)
        assertTrue(api.calls.none { it.startsWith("chunk") })
    }

    @Test fun aConflictingChunkEndsTheRequestAtOnce() {
        api.onChunk = { _, _ -> SxmicOutcome.Failed(SxmicFailure.Server(SxmicErrorCode.CHUNK_CONFLICT, 409, false)) }
        val state = assertIs<SxmicLibraryCheckState.Failed>(run(library(5)))
        assertEquals(SxmicProblem.PHONE_ERROR, state.reported)
    }

    @Test fun aReplacedRequestEndsQuietly() {
        api.onChunk = { _, _ -> SxmicOutcome.Failed(SxmicFailure.Server(SxmicErrorCode.REQUEST_CLOSED, 409, false)) }
        assertIs<SxmicLibraryCheckState.Closed>(run(library(5)))
    }

    @Test fun songsTooLargeEmptyOrUnreadableAreLeftOut() {
        val rows =
            listOf(SongFileRow(id(0), "a"), SongFileRow(id(1), "b"), SongFileRow(id(2), "c"), SongFileRow(id(3), "d"))
        val files = FakeLibraryFiles(
            rows,
            mapOf(
                "a" to SxmicFileInfo(SxmicSyncLimits.MAX_SONG_BYTES + 1, "huge.wav"),
                "b" to SxmicFileInfo(0, "empty.mp3"),
                "c" to SxmicFileInfo(null, "unknown.mp3"),
                "d" to SxmicFileInfo(10, "fine.ogg"),
            ),
        )
        val sent = mutableListOf<String>()
        api.onChunk =
            { _, chunk ->
                sent += chunk.entries.map { it.id }
                SxmicOutcome.Ok(com.v1per.synthx.data.sxmic.ManifestChunkAnswer())
            }
        run(files)
        assertEquals(listOf(id(3)), sent)
    }

    @Test fun moreSongsThanAllowedAreCutToMaxEntries() {
        val sent = mutableListOf<Int>()
        api.onChunk =
            { _, chunk ->
                sent += chunk.totalEntries
                SxmicOutcome.Ok(com.v1per.synthx.data.sxmic.ManifestChunkAnswer())
            }
        run(library(30), chunkEntries = 10, maxEntries = 25)
        assertEquals(listOf(25, 25, 25), sent)
    }

    @Test fun aRestoreInProgressStopsTheCheckWithoutAReport() {
        val files = library(5).apply { closedForRestore = true }
        val state = assertIs<SxmicLibraryCheckState.Failed>(run(files))
        assertEquals(null, state.reported)
        assertTrue(api.calls.none { it.startsWith("report") || it.startsWith("chunk") })
    }

    /** A large synthetic library: 20,000 songs in 200 chunks from one read. */
    @Test fun aLargeLibraryIsSentInFullChunks() {
        val files = library(20_000)
        val sizes = mutableListOf<Int>()
        api.onChunk =
            { _, chunk ->
                sizes += chunk.entries.size
                SxmicOutcome.Ok(com.v1per.synthx.data.sxmic.ManifestChunkAnswer())
            }
        run(files)
        assertEquals(200, sizes.size)
        assertTrue(sizes.all { it == 100 })
    }

    private fun id(i: Int) = MessageDigest.getInstance("SHA-256").digest("song $i".toByteArray()).joinToString("") {
        "%02x".format(it)
    }
}
