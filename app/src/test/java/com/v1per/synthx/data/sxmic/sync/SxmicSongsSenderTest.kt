package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.db.SxmicSongDetailRow
import com.v1per.synthx.data.db.SxmicSongDetails
import com.v1per.synthx.data.sxmic.SxmicBackoff
import com.v1per.synthx.data.sxmic.SxmicErrorCode
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicProblem
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import com.v1per.synthx.data.sxmic.SxmicRequestState
import com.v1per.synthx.data.sxmic.SxmicSongsLimits
import com.v1per.synthx.data.sxmic.SxmicSongsSummary
import com.v1per.synthx.ui.testing.TestTimeouts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Sending an accepted `songs` request (PROTOCOL.md 7.15) against a scripted PC. */
class SxmicSongsSenderTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm()

    private val api = FakeSyncApi()
    private val sleeps = mutableListOf<Long>()
    private var reads = 0

    private fun library(count: Int, title: (Int) -> String = { "Song $it" }) = object : SxmicSongsSource {
        override suspend fun read(): SxmicSongDetails {
            reads++
            val rows =
                List(count) {
                    SxmicSongDetailRow("%064x".format(it), title(it), null, 1_000, "content://s/$it", false, null)
                }
            return SxmicSongDetails(rows, emptyList())
        }
    }

    private fun run(source: SxmicSongsSource, chunkEntries: Int = 100): SxmicSongsSendState = runBlocking {
        val request = SxmicSyncFixtures.request(kind = SxmicRequestKind.SONGS, state = SxmicRequestState.ACCEPTED)
            .copy(songsLimits = SxmicSongsLimits.of(chunkEntries, null, null, null, null))
        SxmicSongsSender(
            api,
            source,
            Dispatchers.Unconfined,
            backoff = SxmicBackoff(random = {
                0.5
            }, maxAttempts = 5),
        ) {
            sleeps += it
        }.run(request)
    }

    @Test fun everyChunkIsSentOnceThenCompleted() {
        api.onSongsComplete = { SxmicOutcome.Ok(SxmicSongsSummary(it, 0)) }
        val done = assertIs<SxmicSongsSendState.Done>(run(library(250)))
        assertEquals(SxmicSongsSummary(250, 0), done.summary)
        // About 150 bytes a song (with "cover_id":null), so 15 KB chunks hold fewer than 100: four chunks.
        assertEquals(
            listOf("songs chunk 0", "songs chunk 1", "songs chunk 2", "songs chunk 3", "songs complete 250"),
            api.calls,
        )
        assertEquals(1, reads, "the songs are read once")
    }

    @Test fun chunksFilledByBytesOutnumberChunksByCount() {
        run(library(100) { "é".repeat(256) })
        val chunks = api.calls.count { it.startsWith("songs chunk") }
        assertTrue(chunks > 1, "100 songs of 512-byte titles need more than one 15 KB chunk, sent $chunks")
    }

    @Test fun onlyTheChunksThePcNamesAreSentAgain() {
        var completes = 0
        api.onSongsComplete = {
            if (completes++ == 0) {
                SxmicOutcome.Failed(SxmicFailure.Server(SxmicErrorCode.SONGS_INCOMPLETE, 409, true, listOf(1, 7)))
            } else {
                SxmicOutcome.Ok(SxmicSongsSummary(it, 0))
            }
        }
        assertIs<SxmicSongsSendState.Done>(run(library(250)))
        assertEquals(
            listOf(
                "songs chunk 0",
                "songs chunk 1",
                "songs chunk 2",
                "songs chunk 3",
                "songs complete 250",
                "songs chunk 1",
                "songs complete 250",
            ),
            api.calls,
            "index 7 does not exist and is ignored; nothing else is resent",
        )
    }

    @Test fun anEmptyLibraryCompletesWithZeroAndSendsNoChunk() {
        assertIs<SxmicSongsSendState.Done>(run(library(0)))
        assertEquals(listOf("songs complete 0"), api.calls)
    }

    @Test fun aClosedRequestEndsTheSendWithoutCompleting() {
        api.onSongsChunk = { index, _ ->
            if (index == 1) {
                SxmicOutcome.Failed(SxmicFailure.Server(SxmicErrorCode.REQUEST_CLOSED, 409, false))
            } else {
                SxmicOutcome.Ok(com.v1per.synthx.data.sxmic.SongsChunkAnswer())
            }
        }
        assertIs<SxmicSongsSendState.Closed>(run(library(250)))
        assertEquals(listOf("songs chunk 0", "songs chunk 1"), api.calls)
    }

    @Test fun aTransientFailureIsRetriedBrieflyThenGivenUp() {
        api.onSongsChunk = { _, _ -> SxmicOutcome.Failed(SxmicFailure.Unreachable) }
        val failed = assertIs<SxmicSongsSendState.Failed>(run(library(3)))
        assertEquals(SxmicFailure.Unreachable, failed.failure)
        assertEquals(5, api.calls.size)
        assertTrue(sleeps.sum() < 60_000, "retries stay well inside the PC's 2-minute timeout: $sleeps")
    }

    @Test fun aDatabaseClosedForARestoreSendsNothing() {
        val closed = object : SxmicSongsSource {
            override suspend fun read(): SxmicSongDetails = throw IllegalStateException("restore")
        }
        assertIs<SxmicSongsSendState.Failed>(run(closed))
        assertEquals(emptyList(), api.calls)
    }

    @Test fun aSongThatCannotFitIsReportedAsAPhoneError() {
        val tiny = object : SxmicSongsSource {
            override suspend fun read() = SxmicSongDetails(
                listOf(SxmicSongDetailRow("%064x".format(1), "x".repeat(400), null, 0, "content://s", false, null)),
                emptyList(),
            )
        }
        val request = SxmicSyncFixtures.request(kind = SxmicRequestKind.SONGS, state = SxmicRequestState.ACCEPTED)
            .copy(songsLimits = SxmicSongsLimits.of(null, null, 200, null, null))
        val result = runBlocking { SxmicSongsSender(api, tiny, Dispatchers.Unconfined, sleep = {}).run(request) }
        assertEquals(SxmicProblem.PHONE_ERROR, assertIs<SxmicSongsSendState.Failed>(result).reported)
        assertEquals(listOf("report ${SxmicSyncFixtures.REQUEST_ID} phone_error"), api.calls)
    }
}
