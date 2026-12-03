package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.sxmic.SxmicErrorCode
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicPermissionCheck
import com.v1per.synthx.data.sxmic.SxmicPing
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import com.v1per.synthx.ui.testing.TestTimeouts
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.After
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** One heartbeat per process, held by the page and the job; the open request it publishes. */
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
    private val store = FakePairingStore(SxmicSyncFixtures.PAIRING)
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
            { FakeSyncApi() },
        )
    }

    @After fun tearDown() = scope.cancel()

    @Test fun twoHoldersShareOneLoopThatStopsWithTheLast() {
        val page = session.acquire(SxmicSession.Holder.PAGE)
        assertEquals(1, service.pings)
        val job = session.acquire(SxmicSession.Holder.JOB)
        assertEquals(1, service.pings, "a second holder adds no second loop")
        scheduler.advanceTimeBy(10_001)
        assertEquals(2, service.pings)
        page.release()
        scheduler.advanceTimeBy(10_001)
        assertEquals(3, service.pings, "the job still holds it")
        job.release()
        scheduler.advanceTimeBy(60_000)
        assertEquals(3, service.pings)
        assertFailsWith<IllegalStateException> { job.release() }
    }

    @Test fun pingSoonSendsTheNextHeartbeatAtOnce() {
        val hold = session.acquire(SxmicSession.Holder.PAGE)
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
        assertNull(jobs.load(SxmicSyncFixtures.DEVICE_ID))
        assertTrue(session.state.value.removedOnPc)
        scheduler.advanceTimeBy(60_000)
        assertEquals(1, service.pings, "no pairing, no heartbeat")
        hold.release()
    }

    @Test fun withoutThePermissionNothingIsSent() {
        granted = false
        val hold = session.acquire(SxmicSession.Holder.JOB)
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
            )
        owing.saveJob(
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
