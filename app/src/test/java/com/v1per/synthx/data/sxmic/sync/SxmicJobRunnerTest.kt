package com.v1per.synthx.data.sxmic.sync

import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.awaitCancellation
import com.v1per.synthx.data.sxmic.NextWire
import com.v1per.synthx.data.sxmic.toAction
import com.v1per.synthx.data.sxmic.ReconcileCompleteAnswer
import com.v1per.synthx.data.db.SxmicSongDetailRow
import com.v1per.synthx.data.db.SxmicSongDetails
import com.v1per.synthx.data.sxmic.LibraryChangeWire
import com.v1per.synthx.data.sxmic.SxmicBackoff
import com.v1per.synthx.data.sxmic.SxmicErrorCode
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicNextAction
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicProblem
import com.v1per.synthx.data.sxmic.SxmicRequestState
import com.v1per.synthx.data.sxmic.SxmicSongId
import com.v1per.synthx.data.sxmic.SxmicSyncLimits
import com.v1per.synthx.data.sxmic.SxmicUploadSong
import com.v1per.synthx.data.sxmic.SxmicUploadState
import com.v1per.synthx.data.sxmic.SxmicVectorMessage
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures.job
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures.pattern
import com.v1per.synthx.ui.testing.TestTimeouts
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Rule
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** The job runner against a scripted PC: every `next.action`, every skip reason, and every way a run ends. */
class SxmicJobRunnerTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm()

    private val api = FakeSyncApi()
    private val files = FakeSongFiles()
    private val vectors = FakeVectorStore()
    private var now = 0L
    private val sleeps = mutableListOf<Long>()
    private val progress = mutableListOf<SxmicJobProgress>()

    private fun runner() = SxmicJobRunner(
        api = api,
        files = files,
        vectors = vectors,
        library = { state(vectors.versions()).takeIf { libraryReadable } },
        backoff = SxmicBackoff(random = { 0.5 }),
        sleep = {
            sleeps += it
            now += it
        },
        clock = { now },
        onProgress = { progress += it },
        onReach = { reach += it },
    )
    private val reach = mutableListOf<Boolean>()

    private var libraryReadable = true
    private val messageSong = "dbe6c9a6e4e84ffdda1fa6c965eddec882db882eeef7b344319e95d94c3c5dbb"

    /** A library of the message's song and another, holding [versions]. */
    private fun state(versions: Map<String, String>) = SxmicLibraryState.of(
        SxmicSongDetails(
            listOf(messageSong, "0".repeat(64)).map {
                SxmicSongDetailRow(it, "Invented", null, 1, "content://$it", false, null)
            },
            emptyList(),
        ),
        SxmicLibraryRest(emptyMap(), versions),
    )

    private fun change(before: Map<String, String>, after: Map<String, String>) =
        LibraryChangeWire(state(before).fingerprint(), state(after).fingerprint())

    /** PROTOCOL.md 7.18: before and after differ by the message alone. */
    @Test fun anAcknowledgementCarriesTheLibraryBeforeAndAfterItsMessage() {
        vectors.rows["0".repeat(64)] = "old" to ByteArray(0)
        script(SxmicNextAction.Pull(1))
        api.pulls += SxmicOutcome.Ok(vectorMessage())
        run()
        val held = mapOf("0".repeat(64) to "old")
        val expected = change(held, held + (messageSong to SxmicVectorMessage.VECTOR_VERSION))
        assertEquals(listOf<LibraryChangeWire?>(expected), api.changes)
        assertNotEquals(expected.before, expected.after)
    }

    /** The message comes again because its acknowledgement failed: the PC never counted it, so neither does before. */
    @Test fun aMessageSentAgainCountsAsNotStoredBefore() {
        script(SxmicNextAction.Pull(1), SxmicNextAction.Pull(1))
        api.pulls += SxmicOutcome.Ok(vectorMessage())
        api.pulls += SxmicOutcome.Ok(vectorMessage())
        var refused = true
        api.onAck = { _, ids ->
            if (refused) {
                refused = false
                SxmicOutcome.Failed(SxmicFailure.MalformedResponse)
            } else {
                SxmicOutcome.Ok(com.v1per.synthx.data.sxmic.AckAnswer(ids.size, ids.size))
            }
        }
        run()
        val expected = change(emptyMap(), mapOf(messageSong to SxmicVectorMessage.VECTOR_VERSION))
        assertEquals(listOf<LibraryChangeWire?>(expected, expected), api.changes)
    }

    @Test fun anUnreadableLibraryLeavesTheChangeOutAndStoresTheVectors() {
        libraryReadable = false
        script(SxmicNextAction.Pull(1))
        api.pulls += SxmicOutcome.Ok(vectorMessage())
        assertIs<SxmicRunOutcome.Finished>(run())
        assertEquals(listOf<LibraryChangeWire?>(null), api.changes)
        assertEquals(setOf(messageSong), vectors.rows.keys.toSet())
    }

    private fun run(): SxmicRunOutcome = runBlocking { runner().run(SxmicSyncFixtures.JOB_ID) }

    private fun song(seed: Int, size: Int): Pair<SxmicUploadSong, ByteArray> {
        val bytes = pattern(seed, size)
        val song = SxmicUploadSong(checkNotNull(SxmicSongId.of(bytes)), size.toLong(), "flac")
        files.add(song.id, bytes)
        return song to bytes
    }

    private fun script(vararg actions: SxmicNextAction) {
        actions.forEach { api.jobs += SxmicOutcome.Ok(job(it)) }
    }

    @Test fun receivedSongsAreUploadedOneAtATimeAndCompleted() {
        val (a, aBytes) = song(1, 1000)
        val (b, bBytes) = song(8, 300_000)
        script(SxmicNextAction.Upload(listOf(a, b)))
        val shas = mutableMapOf<String, String>()
        api.onCompleteSong = { id, sha ->
            shas[id] = sha
            SxmicOutcome.Ok(Unit)
        }
        assertIs<SxmicRunOutcome.Finished>(run())
        assertEquals(
            listOf(
                "job",
                "upload ${a.id.take(8)}",
                "done ${a.id.take(8)}",
                "upload ${b.id.take(8)}",
                "done ${b.id.take(8)}",
                "job",
            ),
            api.calls,
        )
        assertContentEquals(aBytes, api.uploaded[a.id])
        assertContentEquals(bBytes, api.uploaded[b.id])
        assertEquals(sha256(bBytes), shas[b.id])
        assertEquals(
            "3f0c1bca301271b573a0a1e5512fc5f6a8356da5cc7a8631b79446c841d34c6b",
            shas[b.id],
            "upload_complete's example",
        )
        assertEquals(listOf(a.id, b.id), files.held, "each upload holds its song's lock")
    }

    @Test fun verifiedOrNotNeededSongsNeedNoCompletion() {
        val (a, _) = song(1, 1000)
        val (b, _) = song(2, 2000)
        script(SxmicNextAction.Upload(listOf(a, b)))
        api.onUpload =
            {
                if (it.id ==
                    a.id
                ) {
                    SxmicOutcome.Ok(SxmicUploadState.VERIFIED)
                } else {
                    SxmicOutcome.Ok(SxmicUploadState.NOT_NEEDED)
                }
            }
        api.readBody = false
        run()
        assertTrue(api.calls.none { it.startsWith("done") })
    }

    @Test fun everySkipReasonIsSentAndNothingIsStreamedForIt() {
        val (missing, _) = song(1, 1000)
        files.uris.remove(missing.id)
        val (resized, _) = song(2, 2000)
        files.sizes[files.uris.getValue(resized.id)] = 2001
        val (locked, _) = song(3, 3000)
        files.unreadable += files.uris.getValue(locked.id)
        // Over 128 KiB, so the song ID covers the last 64 KiB too, where the edit lands.
        val (edited, editedBytes) = song(4, 200_000)
        editedBytes[199_000] = (editedBytes[199_000] + 1).toByte()
        val huge = SxmicUploadSong("f".repeat(64), SxmicSyncLimits.MAX_SONG_BYTES + 1, "wav")
        script(SxmicNextAction.Upload(listOf(missing, resized, locked, edited, huge)))
        run()
        assertEquals(
            listOf(
                "skip ${missing.id.take(8)} missing",
                "skip ${resized.id.take(8)} changed",
                "skip ${locked.id.take(8)} unreadable",
                "skip ${edited.id.take(8)} changed",
                "skip ffffffff changed",
            ),
            api.calls.filter { it.startsWith("skip") },
        )
        assertEquals(
            listOf("upload ${edited.id.take(8)}"),
            api.calls.filter {
                it.startsWith("upload")
            },
            "only the edited file starts streaming",
        )
        assertTrue(api.uploaded.isEmpty(), "a changed file is aborted before its body completes")
        assertTrue(huge.id !in files.held, "a song over 2 GiB is refused without touching its file")
    }

    @Test fun aRefusedSongSendsTheRunnerBackToTheJob() {
        val (a, _) = song(1, 1000)
        script(SxmicNextAction.Upload(listOf(a)))
        api.onUpload = { SxmicOutcome.Failed(SxmicFailure.Server(SxmicErrorCode.NOT_REQUESTED, 409, false)) }
        assertIs<SxmicRunOutcome.Finished>(run())
        assertEquals(listOf("job", "upload ${a.id.take(8)}", "job"), api.calls)
        assertEquals(listOf(2_000L), sleeps, "one back-off wait before asking again")
    }

    @Test fun aBrokenWriteAsksTheJobAgainAndContinues() {
        val (a, _) = song(1, 1000)
        script(SxmicNextAction.Upload(listOf(a)), SxmicNextAction.Upload(listOf(a)))
        var first = true
        api.onUpload = {
            if (first) {
                first = false
                SxmicOutcome.Failed(SxmicFailure.Unreachable)
            } else {
                SxmicOutcome.Ok(SxmicUploadState.RECEIVED)
            }
        }
        assertIs<SxmicRunOutcome.Finished>(run())
        assertEquals(
            listOf("job", "upload ${a.id.take(8)}", "job", "upload ${a.id.take(8)}", "done ${a.id.take(8)}", "job"),
            api.calls,
        )
    }

    @Test fun aDamagedUploadIsSentAgainAFewTimesThenSkipped() {
        val (a, _) = song(1, 1000)
        repeat(4) { script(SxmicNextAction.Upload(listOf(a))) }
        api.onCompleteSong =
            { _, _ -> SxmicOutcome.Failed(SxmicFailure.Server(SxmicErrorCode.CONTENT_MISMATCH, 422, true)) }
        run()
        assertEquals(3, api.calls.count { it.startsWith("upload") })
        assertEquals(listOf("skip ${a.id.take(8)} unreadable"), api.calls.filter { it.startsWith("skip") })
    }

    @Test fun pulledVectorsAreStoredInOneBatchThenAcknowledged() {
        val message = vectorMessage()
        script(SxmicNextAction.Pull(1))
        api.pulls += SxmicOutcome.Ok(message)
        var acked: Pair<String, List<String>>? = null
        api.onAck = { checksum, ids ->
            assertEquals(1, vectors.batches, "stored before the acknowledgement")
            acked = checksum to ids
            SxmicOutcome.Ok(com.v1per.synthx.data.sxmic.AckAnswer(ids.size, ids.size))
        }
        assertIs<SxmicRunOutcome.Finished>(run())
        val id = "dbe6c9a6e4e84ffdda1fa6c965eddec882db882eeef7b344319e95d94c3c5dbb"
        assertEquals("9fb554b8cfa456fee0bc201523abd87eedd9f760cd4e8ab80cb6b78892e37ce0" to listOf(id), acked)
        assertEquals(SxmicVectorMessage.VECTOR_VERSION, vectors.rows.getValue(id).first)
        assertEquals(SxmicVectorMessage.ROW_BYTES, vectors.rows.getValue(id).second.size)
        assertEquals(listOf("job", "pull 16", "ack 1", "job"), api.calls)
    }

    @Test fun aDamagedMessageIsDroppedWholeAndPulledAgain() {
        val damaged = vectorMessage().also { it[200] = (it[200] + 1).toByte() }
        script(SxmicNextAction.Pull(1), SxmicNextAction.Pull(1))
        api.pulls += SxmicOutcome.Ok(damaged)
        api.pulls += SxmicOutcome.Ok(vectorMessage())
        run()
        assertEquals(1, vectors.batches)
        assertEquals(listOf("job", "pull 16", "job", "pull 16", "ack 1", "job"), api.calls)
    }

    @Test fun nothingToPullWaitsTheDefaultRetry() {
        script(SxmicNextAction.Pull(0))
        run()
        assertEquals(listOf(5_000L), sleeps)
    }

    @Test fun aFullDiskIsReportedAndEndsTheRun() {
        script(SxmicNextAction.Pull(1))
        api.pulls += SxmicOutcome.Ok(vectorMessage())
        vectors.failWith = SxmicVectorStorageFullException(RuntimeException("full"))
        assertEquals(SxmicRunOutcome.Reported(SxmicProblem.PHONE_STORAGE_FULL), run())
        assertTrue("report ${SxmicSyncFixtures.REQUEST_ID} phone_storage_full" in api.calls)
        assertTrue(api.calls.none { it.startsWith("ack") })
    }

    @Test fun reconcileSendsEveryHeldIdInChunksAndCompletesTheRound() {
        val held = List(450) { "%064x".format(it) }
        held.forEach { vectors.rows[it] = SxmicVectorMessage.VECTOR_VERSION to ByteArray(4) }
        vectors.rows["e".repeat(64)] = "older-version" to ByteArray(4)
        script(SxmicNextAction.Reconcile(1), SxmicNextAction.Reconcile(2))
        val sent = mutableListOf<String>()
        api.onReconcileChunk = { _, ids ->
            sent += ids
            SxmicOutcome.Ok(Unit)
        }
        api.onReconcileComplete = { round ->
            if (round ==
                1
            ) {
                SxmicOutcome.Ok(ReconcileCompleteAnswer(false, 1, 2))
            } else {
                SxmicOutcome.Ok(ReconcileCompleteAnswer(true))
            }
        }
        assertIs<SxmicRunOutcome.Finished>(run())
        assertEquals(
            listOf("job") + round(1) + "job" + round(2) + "job",
            api.calls,
        )
        assertEquals(held + held, sent, "only vectors of the current version, ascending")
    }

    @Test fun aMissingReconcileChunkIsSentAgain() {
        vectors.rows["a".repeat(64)] = SxmicVectorMessage.VECTOR_VERSION to ByteArray(4)
        script(SxmicNextAction.Reconcile(1))
        var first = true
        api.onReconcileComplete = {
            if (first) {
                first = false
                SxmicOutcome.Failed(SxmicFailure.Server(SxmicErrorCode.RECONCILE_INCOMPLETE, 409, true, listOf(0)))
            } else {
                SxmicOutcome.Ok(ReconcileCompleteAnswer(true))
            }
        }
        run()
        assertEquals(listOf("job", "held 1 0/1 1", "reconciled 1", "held 1 0/1 1", "reconciled 1", "job"), api.calls)
    }

    @Test fun anEmptyPhoneReconcilesWithOneEmptyChunk() {
        script(SxmicNextAction.Reconcile(1))
        run()
        assertTrue("held 1 0/1 0" in api.calls)
    }

    @Test fun waitSleepsWhatThePcSays() {
        script(SxmicNextAction.Wait(7))
        run()
        assertEquals(listOf(7_000L), sleeps)
    }

    @Test fun anUnknownOrIncompleteActionIsAWait() {
        assertEquals(SxmicNextAction.Wait(5), NextWire(action = "teleport").toAction(reconcileRound = 1))
        assertEquals(SxmicNextAction.Wait(5), NextWire(action = "upload").toAction(reconcileRound = 1))
        assertEquals(
            SxmicNextAction.Wait(300),
            NextWire(action = "wait", retrySeconds = 99_999).toAction(reconcileRound = 1),
        )
        assertEquals(SxmicNextAction.Reconcile(3), NextWire(action = "reconcile").toAction(reconcileRound = 3))
    }

    @Test fun aPausedJobEndsTheRun() {
        api.jobs += SxmicOutcome.Ok(job(SxmicNextAction.Wait(5), state = SxmicRequestState.PAUSED))
        assertIs<SxmicRunOutcome.Paused>(run())
    }

    @Test fun downloadModeWithNothingToPullMayDisconnect() {
        api.jobs += SxmicOutcome.Ok(job(SxmicNextAction.Wait(5), mayDisconnect = true, phase = "computing"))
        assertEquals(SxmicRunOutcome.MayDisconnect, run())
        api.jobs += SxmicOutcome.Ok(job(SxmicNextAction.Wait(5), mode = "stream", mayDisconnect = true))
        assertIs<SxmicRunOutcome.Finished>(run(), "stream mode waits instead")
    }

    @Test fun aRemovedPairingOrAForgottenJobEndsTheRun() {
        api.jobs += SxmicOutcome.Failed(SxmicFailure.Server(SxmicErrorCode.UNAUTHENTICATED, 401, false))
        assertEquals(SxmicRunOutcome.PairingLost, run())
        api.jobs += SxmicOutcome.Failed(SxmicFailure.Server(SxmicErrorCode.NOT_FOUND, 404, false))
        assertEquals(SxmicRunOutcome.JobGone, run())
    }

    @Test fun tenMinutesWithoutThePcPausesAsUnreachable() {
        repeat(100) { api.jobs += SxmicOutcome.Failed(SxmicFailure.Unreachable) }
        assertEquals(SxmicRunOutcome.PcUnreachable, run())
        assertTrue(now >= SxmicJobRunner.UNREACHABLE_LIMIT_MS, "gave up after $now ms")
        assertTrue(now < SxmicJobRunner.UNREACHABLE_LIMIT_MS + 6 * 60_000, "not much later ($now ms)")
    }

    @Test fun aPcThatGoesMissingIsReportedAndSoIsItsReturn() {
        repeat(2) { api.jobs += SxmicOutcome.Failed(SxmicFailure.Unreachable) }
        assertIs<SxmicRunOutcome.Finished>(run())
        assertEquals(listOf(true, true, false), reach)
    }

    @Test fun eightRefusedStepsInARowStopTheRun() {
        repeat(20) { api.jobs += SxmicOutcome.Failed(SxmicFailure.Server(SxmicErrorCode.BAD_REQUEST, 400, false)) }
        assertIs<SxmicRunOutcome.Stopped>(run())
        assertEquals(8, api.calls.count { it == "job" })
    }

    @Test fun aRestoreInterruptsTheRun() {
        val (a, _) = song(1, 1000)
        script(SxmicNextAction.Upload(listOf(a)))
        files.lookupThrows = true
        assertEquals(SxmicRunOutcome.Interrupted, run())
        assertEquals(listOf("job"), api.calls)
    }

    @Test fun progressCarriesCountsOnly() {
        val (a, _) = song(1, 1000)
        script(SxmicNextAction.Upload(listOf(a)))
        run()
        val first = progress.first()
        assertEquals(SxmicSyncFixtures.REQUEST_ID, first.requestId)
        assertEquals(431_073, first.bytesTotal)
        assertEquals(2, first.songsTotal)
    }

    private fun round(n: Int) = listOf("held $n 0/3 200", "held $n 1/3 200", "held $n 2/3 50", "reconciled $n")

    private fun vectorMessage(): ByteArray {
        val vectors = Json.parseToJsonElement(
            checkNotNull(javaClass.getResource("/sxmic/test-vectors.json")).readText(),
        ).jsonObject
        val hex = vectors.getValue("vector_message").jsonObject.getValue("message_hex").jsonPrimitive.content
        return ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
        "%02x".format(it)
    }

    /** The request is cancelled on the PC while a large song is being sent: the upload is not waited for. */
    @Test fun aCancelOnThePcStopsTheSongBeingSent() = runTest {
        val (a, _) = song(1, 1000)
        script(SxmicNextAction.Upload(listOf(a)))
        api.whileUploading = {
            api.jobs += SxmicOutcome.Ok(
                job(SxmicNextAction.Done, SxmicRequestState.CANCELLED).copy(reason = "pc_cancelled"),
            )
            awaitCancellation()
        }
        val outcome = assertIs<SxmicRunOutcome.Finished>(runner().run(SxmicSyncFixtures.JOB_ID))
        assertEquals(SxmicRequestState.CANCELLED, outcome.job.state)
        assertEquals("pc_cancelled", progress.last().reason)
        assertTrue(api.calls.none { it.startsWith("done") })
    }

    /** The song arrived just after the cancel: a refusal is the job's end, asked about at once, and no failure. */
    @Test fun aSongRefusedBecauseTheJobEndedEndsTheRunAtOnce() {
        val (a, _) = song(1, 1000)
        val closed = SxmicOutcome.Failed(SxmicFailure.Server(SxmicErrorCode.REQUEST_CLOSED, 409, false))
        for (late in listOf("upload", "complete")) {
            script(SxmicNextAction.Upload(listOf(a)))
            api.jobs += SxmicOutcome.Ok(job(SxmicNextAction.Done, SxmicRequestState.CANCELLED))
            api.onUpload = { if (late == "upload") closed else SxmicOutcome.Ok(SxmicUploadState.RECEIVED) }
            api.onCompleteSong = { _, _ -> closed }
            val outcome = assertIs<SxmicRunOutcome.Finished>(run(), late)
            assertEquals(SxmicRequestState.CANCELLED, outcome.job.state)
            assertEquals(emptyList(), sleeps, late)
        }
    }

    @Test fun aComputerThatRefusesAsClosedAndGoesOnAskingIsNotAskedWithoutEnd() {
        val (a, _) = song(1, 1000)
        repeat(30) { script(SxmicNextAction.Upload(listOf(a))) }
        api.onUpload = { SxmicOutcome.Failed(SxmicFailure.Server(SxmicErrorCode.REQUEST_CLOSED, 409, false)) }
        assertIs<SxmicRunOutcome.Stopped>(run())
        assertEquals(9, api.calls.count { it == "job" })
    }

    @Test fun aPauseOfComputingShowsWithWhetherSongsAreSent() {
        val (a, _) = song(1, 1000)
        api.jobs += SxmicOutcome.Ok(job(SxmicNextAction.Upload(listOf(a))).copy(computePaused = true))
        api.jobs += SxmicOutcome.Ok(job(SxmicNextAction.Wait(5)).copy(computePaused = true))
        api.jobs += SxmicOutcome.Ok(job(SxmicNextAction.Wait(5)))
        assertIs<SxmicRunOutcome.Finished>(run())
        val shown = progress.map { it.computePaused to it.sendingSongs }.distinct()
        assertEquals(listOf(true to true, true to false, false to false), shown)
    }
}
