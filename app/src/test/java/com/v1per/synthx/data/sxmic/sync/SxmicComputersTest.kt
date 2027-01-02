package com.v1per.synthx.data.sxmic.sync

import java.io.File
import com.v1per.synthx.data.sxmic.SxmicComputer
import com.v1per.synthx.data.sxmic.SxmicErrorCode
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicPairing
import com.v1per.synthx.data.sxmic.SxmicPermissionCheck
import com.v1per.synthx.data.sxmic.SxmicPing
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures.LAPTOP
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures.PAIRING
import com.v1per.synthx.ui.testing.TestTimeouts
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.After
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Several saved computers in one session: which one is chosen, that it stays, and what blocks a change. */
@OptIn(ExperimentalCoroutinesApi::class)
class SxmicComputersTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm()

    @get:Rule
    val folder = TemporaryFolder()

    private val scheduler = TestCoroutineScheduler()
    private val dispatcher = UnconfinedTestDispatcher(scheduler)
    private val scope = CoroutineScope(dispatcher)
    private val api = FakeSyncApi()
    private val apis = mutableListOf<SxmicPairing>()

    /** The PC was used last, the laptop before it. */
    private val store = FakeComputerStore(
        SxmicComputer(LAPTOP, "Example laptop", lastUsedMillis = 1_000L),
        SxmicComputer(PAIRING, "Example PC", lastUsedMillis = 2_000L),
    )

    /** How long each computer takes to answer; one that is missing is off. */
    private val up = mutableMapOf(PAIRING.computerId to 0L, LAPTOP.computerId to 0L)
    private val service = FakePairingService().apply {
        identifyResult = { endpoint, pinned ->
            val id = listOf(PAIRING, LAPTOP).first { it.endpoint == endpoint }.computerId
            val wait = up[id]
            delay(wait ?: CONNECT_TIMEOUT_MS)
            if (wait == null) SxmicOutcome.Failed(SxmicFailure.Unreachable) else SxmicOutcome.Ok(checkNotNull(pinned))
        }
        pingResult = { pairing ->
            if (pairing.computerId in up) {
                SxmicOutcome.Ok(SxmicPing(10, computerName = names[pairing.computerId]))
            } else {
                SxmicOutcome.Failed(SxmicFailure.Unreachable)
            }
        }
    }
    private val names = mutableMapOf(PAIRING.computerId to "Example PC", LAPTOP.computerId to "Example laptop")
    private var now = 100_000L
    private val session by lazy {
        SxmicSession(
            store,
            SxmicJobStore(folder.root),
            service,
            SxmicPermissionCheck(36) { true },
            scope,
            dispatcher,
            {
                apis += it()
                api
            },
            clock = { now },
            cancelStore = SxmicCancelStore(folder.root),
            keptPlays = SxmicKeptPlaysStore(File(folder.root, SxmicKeptPlaysStore.DIRECTORY)),
            playHistory = FakeHistoryStore(),
        )
    }

    private val current get() = session.state.value.pairing?.computerId
    private val link get() = session.state.value.link

    @After fun tearDown() = scope.cancel()

    private fun enter() = runBlocking { session.enterPage() }

    private fun visible() = session.acquire(SxmicSession.Holder.PAGE)

    private fun jobOf(pairing: SxmicPairing) =
        SxmicJobState(pairing.deviceId, SxmicSyncFixtures.REQUEST_ID, SxmicSyncFixtures.JOB_ID, "transfer")

    private val unauthenticated = SxmicOutcome.Failed(SxmicFailure.Server(SxmicErrorCode.UNAUTHENTICATED, 401, false))

    @Test fun theLastUsedComputerWinsWhenBothAnswer() {
        enter()
        val hold = visible()
        assertEquals(PAIRING.computerId, current)
        assertEquals(SxmicLink.CONNECTED, link)
        assertEquals(2, service.identified.size, "both are checked at the same time")
        assertTrue(service.identified.all { it.second != null }, "each pinned to its own certificate")
        hold.release()
    }

    @Test fun aFasterComputerWaitsAMomentForTheLastUsedOne() {
        up[PAIRING.computerId] = 900L
        enter()
        val hold = visible()
        scheduler.advanceTimeBy(899)
        assertTrue(session.state.value.choosing)
        assertEquals(0, service.pings)
        scheduler.advanceTimeBy(2)
        assertEquals(PAIRING.computerId, current)
        assertEquals(SxmicLink.CONNECTED, link)
        hold.release()
    }

    @Test fun aLastUsedComputerThatIsOffIsNotWaitedForLongerThanThat() {
        up.remove(PAIRING.computerId)
        enter()
        val hold = visible()
        scheduler.advanceTimeBy(SxmicComputerPicker.GRACE_MS - 1)
        assertTrue(session.state.value.choosing)
        scheduler.advanceTimeBy(2)
        assertEquals(LAPTOP.computerId, current)
        assertEquals(SxmicLink.CONNECTED, link)
        assertEquals("192.168.50.21", service.pinged.first().host, "the PC is never sent a key")
        hold.release()
    }

    @Test fun whenNoneAnswersTheLastUsedShowsOfflineAndAllAreCheckedUntilOneAnswers() {
        up.clear()
        enter()
        val hold = visible()
        scheduler.advanceTimeBy(CONNECT_TIMEOUT_MS + 1)
        assertEquals(PAIRING.computerId, current)
        assertEquals(SxmicLink.NOT_REACHABLE, link)
        assertTrue(session.state.value.choosing)
        up[LAPTOP.computerId] = 0L
        scheduler.advanceTimeBy(60_000)
        assertEquals(LAPTOP.computerId, current)
        assertEquals(SxmicLink.CONNECTED, link)
        hold.release()
    }

    @Test fun onceConnectedItNeverMovesToAnotherComputer() {
        enter()
        val hold = visible()
        val asked = service.identified.size
        up.remove(PAIRING.computerId)
        scheduler.advanceTimeBy(600_000)
        assertEquals(PAIRING.computerId, current)
        assertEquals(SxmicLink.NOT_REACHABLE, link)
        assertEquals(asked, service.identified.size, "nothing looks for another computer")
        assertTrue(service.pinged.all { it == PAIRING.endpoint })
        up[PAIRING.computerId] = 0L
        scheduler.advanceTimeBy(60_000)
        assertEquals(SxmicLink.CONNECTED, link)
        hold.release()
    }

    @Test fun aTappedComputerStaysEvenOffline() {
        up.remove(LAPTOP.computerId)
        enter()
        val hold = visible()
        assertTrue(session.select(LAPTOP.computerId))
        scheduler.advanceTimeBy(600_000)
        assertEquals(LAPTOP.computerId, current)
        assertEquals(SxmicLink.NOT_REACHABLE, link)
        hold.release()
    }

    @Test fun aTapEndsTheAutomaticChoice() {
        up.clear()
        enter()
        val hold = visible()
        scheduler.advanceTimeBy(CONNECT_TIMEOUT_MS + 1)
        assertTrue(session.select(PAIRING.computerId))
        up[LAPTOP.computerId] = 0L
        scheduler.advanceTimeBy(600_000)
        assertEquals(PAIRING.computerId, current)
        hold.release()
    }

    @Test fun hidingAndShowingThePageKeepsTheComputer() {
        up.remove(PAIRING.computerId)
        enter()
        val hold = visible()
        scheduler.advanceTimeBy(3_000)
        assertEquals(LAPTOP.computerId, current)
        hold.release()
        up[PAIRING.computerId] = 0L
        val again = visible()
        scheduler.advanceTimeBy(60_000)
        assertEquals(LAPTOP.computerId, current)
        again.release()
    }

    @Test fun aRecreatedPageKeepsItsComputerEvenInANewProcess() {
        runBlocking { session.restorePage(LAPTOP.computerId) }
        val hold = visible()
        assertEquals(LAPTOP.computerId, current)
        assertEquals(0, service.identified.size)
        hold.release()
    }

    @Test fun enteringDuringATransferUsesItsComputer() {
        SxmicJobStore(folder.root).save(jobOf(LAPTOP).copy(lastPause = "user_stop"))
        enter()
        val hold = visible()
        assertEquals(LAPTOP.computerId, current)
        assertEquals(0, service.identified.size, "no automatic choice")
        assertEquals(SxmicLock.TRANSFER, session.lockNow())
        assertFalse(session.select(PAIRING.computerId))
        assertEquals(LAPTOP.computerId, current)
        hold.release()
    }

    @Test fun everyKindOfWorkLocksTheComputerAndItsEndUnlocksIt() = runBlocking {
        enter()
        assertNull(session.lockNow())
        session.storedJob.save(jobOf(PAIRING))
        assertEquals(SxmicLock.TRANSFER, session.lockNow())
        session.storedJob.clear()
        session.setServiceRunning(true)
        assertEquals(SxmicLock.TRANSFER, session.lockNow())
        session.setServiceRunning(false)
        assertNull(session.lockNow())

        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        session.work.startMetadataSend("r_1") {
            release.await()
            SxmicMetadataSendState.Closed("r_1")
        }
        assertEquals(SxmicLock.WORK, session.lockNow())
        assertFalse(session.select(LAPTOP.computerId))
        release.complete(Unit)
        assertNull(session.lockNow())

        val plays = kotlinx.coroutines.CompletableDeferred<Unit>()
        session.work.startHistoryRun("r_2") {
            plays.await()
            SxmicHistoryRunState.Closed("r_2")
        }
        assertEquals(SxmicLock.WORK, session.lockNow())
        plays.complete(Unit)
        assertTrue(session.select(LAPTOP.computerId))
    }

    @Test fun aJobIsDroppedOnlyWhenItsComputerIsGone() {
        val jobs = SxmicJobStore(folder.root)
        jobs.save(jobOf(PAIRING).copy(deviceId = "d_SomeOtherOne"))
        store.locked = 1
        enter()
        assertNotNull(jobs.load(), "its computer may be the one that cannot be read now")
        store.locked = 0
        enter()
        assertNull(jobs.load())
    }

    @Test fun cancellingTellsTheJobsOwnComputer() = runBlocking {
        enter()
        val hold = visible()
        session.storedJob.save(jobOf(LAPTOP))
        apis.clear()
        session.cancelJob()
        assertNull(session.storedJob.current.value)
        assertEquals(listOf(LAPTOP.computerId), apis.map { it.computerId })
        assertEquals("cancel ${SxmicSyncFixtures.REQUEST_ID}", api.calls.first())
        assertTrue(api.calls.none { it.startsWith("pause") })
        hold.release()
    }

    @Test fun anOwedPauseGoesToTheJobsOwnComputer() = runBlocking {
        enter()
        session.storedJob.save(jobOf(LAPTOP).copy(lastPause = "user_stop", pauseReported = false))
        apis.clear()
        assertTrue(session.reportOwedPause())
        assertEquals(listOf(LAPTOP.computerId), apis.map { it.computerId })
    }

    @Test fun a401ForgetsOnlyThatComputerAndSelectsNoOther() {
        service.pingResult =
            { if (it.computerId == PAIRING.computerId) unauthenticated else SxmicOutcome.Ok(SxmicPing(10)) }
        enter()
        val hold = visible()
        assertEquals(listOf(LAPTOP.computerId), store.saved.keys.toList())
        assertEquals("Example PC", session.state.value.removedOnPc?.name)
        scheduler.advanceTimeBy(60_000)
        assertNull(current)
        assertTrue(session.select(LAPTOP.computerId))
        assertEquals(SxmicLink.CONNECTED, link)
        hold.release()
    }

    @Test fun anotherSavedComputerAtTheAddressIsOfflineAndAStrangerIsAWarning() {
        enter()
        val hold = visible()
        service.pingResult = { SxmicOutcome.Failed(SxmicFailure.IdentityChanged(LAPTOP.computerId)) }
        session.pingSoon()
        assertEquals(SxmicLink.NOT_REACHABLE, link)
        service.pingResult = { SxmicOutcome.Failed(SxmicFailure.IdentityChanged("f".repeat(64))) }
        session.pingSoon()
        assertEquals(SxmicLink.IDENTITY_CHANGED, link)
        assertEquals(2, store.saved.size)
        hold.release()
    }

    /** The computer answers the held ping with 401 as it removes the phone: that is no "removed there" news. */
    @Test fun unpairingForgetsLocallyWhateverHappensAndKeepsTheOthers() = runBlocking {
        enter()
        val hold = visible()
        service.unpairResult = {
            service.pingResult = { unauthenticated }
            session.pingSoon()
            delay(100)
            SxmicOutcome.Failed(SxmicFailure.Unreachable)
        }
        val answer = scope.async { session.unpair(PAIRING.computerId) }
        scheduler.advanceTimeBy(101)
        assertEquals(SxmicOutcome.Failed(SxmicFailure.Unreachable), answer.await())
        assertEquals(listOf(LAPTOP.computerId), store.saved.keys.toList())
        assertNull(session.state.value.removedOnPc)
        scheduler.advanceTimeBy(60_000)
        assertNull(current, "no other computer takes its place")
        hold.release()
    }

    @Test fun theNameAndTheLastUseFollowAuthenticatedConnections() {
        enter()
        val hold = visible()
        assertEquals(100_000L, store.saved.getValue(PAIRING.computerId).lastUsedMillis)
        assertEquals(1_000L, store.saved.getValue(LAPTOP.computerId).lastUsedMillis, "being there is not being used")
        scheduler.advanceTimeBy(5_001)
        assertEquals(1, store.notes, "not written with every heartbeat")
        names[PAIRING.computerId] = "Renamed"
        session.pingSoon()
        assertEquals("Renamed", store.saved.getValue(PAIRING.computerId).name)
        now += 61_000
        session.pingSoon()
        assertEquals(now, store.saved.getValue(PAIRING.computerId).lastUsedMillis)
        session.select(LAPTOP.computerId)
        assertEquals(LAPTOP.computerId, session.computers.list.value.byLastUse.first().id)
        hold.release()
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 10_000L
    }
}
