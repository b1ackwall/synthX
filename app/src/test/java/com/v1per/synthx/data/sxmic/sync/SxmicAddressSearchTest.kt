package com.v1per.synthx.data.sxmic.sync

import java.io.File
import com.v1per.synthx.data.sxmic.SxmicComputer
import com.v1per.synthx.data.sxmic.SxmicEndpoint
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicPairing
import com.v1per.synthx.data.sxmic.SxmicPermissionCheck
import com.v1per.synthx.data.sxmic.SxmicPing
import com.v1per.synthx.data.sxmic.sxmicComputerId
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures.LAPTOP
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures.PAIRING
import com.v1per.synthx.ui.testing.TestTimeouts
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
import kotlin.test.assertTrue

/** Finding a saved computer at a new address: what it takes to be believed, when it is searched for, and no jumping. */
@OptIn(ExperimentalCoroutinesApi::class)
class SxmicAddressSearchTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm()

    @get:Rule
    val folder = TemporaryFolder()

    private val scheduler = TestCoroutineScheduler()
    private val dispatcher = UnconfinedTestDispatcher(scheduler)
    private val scope = CoroutineScope(dispatcher)
    private val discovery = FakeDiscovery()
    private var granted = true

    /** The PC was used last, the laptop before it. */
    private val store = FakeComputerStore(
        SxmicComputer(LAPTOP, "Example laptop", lastUsedMillis = 1_000L),
        SxmicComputer(PAIRING, "Example PC", lastUsedMillis = 2_000L),
    )

    /** Which certificate answers at which address; nobody answers anywhere else. */
    private val network = mutableMapOf(PAIRING.endpoint to PAIRING.fingerprint, LAPTOP.endpoint to LAPTOP.fingerprint)
    private val moved = SxmicEndpoint("192.168.50.77", 9000)

    /** How long the check of [moved] takes. */
    private var checkMillis = 0L
    private val service = FakePairingService().apply {
        identifyResult = { endpoint, pinned ->
            if (endpoint == moved) delay(checkMillis)
            answer(endpoint, checkNotNull(pinned))
        }
        pingResult = { pairing ->
            when (val there = answer(pairing.endpoint, pairing.fingerprint)) {
                is SxmicOutcome.Ok -> SxmicOutcome.Ok(SxmicPing(10))
                is SxmicOutcome.Failed -> there
            }
        }
    }

    private fun answer(endpoint: SxmicEndpoint, pinned: ByteArray): SxmicOutcome<ByteArray> {
        val there = network[endpoint] ?: return SxmicOutcome.Failed(SxmicFailure.Unreachable)
        if (there.contentEquals(pinned)) return SxmicOutcome.Ok(there)
        return SxmicOutcome.Failed(SxmicFailure.IdentityChanged(sxmicComputerId(there)))
    }

    private val apis = mutableListOf<() -> SxmicPairing>()

    private fun newSession(enabled: Boolean = true) = SxmicSession(
        store,
        SxmicJobStore(folder.root),
        service,
        SxmicPermissionCheck(37) { granted },
        scope,
        dispatcher,
        {
            apis += it
            FakeSyncApi()
        },
        clock = { 100_000L + scheduler.currentTime },
        enabled = enabled,
        cancelStore = SxmicCancelStore(folder.root),
        keptPlays = SxmicKeptPlaysStore(File(folder.root, SxmicKeptPlaysStore.DIRECTORY)),
        playHistory = FakeHistoryStore(),
        discovery = discovery,
    )

    private val session by lazy { newSession() }

    private val current get() = session.state.value.pairing
    private val link get() = session.state.value.link

    private fun saved(pairing: SxmicPairing) = store.saved.getValue(pairing.computerId).pairing.endpoint

    @After fun tearDown() = scope.cancel()

    /** synthX is on screen until the returned scope is cancelled. */
    private fun appears(session: SxmicSession = this.session): CoroutineScope {
        runBlocking { session.startApp() }
        return CoroutineScope(dispatcher).also {
            it.launch { session.followAddresses() }
            it.launch { session.holdWhileActive(SxmicSession.Holder.APP) }
        }
    }

    /** The PC is current and connected, and then gone from its address. */
    private fun losesThePc(): CoroutineScope {
        val visible = appears()
        assertEquals(SxmicLink.CONNECTED, link)
        network -= PAIRING.endpoint
        scheduler.advanceTimeBy(2_000)
        assertEquals(SxmicLink.NOT_REACHABLE, link)
        return visible
    }

    // What it takes to be believed

    @Test fun theNewAddressIsSavedOnlyOnceTheCertificateIsChecked() {
        checkMillis = 500
        val visible = losesThePc()
        network[moved] = PAIRING.fingerprint
        discovery.announce(PAIRING to listOf(moved))
        scheduler.advanceTimeBy(499)
        assertEquals(moved to PAIRING.computerId, service.identified.last(), "checked with the full pinned certificate")
        assertEquals(PAIRING.endpoint, saved(PAIRING))
        assertTrue(moved !in service.pinged, "no key goes there before the check has passed")
        scheduler.advanceTimeBy(2)
        assertEquals(moved, saved(PAIRING))
        assertEquals(SxmicLink.CONNECTED, link)
        assertEquals(moved, service.pinged.last())
        assertEquals(PAIRING.deviceKey, current?.deviceKey)
        visible.cancel()
    }

    @Test fun aFalseAnnouncementIsIgnoredWithoutAWord() {
        val visible = losesThePc()
        network[moved] = ByteArray(32) { 9 }
        discovery.announce(PAIRING to listOf(moved))
        scheduler.advanceTimeBy(600_000)
        assertTrue(service.identified.any { it.first == moved }, "it was looked at")
        assertEquals(PAIRING.endpoint, saved(PAIRING))
        assertEquals(0, store.moves)
        assertEquals(SxmicLink.NOT_REACHABLE, link, "and is no warning")
        assertTrue(moved !in service.pinged)
        visible.cancel()
    }

    @Test fun theTrueAddressIsFoundAmongFalseOnes() {
        val visible = losesThePc()
        val false1 = SxmicEndpoint("192.168.50.66", 8713)
        network[false1] = LAPTOP.fingerprint
        network[moved] = PAIRING.fingerprint
        discovery.announce(PAIRING to listOf(false1, SxmicEndpoint("192.168.50.67", 8713), moved))
        assertEquals(moved, saved(PAIRING))
        assertEquals(SxmicLink.CONNECTED, link)
        visible.cancel()
    }

    @Test fun anAddressThatCannotBeSavedIsNotUsed() {
        val visible = losesThePc()
        network[moved] = PAIRING.fingerprint
        store.saved.remove(PAIRING.computerId)
        discovery.announce(PAIRING to listOf(moved))
        assertEquals(PAIRING.endpoint, current?.endpoint)
        assertTrue(moved !in service.pinged)
        visible.cancel()
    }

    @Test fun aStrangerAtTheOldAddressDoesNotHideTheComputerAtItsNewOne() {
        val visible = appears()
        network[PAIRING.endpoint] = ByteArray(32) { 9 }
        scheduler.advanceTimeBy(2_000)
        assertEquals(SxmicLink.IDENTITY_CHANGED, link)
        network[moved] = PAIRING.fingerprint
        discovery.announce(PAIRING to listOf(moved))
        assertEquals(SxmicLink.CONNECTED, link)
        assertEquals(moved, saved(PAIRING))
        visible.cancel()
    }

    // No jumping

    @Test fun onlyTheCurrentComputerIsLookedForAndNoOtherTakesItsPlace() {
        val visible = losesThePc()
        network -= LAPTOP.endpoint
        network[moved] = LAPTOP.fingerprint
        val looked = service.identified.size
        discovery.announce(LAPTOP to listOf(moved))
        scheduler.advanceTimeBy(600_000)
        assertEquals(PAIRING.computerId, current?.computerId)
        assertEquals(SxmicLink.NOT_REACHABLE, link)
        assertEquals(looked, service.identified.size, "the laptop is not even asked")
        assertEquals(LAPTOP.endpoint, saved(LAPTOP))
        visible.cancel()
    }

    @Test fun aComputerFoundAgainIsTheSameOneAndKeepsATransfersLock() {
        val visible = losesThePc()
        val job = SxmicJobState(PAIRING.deviceId, SxmicSyncFixtures.REQUEST_ID, SxmicSyncFixtures.JOB_ID, "transfer")
        runBlocking { session.storedJob.save(job) }
        network[moved] = PAIRING.fingerprint
        discovery.announce(PAIRING to listOf(moved))
        assertEquals(PAIRING.computerId, current?.computerId)
        assertEquals(SxmicLink.CONNECTED, link)
        assertEquals(SxmicLock.TRANSFER, session.lockNow())
        assertEquals(PAIRING.deviceId, session.storedJob.current.value?.deviceId)
        visible.cancel()
    }

    // The automatic choice

    @Test fun theLastUsedComputerIsFoundInTimeAtItsNewAddress() {
        network -= PAIRING.endpoint
        network[moved] = PAIRING.fingerprint
        val visible = appears()
        scheduler.advanceTimeBy(1_900)
        assertTrue(session.state.value.choosing)
        assertEquals(0, service.pings)
        discovery.announce(PAIRING to listOf(moved))
        assertEquals(PAIRING.computerId, current?.computerId)
        assertEquals(SxmicLink.CONNECTED, link)
        assertEquals(moved, saved(PAIRING))
        assertEquals(setOf(moved), service.pinged.toSet())
        visible.cancel()
    }

    @Test fun afterTwoSecondsAnotherComputerIsUsedAndStays() {
        network -= PAIRING.endpoint
        network[moved] = PAIRING.fingerprint
        val visible = appears()
        scheduler.advanceTimeBy(1_999)
        assertTrue(session.state.value.choosing)
        scheduler.advanceTimeBy(2)
        assertEquals(LAPTOP.computerId, current?.computerId)
        assertEquals(SxmicLink.CONNECTED, link)
        assertEquals(0, discovery.running, "nobody is missing any more")
        discovery.announce(PAIRING to listOf(moved))
        scheduler.advanceTimeBy(600_000)
        assertEquals(LAPTOP.computerId, current?.computerId)
        visible.cancel()
    }

    @Test fun aLastUsedComputerThatAnswersIsNotSearchedFor() {
        val visible = appears()
        assertEquals(PAIRING.computerId, current?.computerId)
        assertEquals(0, discovery.searches)
        visible.cancel()
    }

    @Test fun whileNoneAnswersEverySavedOneIsLookedFor() {
        network.clear()
        network[moved] = LAPTOP.fingerprint
        val visible = appears()
        scheduler.advanceTimeBy(1_000)
        assertTrue(session.state.value.choosing)
        discovery.announce(LAPTOP to listOf(moved))
        scheduler.advanceTimeBy(2_100)
        assertEquals(LAPTOP.computerId, current?.computerId)
        assertEquals(SxmicLink.CONNECTED, link)
        assertEquals(moved, saved(LAPTOP))
        visible.cancel()
    }

    // When it is searched for

    @Test fun aSearchIsShortAndComesAgainEveryFiveMinutes() {
        val visible = losesThePc()
        assertEquals(1, discovery.running)
        scheduler.advanceTimeBy(8_000)
        assertEquals(0, discovery.running)
        scheduler.advanceTimeBy(5 * 60_000L - 8_000)
        assertEquals(1, discovery.searches)
        scheduler.advanceTimeBy(10_000)
        assertEquals(2, discovery.searches)
        visible.cancel()
    }

    @Test fun aNetworkChangeOrThePageSearchesAtOnce() {
        val visible = losesThePc()
        scheduler.advanceTimeBy(60_000)
        assertEquals(1, discovery.searches)
        session.retrySoon()
        assertEquals(2, discovery.searches)
        scheduler.advanceTimeBy(60_000)
        assertEquals(0, discovery.running)
        session.acquire(SxmicSession.Holder.PAGE).release()
        assertEquals(3, discovery.searches)
        visible.cancel()
    }

    @Test fun theSearchEndsWithTheScreenAndStartsAgainWithIt() {
        losesThePc().cancel()
        assertEquals(0, discovery.running)
        scheduler.advanceTimeBy(600_000)
        assertEquals(1, discovery.searches)
        val again = appears()
        assertEquals(2, discovery.searches)
        again.cancel()
    }

    @Test fun aConnectedComputerIsNotSearchedFor() {
        val visible = appears()
        session.retrySoon()
        scheduler.advanceTimeBy(600_000)
        assertEquals(0, discovery.searches)
        visible.cancel()
    }

    @Test fun withoutThePermissionNothingIsSearched() {
        network.clear()
        granted = false
        val visible = appears()
        session.retrySoon()
        scheduler.advanceTimeBy(600_000)
        assertEquals(0, discovery.searches)
        assertEquals(SxmicLink.PERMISSION_NEEDED, link)
        visible.cancel()
    }

    @Test fun aTransferSearchesForNothingWithoutThePermissionEither() {
        runBlocking { session.startApp() }
        val job = SxmicJobState(PAIRING.deviceId, SxmicSyncFixtures.REQUEST_ID, SxmicSyncFixtures.JOB_ID, "transfer")
        runBlocking { session.storedJob.save(job) }
        session.setServiceRunning(true)
        granted = false
        session.noteTransferReach(lost = true)
        val following = scope.launch { session.followAddresses() }
        scheduler.advanceTimeBy(600_000)
        assertEquals(0, discovery.searches)
        following.cancel()
    }

    @Test fun aBuildThatNeverConnectsNeverSearches() {
        network.clear()
        val release = newSession(enabled = false)
        val visible = appears(release)
        val list = scope.launch { release.newComputers().collect { } }
        val job = SxmicJobState(PAIRING.deviceId, SxmicSyncFixtures.REQUEST_ID, SxmicSyncFixtures.JOB_ID, "transfer")
        runBlocking { release.storedJob.save(job) }
        release.setServiceRunning(true)
        release.noteTransferReach(lost = true)
        scheduler.advanceTimeBy(600_000)
        assertEquals(0, discovery.searches)
        list.cancel()
        visible.cancel()
    }

    // A running transfer

    @Test fun aTransferFollowsItsComputerWithSynthXOffScreen() {
        runBlocking { session.startApp() }
        val job = SxmicJobState(PAIRING.deviceId, SxmicSyncFixtures.REQUEST_ID, SxmicSyncFixtures.JOB_ID, "transfer")
        runBlocking { session.storedJob.save(job) }
        checkNotNull(session.apiOf(PAIRING.deviceId))
        val client = apis.last()
        session.setServiceRunning(true)
        val service = scope.launch { session.followAddresses() }
        assertEquals(0, discovery.searches)
        network -= PAIRING.endpoint
        network[moved] = PAIRING.fingerprint
        discovery.announce(PAIRING to listOf(moved))
        assertEquals(PAIRING.endpoint, client().endpoint)
        session.noteTransferReach(lost = true)
        assertEquals(moved, client().endpoint, "the same client goes on at the new address")
        session.noteTransferReach(lost = false)
        val searches = discovery.searches
        scheduler.advanceTimeBy(600_000)
        assertEquals(searches, discovery.searches)
        service.cancel()
    }

    @Test fun aTransferThatEndedIsNotSearchedForAnyMore() {
        runBlocking { session.startApp() }
        val job = SxmicJobState(PAIRING.deviceId, SxmicSyncFixtures.REQUEST_ID, SxmicSyncFixtures.JOB_ID, "transfer")
        runBlocking { session.storedJob.save(job) }
        session.setServiceRunning(true)
        session.noteTransferReach(lost = true)
        session.setServiceRunning(false)
        session.setServiceRunning(true)
        val following = scope.launch { session.followAddresses() }
        assertEquals(0, discovery.searches)
        following.cancel()
    }

    @Test fun aComputerUnpairedMeanwhileStaysForgotten() {
        checkMillis = 500
        val visible = losesThePc()
        network[moved] = PAIRING.fingerprint
        discovery.announce(PAIRING to listOf(moved))
        runBlocking { session.forget(PAIRING.computerId, removedOnPc = false) }
        scheduler.advanceTimeBy(60_000)
        assertNull(store.saved[PAIRING.computerId])
        assertNull(current)
        visible.cancel()
    }
}
