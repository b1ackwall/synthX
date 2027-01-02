package com.v1per.synthx.data.sxmic.sync

import java.io.File
import com.v1per.synthx.data.sxmic.SxmicComputer
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicPermissionCheck
import com.v1per.synthx.data.sxmic.SxmicPing
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures.LAPTOP
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures.PAIRING
import com.v1per.synthx.ui.testing.TestTimeouts
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.currentTime
import org.junit.After
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** When the app connects and to which computer, and how often it tries one that does not answer. */
@OptIn(ExperimentalCoroutinesApi::class)
class SxmicAppConnectionTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm()

    @get:Rule
    val folder = TemporaryFolder()

    private val scheduler = TestCoroutineScheduler()
    private val dispatcher = UnconfinedTestDispatcher(scheduler)
    private val scope = CoroutineScope(dispatcher)
    private val store = FakeComputerStore(
        SxmicComputer(LAPTOP, "Example laptop", lastUsedMillis = 1_000L),
        SxmicComputer(PAIRING, "Example PC", lastUsedMillis = 2_000L),
    )
    private val up = mutableSetOf(PAIRING.computerId, LAPTOP.computerId)
    private val tries = mutableListOf<Long>()
    private var granted = true
    private val service = FakePairingService().apply {
        identifyResult = { endpoint, pinned ->
            val id = listOf(PAIRING, LAPTOP).first { it.endpoint == endpoint }.computerId
            if (id in up) SxmicOutcome.Ok(checkNotNull(pinned)) else SxmicOutcome.Failed(SxmicFailure.Unreachable)
        }
        pingResult = { pairing ->
            tries += scheduler.currentTime
            if (pairing.computerId in up) {
                SxmicOutcome.Ok(SxmicPing(10))
            } else {
                SxmicOutcome.Failed(SxmicFailure.Unreachable)
            }
        }
    }

    private fun session(enabled: Boolean = true) = SxmicSession(
        store,
        SxmicJobStore(folder.root),
        service,
        SxmicPermissionCheck(37) { granted },
        scope,
        dispatcher,
        { FakeSyncApi() },
        clock = { 100_000L + scheduler.currentTime },
        enabled = enabled,
        cancelStore = SxmicCancelStore(folder.root),
        keptPlays = SxmicKeptPlaysStore(File(folder.root, SxmicKeptPlaysStore.DIRECTORY)),
        playHistory = FakeHistoryStore(),
    )

    private fun SxmicSession.appears(): SxmicHold {
        runBlocking { startApp() }
        return acquire(SxmicSession.Holder.APP)
    }

    private val SxmicSession.current get() = state.value.pairing?.computerId

    @After fun tearDown() = scope.cancel()

    @Test fun theAppConnectsToTheLastUsedComputerAsItStarts() {
        val session = session()
        session.appears()
        assertEquals(PAIRING.computerId, session.current)
        assertEquals(SxmicLink.CONNECTED, session.state.value.link)
    }

    @Test fun comingBackDoesNotChooseAgain() {
        up -= PAIRING.computerId
        val session = session()
        session.appears().release()
        assertEquals(LAPTOP.computerId, session.current)
        val looked = service.identified.size
        up += PAIRING.computerId
        up -= LAPTOP.computerId
        val hold = session.appears()
        scheduler.advanceTimeBy(300_000)
        assertEquals(LAPTOP.computerId, session.current, "it neither chooses again nor jumps")
        assertEquals(looked, service.identified.size)
        hold.release()

        val restarted = session()
        restarted.appears()
        assertEquals(PAIRING.computerId, restarted.current, "a new process does")
    }

    @Test fun aTappedComputerStaysAcrossLeavingAndComingBack() {
        val session = session()
        val hold = session.appears()
        up -= LAPTOP.computerId
        session.select(LAPTOP.computerId)
        hold.release()
        session.appears()
        scheduler.advanceTimeBy(300_000)
        assertEquals(LAPTOP.computerId, session.current)
    }

    /** The held ping goes on: neither the choice nor the page's own hold replaces it. */
    @Test fun enteringThePageWhileConnectedChangesNothing() {
        val session = session()
        session.appears()
        service.hold = { awaitCancellation() }
        scheduler.advanceTimeBy(1_001)
        val pings = service.pings
        val looked = service.identified.size
        runBlocking { session.enterPage() }
        session.acquire(SxmicSession.Holder.PAGE)
        scheduler.advanceTimeBy(20_000)
        assertEquals(pings, service.pings)
        assertEquals(looked, service.identified.size)
        assertEquals(SxmicLink.CONNECTED, session.state.value.link)
    }

    @Test fun enteringThePageWhileDisconnectedChoosesAgain() {
        val session = session()
        session.appears()
        up -= PAIRING.computerId
        scheduler.advanceTimeBy(5_000)
        assertEquals(SxmicLink.NOT_REACHABLE, session.state.value.link)
        runBlocking { session.enterPage() }
        scheduler.advanceTimeBy(5_000)
        assertEquals(LAPTOP.computerId, session.current)
    }

    @Test fun aRecreatedPageLeavesTheAppsChoiceAlone() {
        val session = session()
        session.appears()
        runBlocking { session.restorePage(LAPTOP.computerId) }
        assertEquals(PAIRING.computerId, session.current)
    }

    @Test fun theWaitsGrowToAMinuteAndStayThere() {
        val session = session()
        session.appears()
        up.clear()
        tries.clear()
        session.pingSoon()
        scheduler.advanceTimeBy(300_000)
        assertEquals(listOf(0L, 3L, 9L, 21L, 45L, 93L, 153L, 213L, 273L), tries.map { it / 1_000 })
    }

    /** The same waits while no computer has answered at all. */
    @Test fun theAutomaticChoiceSlowsDownToo() {
        up.clear()
        val session = session()
        val hold = session.appears()
        scheduler.advanceTimeBy(100_000)
        assertEquals(6 * 2, service.identified.size, "both computers at 0, 3, 9, 21, 45 and 93 s")
        hold.release()
    }

    @Test fun whatMayHaveHelpedStartsTheWaitsAgain() {
        val session = session()
        var hold = session.appears()
        up.clear()
        val again = mapOf<String, () -> Unit>(
            "the network changed" to { session.retrySoon() },
            "a tapped computer" to { session.select(PAIRING.computerId) },
            "synthX is back on screen" to {
                hold.release()
                hold = session.appears()
            },
        )
        for ((why, action) in again) {
            scheduler.advanceTimeBy(100_000)
            tries.clear()
            val start = scheduler.currentTime
            action()
            scheduler.advanceTimeBy(10_000)
            assertEquals(listOf(0L, 3L, 9L), tries.map { (it - start) / 1_000 }, why)
        }
    }

    @Test fun theVisiblePageKeepsTheShortestWait() {
        val session = session()
        session.appears()
        up.clear()
        scheduler.advanceTimeBy(100_000)
        val page = session.acquire(SxmicSession.Holder.PAGE)
        tries.clear()
        val start = scheduler.currentTime
        scheduler.advanceTimeBy(60_000)
        assertEquals((3L..57L step 3).toList(), tries.map { (it - start) / 1_000 }, "the first came at once")
        page.release()
        tries.clear()
        scheduler.advanceTimeBy(100_000)
        assertEquals(6, tries.size, "it slows down again without the page")
    }

    @Test fun aRetryNeverCutsAPingInFlight() {
        val session = session()
        service.hold = { awaitCancellation() }
        session.appears()
        session.retrySoon()
        scheduler.advanceTimeBy(20_000)
        assertEquals(1, service.pings)
    }

    @Test fun withoutThePermissionNothingIsSentUntilItIsGranted() {
        granted = false
        val session = session()
        session.appears()
        scheduler.advanceTimeBy(300_000)
        assertEquals(0, service.pings + service.identified.size)
        assertEquals(SxmicLink.PERMISSION_NEEDED, session.state.value.link)
        granted = true
        scheduler.advanceTimeBy(60_001)
        assertEquals(SxmicLink.CONNECTED, session.state.value.link, "found without a wake, however it was granted")
    }

    @Test fun aBuildThatIsNotEnabledNeverConnects() {
        val session = session(enabled = false)
        val hold = session.appears()
        session.acquire(SxmicSession.Holder.PAGE)
        session.pingSoon()
        scheduler.advanceTimeBy(300_000)
        assertEquals(0, service.pings + service.identified.size)
        assertNull(session.state.value.lastContactMillis)
        hold.release()
    }
}
