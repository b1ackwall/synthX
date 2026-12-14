package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.db.SxmicSongDetailRow
import com.v1per.synthx.data.db.SxmicSongDetails
import com.v1per.synthx.data.sxmic.SongsChunkAnswer
import com.v1per.synthx.data.sxmic.SongsChunkWire
import com.v1per.synthx.data.sxmic.SongsCoverAnswer
import com.v1per.synthx.data.sxmic.SxmicBackoff
import com.v1per.synthx.data.sxmic.SxmicErrorCode
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import com.v1per.synthx.data.sxmic.SxmicRequestState
import com.v1per.synthx.data.sxmic.SxmicSongsLimits
import com.v1per.synthx.data.sxmic.SxmicSongsSummary
import com.v1per.synthx.ui.testing.TestTimeouts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** The cover phase of a `songs` send (PROTOCOL.md 7.15 and 10.15) against a scripted PC. */
class SxmicSongsCoversSenderTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm()

    private val api = FakeSyncApi()
    private val chunks = mutableListOf<SongsChunkWire>()
    private val sent = mutableListOf<Pair<String, ByteArray>>()
    private val asked = mutableListOf<List<String>>()

    private fun id(n: Int) = "%064x".format(n)

    private val coverA = "a".repeat(64)
    private val coverB = "b".repeat(64)
    private val jpegA = ByteArray(200) { 1 }
    private val jpegB = ByteArray(300) { 2 }

    /** Songs 0 and 1 share cover A, song 2 has cover B, song 3 none. */
    private val covers = SxmicCoverSource { ids, _ ->
        asked += ids
        SxmicCoverSet(
            mapOf(id(0) to coverA, id(1) to coverA, id(2) to coverB),
            linkedMapOf(coverA to jpegA, coverB to jpegB),
        )
    }

    private val library = object : SxmicSongsSource {
        override suspend fun read() = SxmicSongDetails(
            List(4) { SxmicSongDetailRow(id(3 - it), "Invented $it", null, 1_000, "content://s/$it", false, null) },
            emptyList(),
        )
    }

    private fun run(maxCoverBytes: Int? = 16_384): SxmicSongsSendState = runBlocking {
        api.onSongsChunk = { _, chunk ->
            chunks += chunk
            SxmicOutcome.Ok(SongsChunkAnswer())
        }
        api.onSongsCover = { coverId, jpeg ->
            sent += coverId to jpeg
            SxmicOutcome.Ok(SongsCoverAnswer())
        }
        val limits = SxmicSongsLimits.of(2, null, null, null, null, maxCoverBytes, null)
        val request = SxmicSyncFixtures.request(kind = SxmicRequestKind.SONGS, state = SxmicRequestState.ACCEPTED)
            .copy(songsLimits = limits)
        SxmicSongsSender(
            api,
            library,
            Dispatchers.Unconfined,
            covers = covers,
            backoff = SxmicBackoff(random = { 0.5 }, maxAttempts = 2),
        ) { }.run(request)
    }

    @Test fun eachDistinctCoverIsSentOnceAfterTheChunksAndBeforeCompleting() {
        api.onSongsComplete = { SxmicOutcome.Ok(SxmicSongsSummary(it, 0, 2)) }
        val done = assertIs<SxmicSongsSendState.Done>(run())
        assertEquals(SxmicSongsSummary(4, 0, 2), done.summary)
        val a = coverA.take(SxmicSyncFixtures.COVER_ID_SHOWN)
        val b = coverB.take(SxmicSyncFixtures.COVER_ID_SHOWN)
        assertEquals(
            listOf("songs chunk 0", "songs chunk 1", "songs cover $a", "songs cover $b", "songs complete 4"),
            api.calls,
        )
        assertContentEquals(jpegA, sent[0].second)
        assertEquals(listOf(listOf(id(0), id(1), id(2), id(3))), asked, "covers for the songs sent, in their order")
        val entries = chunks.flatMap { it.entries }
        assertEquals(listOf(coverA, coverA, coverB, null), entries.map { it.coverId })
    }

    @Test fun onCoversIncompleteOnlyTheNamedCoversAreSentAgain() {
        var completes = 0
        api.onSongsComplete = {
            if (completes++ == 0) {
                SxmicOutcome.Failed(
                    SxmicFailure.Server(
                        SxmicErrorCode.COVERS_INCOMPLETE,
                        409,
                        true,
                        missingCovers = listOf(coverB, "c".repeat(64)),
                    ),
                )
            } else {
                SxmicOutcome.Ok(SxmicSongsSummary(it, 0, 2))
            }
        }
        assertIs<SxmicSongsSendState.Done>(run())
        val b = coverB.take(SxmicSyncFixtures.COVER_ID_SHOWN)
        assertEquals(listOf("songs complete 4", "songs cover $b", "songs complete 4"), api.calls.takeLast(3))
        assertEquals(listOf(coverA, coverB, coverB), sent.map { it.first }, "a cover it never had is not invented")
    }

    @Test fun aRefusedCoverEndsTheSend() {
        api.onSongsComplete = { SxmicOutcome.Ok(SxmicSongsSummary(it, 0, 2)) }
        val refused = SxmicFailure.Server(SxmicErrorCode.COVER_MISMATCH, 422, false)
        val state = runBlocking {
            api.onSongsCover = { _, _ -> SxmicOutcome.Failed(refused) }
            val limits = SxmicSongsLimits.of(2, null, null, null, null, 16_384, null)
            val request = SxmicSyncFixtures.request(kind = SxmicRequestKind.SONGS, state = SxmicRequestState.ACCEPTED)
                .copy(songsLimits = limits)
            SxmicSongsSender(api, library, Dispatchers.Unconfined, covers = covers) { }.run(request)
        }
        assertEquals(refused, assertIs<SxmicSongsSendState.Failed>(state).failure)
        assertEquals(0, api.calls.count { it.startsWith("songs complete") })
    }

    @Test fun completionThatNeverGetsItsCoversGivesUp() {
        api.onSongsComplete = {
            SxmicOutcome.Failed(
                SxmicFailure.Server(SxmicErrorCode.COVERS_INCOMPLETE, 409, true, missingCovers = listOf(coverA)),
            )
        }
        val failed = assertIs<SxmicSongsSendState.Failed>(run())
        assertEquals(null, failed.failure)
        assertEquals(SxmicSongsSender.MAX_COMPLETIONS, api.calls.count { it.startsWith("songs complete") })
    }
}
