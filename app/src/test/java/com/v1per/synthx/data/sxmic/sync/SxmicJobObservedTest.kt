package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.sxmic.AckAnswer
import com.v1per.synthx.data.sxmic.SxmicBackoff
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicJob
import com.v1per.synthx.data.sxmic.SxmicNextAction
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicSongId
import com.v1per.synthx.data.sxmic.SxmicUploadSong
import com.v1per.synthx.data.sxmic.TransactionReasonWire
import com.v1per.synthx.data.sxmic.TransactionWire
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures.REQUEST_ID
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures.job
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures.pattern
import com.v1per.synthx.ui.testing.TestTimeouts
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** What the job runner tells the record: only what the computer confirmed, and a lost connection. */
class SxmicJobObservedTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm()

    private val api = FakeSyncApi()
    private val files = FakeSongFiles()
    private var now = 0L

    private object Heard : SxmicJobObserver {
        val jobs = mutableListOf<Boolean>()
        val songs = mutableListOf<SxmicSongResult>()

        override fun progress(job: SxmicJob, lost: Boolean) {
            jobs += lost
        }

        override fun songs(requestId: String, results: List<SxmicSongResult>) {
            assertEquals(REQUEST_ID, requestId)
            songs += results
        }
    }

    private suspend fun run(): SxmicRunOutcome {
        Heard.jobs.clear()
        Heard.songs.clear()
        return SxmicJobRunner(
            api = api,
            files = files,
            vectors = FakeVectorStore(),
            library = { null },
            backoff = SxmicBackoff(random = { 0.5 }),
            sleep = { now += it },
            clock = { now },
            record = Heard,
        ).run(SxmicSyncFixtures.JOB_ID)
    }

    private fun song(seed: Int): SxmicUploadSong {
        val bytes = pattern(seed, 1_000)
        return SxmicUploadSong(checkNotNull(SxmicSongId.of(bytes)), 1_000, "flac").also { files.add(it.id, bytes) }
    }

    private fun message(): ByteArray {
        val text = checkNotNull(javaClass.getResource("/sxmic/test-vectors.json")).readText()
        val hex = Json.parseToJsonElement(text).jsonObject.getValue("vector_message").jsonObject
            .getValue("message_hex").jsonPrimitive.content
        return ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    @Test fun aSongCountsOnceTheComputerComparedIt() = runTest {
        val (sent, refused) = song(1) to song(2)
        val gone = song(3).also { files.uris.remove(it.id) }
        api.onCompleteSong = { id, _ ->
            if (id == refused.id) SxmicOutcome.Failed(SxmicFailure.MalformedResponse) else SxmicOutcome.Ok(Unit)
        }
        api.jobs += SxmicOutcome.Ok(job(SxmicNextAction.Upload(listOf(gone, sent, refused))))
        run()
        assertEquals(
            listOf(
                SxmicSongResult(gone.id, SxmicSongStep.SKIPPED, "missing", 1_000),
                SxmicSongResult(sent.id, SxmicSongStep.RECEIVED, null, 1_000),
            ),
            Heard.songs,
        )
    }

    @Test fun aVectorCountsOnceTheComputerTookItsAcknowledgement() = runTest {
        repeat(2) {
            api.jobs += SxmicOutcome.Ok(job(SxmicNextAction.Pull(1)))
            api.pulls += SxmicOutcome.Ok(message())
        }
        var answers = 0
        api.onAck = { _, ids ->
            if (answers++ ==
                0
            ) {
                SxmicOutcome.Failed(SxmicFailure.MalformedResponse)
            } else {
                SxmicOutcome.Ok(AckAnswer(ids.size))
            }
        }
        run()
        assertEquals(2, answers)
        assertEquals(listOf(SxmicSongStep.ON_PHONE), Heard.songs.map { it.step })
    }

    /** With songs left to send the job is paused; with every song sent it waits for the computer and asks nothing. */
    @Test fun theComputerAwayPausesOnlyAJobWithSongsLeft() = runTest {
        for (sent in listOf(0L, 2L)) {
            api.jobs.clear()
            api.jobs += SxmicOutcome.Ok(job(SxmicNextAction.Wait(5), mode = "stream").copy(uploadDoneSongs = sent))
            repeat(100) { api.jobs += SxmicOutcome.Failed(SxmicFailure.Unreachable) }
            val outcome = run()
            if (sent ==
                0L
            ) {
                assertIs<SxmicRunOutcome.PcUnreachable>(outcome)
            } else {
                assertIs<SxmicRunOutcome.MayDisconnect>(outcome)
            }
            assertEquals(true, Heard.jobs.last(), "the record knows that the connection is lost")
        }
    }

    @Test fun everyPageOfReasonsIsRead() = runTest {
        fun reason(id: String) = TransactionReasonWire(id, "failed", "too_short")
        val (a, b) = "a".repeat(64) to "b".repeat(64)
        api.onTransaction = { SxmicOutcome.Ok(TransactionWire(it, reasons = listOf(reason(a)), reasonsAfter = a)) }
        api.reasonPages[a] = TransactionWire(REQUEST_ID, reasons = listOf(reason(b)), reasonsAfter = null)
        val whole = assertIs<SxmicOutcome.Ok<SxmicWholeTransaction>>(api.wholeTransaction(REQUEST_ID)).value
        assertEquals(listOf(a, b), whole.reasons.map { it.id })
    }
}
