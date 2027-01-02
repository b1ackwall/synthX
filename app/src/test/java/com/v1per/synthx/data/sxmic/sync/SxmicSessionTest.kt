package com.v1per.synthx.data.sxmic.sync

import java.io.File
import com.v1per.synthx.data.sxmic.SxmicComputer
import com.v1per.synthx.data.sxmic.SxmicErrorCode
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicPermissionCheck
import com.v1per.synthx.data.sxmic.LibraryFingerprintWire
import com.v1per.synthx.data.sxmic.SxmicPing
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import com.v1per.synthx.ui.testing.TestTimeouts
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.After
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** One heartbeat per process, held only while synthX is on screen and re-sent as each answer arrives; its open request. */
@OptIn(ExperimentalCoroutinesApi::class)
class SxmicSessionTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm()

    @get:Rule
    val folder = TemporaryFolder()

    private val scheduler = TestCoroutineScheduler()
    private val dispatcher = UnconfinedTestDispatcher(scheduler)
    private val scope = CoroutineScope(dispatcher)
    private val service = FakePairingService()
    private val store = FakeComputerStore(SxmicComputer(SxmicSyncFixtures.PAIRING))
    private var granted = true
    private val session by lazy {
        SxmicSession(
            store,
            SxmicJobStore(folder.root),
            service,
            SxmicPermissionCheck(37) {
                granted
            },
            scope,
            dispatcher,
            { api },
            library = {
                fingerprints++
                computing()
                fingerprint
            },
            cancelStore = SxmicCancelStore(folder.root),
            keptPlays = SxmicKeptPlaysStore(File(folder.root, SxmicKeptPlaysStore.DIRECTORY)),
            playHistory = FakeHistoryStore(),
        ).also { runBlocking { it.restorePage(SxmicSyncFixtures.PAIRING.computerId) } }
    }
    private val api = FakeSyncApi()
    private var fingerprints = 0
    private var computing: suspend () -> Unit = {}
    private var fingerprint: LibraryFingerprintWire? = LibraryFingerprintWire(1, "a".repeat(64))

    @After fun tearDown() = scope.cancel()

    @Test fun onlyTheAppAndThePageHoldTheHeartbeat() {
        assertEquals(listOf(SxmicSession.Holder.APP, SxmicSession.Holder.PAGE), SxmicSession.Holder.entries)
    }

    @Test fun twoHoldsShareOneLoopThatStopsWithTheLast() {
        val first = session.acquire(SxmicSession.Holder.PAGE)
        assertEquals(1, service.pings)
        val second = session.acquire(SxmicSession.Holder.PAGE)
        assertEquals(1, service.pings, "a second hold adds no second loop")
        first.release()
        scheduler.advanceTimeBy(1_001)
        assertEquals(2, service.pings, "the other hold still runs it")
        second.release()
        scheduler.advanceTimeBy(60_000)
        assertEquals(2, service.pings)
        assertFailsWith<IllegalStateException> { second.release() }
    }

    /** The PC holds each ping; the next goes out as soon as an answer arrives, but never within 1 s of the last. */
    @Test fun theNextPingFollowsAnAnswerAtOnceButNotInATightLoop() {
        val hold = session.acquire(SxmicSession.Holder.PAGE)
        assertEquals(1, service.pings)
        scheduler.advanceTimeBy(SxmicSession.MIN_PING_GAP_MS - 1)
        assertEquals(1, service.pings, "a PC that answers at once is not pinged in a tight loop")
        scheduler.advanceTimeBy(2)
        assertEquals(2, service.pings)

        val held = CompletableDeferred<Unit>()
        service.hold = { held.await() }
        scheduler.advanceTimeBy(SxmicSession.MIN_PING_GAP_MS)
        assertEquals(3, service.pings)
        scheduler.advanceTimeBy(20_000)
        assertEquals(3, service.pings, "held on the PC")
        service.hold = {}
        held.complete(Unit)
        assertEquals(4, service.pings, "answered after more than 1 s: the next ping goes out at once")
        hold.release()
    }

    @Test fun afterAFailedPingTheVisiblePageTriesEveryThreeSeconds() {
        service.pingResult = { SxmicOutcome.Failed(SxmicFailure.Unreachable) }
        val hold = session.acquire(SxmicSession.Holder.PAGE)
        scheduler.advanceTimeBy(2_999)
        assertEquals(1, service.pings)
        scheduler.advanceTimeBy(2)
        assertEquals(2, service.pings)
        scheduler.advanceTimeBy(300_000)
        assertEquals(102, service.pings)
        hold.release()
    }

    /** pingSoon gives up a held ping and sends a new one at once (the PC answers the older itself). */
    @Test fun pingSoonReplacesAHeldPing() {
        service.hold = { awaitCancellation() }
        val hold = session.acquire(SxmicSession.Holder.PAGE)
        assertEquals(1, service.pings)
        session.pingSoon()
        assertEquals(2, service.pings)
        hold.release()
    }

    @Test fun theOpenRequestIsPublishedAndUnknownKindsAreIgnored() {
        val unknown = SxmicSyncFixtures.request(kind = SxmicRequestKind.UNKNOWN, id = "r_AAAAAAAAAAAA")
        val transfer = SxmicSyncFixtures.request()
        service.pingResult = { SxmicOutcome.Ok(SxmicPing(10, listOf(unknown, transfer))) }
        val hold = session.acquire(SxmicSession.Holder.PAGE)
        assertEquals(transfer, session.state.value.openRequest)
        service.pingResult = { SxmicOutcome.Ok(SxmicPing(10, listOf(unknown))) }
        session.pingSoon()
        assertNull(session.state.value.openRequest)
        hold.release()
    }

    private fun check(id: String) = SxmicSyncFixtures.request(kind = SxmicRequestKind.LIBRARY_CHECK, id = id)

    /** PROTOCOL.md 7.18: answered once however often the PC repeats it, and nothing of it reaches the page. */
    @Test fun aLibraryCheckIsAnsweredOnceAndNeverShown() {
        service.pingResult = { SxmicOutcome.Ok(SxmicPing(10, listOf(check("r_AAAAAAAAAAAA")))) }
        val hold = session.acquire(SxmicSession.Holder.PAGE)
        assertNull(session.state.value.openRequest)
        assertNull(session.work.metadataSend.value)
        session.pingSoon()
        assertEquals(listOf("library check r_AAAAAAAAAAAA"), api.calls)
        assertEquals(1, fingerprints)
        service.pingResult = { SxmicOutcome.Ok(SxmicPing(10, listOf(check("r_BBBBBBBBBBBB")))) }
        session.pingSoon()
        assertEquals(listOf("r_AAAAAAAAAAAA", "r_BBBBBBBBBBBB"), api.checks.map { it.first })
        assertEquals(setOf(fingerprint), api.checks.map { it.second }.toSet())
        hold.release()
    }

    /** The heartbeat goes on while the fingerprint is computed, so the user's request is not held back. */
    @Test fun aRequestArrivesWhileALibraryCheckIsComputed() {
        computing = { awaitCancellation() }
        service.pingResult = { SxmicOutcome.Ok(SxmicPing(10, listOf(check("r_AAAAAAAAAAAA")))) }
        val hold = session.acquire(SxmicSession.Holder.PAGE)
        assertEquals(1, fingerprints)
        val metadata = SxmicSyncFixtures.request(kind = SxmicRequestKind.METADATA)
        service.pingResult = { SxmicOutcome.Ok(SxmicPing(10, listOf(metadata))) }
        session.pingSoon()
        assertEquals(metadata, session.state.value.openRequest)
        assertEquals(emptyList(), api.calls)
        hold.release()
    }

    @Test fun aFingerprintThatCannotBeReadIsNotSent() {
        fingerprint = null
        service.pingResult = { SxmicOutcome.Ok(SxmicPing(10, listOf(check("r_AAAAAAAAAAAA")))) }
        val hold = session.acquire(SxmicSession.Holder.PAGE)
        assertEquals(1, fingerprints)
        assertEquals(emptyList(), api.calls)
        hold.release()
    }

    @Test fun a401ForgetsThePairingAndItsJobButNotTheVectors() {
        val jobs = SxmicJobStore(folder.root)
        jobs.save(
            SxmicJobState(
                SxmicSyncFixtures.DEVICE_ID,
                SxmicSyncFixtures.REQUEST_ID,
                SxmicSyncFixtures.JOB_ID,
                "transfer",
            ),
        )
        service.pingResult = { SxmicOutcome.Failed(SxmicFailure.Server(SxmicErrorCode.UNAUTHENTICATED, 401, false)) }
        val hold = session.acquire(SxmicSession.Holder.PAGE)
        assertNull(store.pairing)
        assertNull(jobs.load())
        assertEquals(SxmicSyncFixtures.PAIRING.computerId, session.state.value.removedOnPc?.id)
        scheduler.advanceTimeBy(60_000)
        assertEquals(1, service.pings, "no pairing, no heartbeat")
        hold.release()
    }

    @Test fun withoutThePermissionNothingIsSent() {
        granted = false
        val hold = session.acquire(SxmicSession.Holder.PAGE)
        assertEquals(0, service.pings)
        assertEquals(SxmicLink.PERMISSION_NEEDED, session.state.value.link)
        hold.release()
    }

    @Test fun anOwedPauseIsSentOnceAndThenSettled() = kotlinx.coroutines.test.runTest(dispatcher) {
        val api = FakeSyncApi()
        val owing =
            SxmicSession(
                store,
                SxmicJobStore(folder.root),
                service,
                SxmicPermissionCheck(36) {
                    true
                },
                scope,
                dispatcher,
                { api },
                cancelStore = SxmicCancelStore(folder.root),
                keptPlays = SxmicKeptPlaysStore(File(folder.root, SxmicKeptPlaysStore.DIRECTORY)),
                playHistory = FakeHistoryStore(),
            )
        owing.storedJob.save(
            SxmicJobState(
                SxmicSyncFixtures.DEVICE_ID,
                SxmicSyncFixtures.REQUEST_ID,
                SxmicSyncFixtures.JOB_ID,
                "transfer",
                lastPause = "user_stop",
                pauseReported = false,
            ),
        )
        api.onPause = { SxmicOutcome.Failed(SxmicFailure.Unreachable) }
        assertEquals(false, owing.reportOwedPause())
        api.onPause = { SxmicOutcome.Failed(SxmicFailure.Server(SxmicErrorCode.REQUEST_CLOSED, 409, false)) }
        assertEquals(true, owing.reportOwedPause(), "a request that can no longer be paused owes nothing")
        assertEquals(true, owing.reportOwedPause())
        assertEquals(2, api.calls.count { it == "pause ${SxmicSyncFixtures.REQUEST_ID} user_stop" })
    }
}
