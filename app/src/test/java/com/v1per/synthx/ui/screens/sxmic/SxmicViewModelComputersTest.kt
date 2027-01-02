package com.v1per.synthx.ui.screens.sxmic

import androidx.lifecycle.SavedStateHandle
import com.v1per.synthx.R
import com.v1per.synthx.data.sxmic.FileSxmicComputerStore
import com.v1per.synthx.data.sxmic.SxmicComputer
import com.v1per.synthx.data.sxmic.SxmicEndpoint
import com.v1per.synthx.data.sxmic.SxmicErrorCode
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicPairing
import com.v1per.synthx.data.sxmic.SxmicPauseReason
import com.v1per.synthx.data.sxmic.SxmicPing
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import com.v1per.synthx.data.sxmic.SxmicRequestState
import com.v1per.synthx.data.sxmic.sync.SxmicJobState
import com.v1per.synthx.data.sxmic.sync.SxmicLock
import com.v1per.synthx.data.sxmic.sync.SxmicMetadataSendState
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures.LAPTOP
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures.PAIRING
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures.REQUEST_ID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The page with several computers: adding, moving, switching, blocking, cancelling offline and unpairing. */
internal class SxmicViewModelComputersTest : SxmicViewModelTestBase() {
    private val offline = SxmicOutcome.Failed(SxmicFailure.Unreachable)
    private val unauthenticated = SxmicOutcome.Failed(SxmicFailure.Server(SxmicErrorCode.UNAUTHENTICATED, 401, false))
    private val moved = SxmicEndpoint("192.168.50.77", 8713)

    /** The PC was used last. */
    private fun saveBoth() {
        store.saved[LAPTOP.computerId] = SxmicComputer(LAPTOP, "Example laptop", 100L)
        store.saved[PAIRING.computerId] = SxmicComputer(PAIRING, "Example PC", 200L)
        service.pingResult = { pairing ->
            SxmicOutcome.Ok(SxmicPing(10, computerName = store.saved[pairing.computerId]?.name))
        }
    }

    private fun job(serviceRunning: Boolean = false, pause: String? = "user_stop") = SxmicJobState(
        deviceId = PAIRING.deviceId,
        requestId = REQUEST_ID,
        jobId = SxmicSyncFixtures.JOB_ID,
        kind = "transfer",
        songs = 2,
        serviceRunning = serviceRunning,
        lastPause = pause,
    )

    private fun SxmicViewModel.state() = uiState.value

    private fun SxmicViewModel.type(address: String) {
        openAddComputer()
        onAddressChange(address)
        submitForm()
    }

    @Test fun aTapSwitchesAndTheOtherStaysSaved() {
        saveBoth()
        val vm = viewModel()
        val visible = vm.show()
        assertEquals("Example PC", vm.state().selected?.label)
        vm.selectComputer(LAPTOP.computerId)
        assertEquals("Example laptop", vm.state().selected?.label)
        assertEquals(SxmicConnection.Connected, vm.state().connection)
        assertEquals(LAPTOP.endpoint, service.pinged.last())
        assertEquals(2, vm.state().computers.size)
        visible.cancel()
    }

    @Test fun aKnownCertificateAtANewAddressNeedsNoCodeAndMakesNoDuplicate() {
        saveBoth()
        service.identifyResult = { _, pinned -> SxmicOutcome.Ok(pinned ?: LAPTOP.fingerprint) }
        val vm = viewModel()
        val visible = vm.show()
        vm.type("192.168.50.77")
        assertFalse(vm.state().formVisible)
        assertEquals(listOf(moved), service.keyChecks)
        assertEquals(0, service.pairCalls)
        assertEquals(2, store.saved.size)
        val laptop = store.saved.getValue(LAPTOP.computerId)
        assertEquals(moved, laptop.pairing.endpoint)
        assertEquals(LAPTOP.deviceKey, laptop.pairing.deviceKey)
        assertEquals("Example laptop", vm.state().selected?.label, "it is the connected one now")
        assertEquals(moved, service.pinged.last())
        assertEquals(SxmicMessage(R.string.sxmic_address_updated, "Example laptop"), vm.state().message)
        visible.cancel()
    }

    @Test fun aKnownComputerThatRejectsTheKeyAsksForACodeAndIsReplaced() {
        saveBoth()
        service.identifyResult = { _, pinned -> SxmicOutcome.Ok(pinned ?: PAIRING.fingerprint) }
        service.keyResult = { unauthenticated }
        val vm = viewModel()
        vm.type("192.168.50.20")
        assertTrue(vm.state().form.codeStep)
        assertEquals("Example PC", vm.state().form.rejectedBy)
        assertEquals(2, store.saved.size, "nothing goes before the new pairing is there")
        service.pairResult = { SxmicOutcome.Ok(SxmicSyncFixtures.RESULT.copy(deviceId = "d_NewNewNewNe")) }
        vm.onCodeChange("7KQM-4ZPX")
        vm.submitForm()
        assertEquals(2, store.saved.size)
        assertEquals("d_NewNewNewNe", store.saved.getValue(PAIRING.computerId).pairing.deviceId)
    }

    @Test fun aKnownComputerThatFailsForAnotherReasonKeepsItsAddress() {
        saveBoth()
        service.keyResult = { offline }
        val vm = viewModel()
        vm.type("192.168.50.77")
        assertEquals(R.string.sxmic_error_unreachable, vm.state().form.error)
        assertFalse(vm.state().form.codeStep)
        assertEquals(0, store.moves)
    }

    @Test fun aNewComputerIsPairedByCodeAndBecomesTheConnectedOne() {
        store.saved[LAPTOP.computerId] = SxmicComputer(LAPTOP, "Example laptop", 100L)
        service.pairResult = { SxmicOutcome.Ok(SxmicSyncFixtures.RESULT.copy(computerName = "New PC")) }
        val vm = viewModel()
        val visible = vm.show()
        service.identifyResult = { _, pinned -> SxmicOutcome.Ok(pinned ?: PAIRING.fingerprint) }
        vm.type("192.168.50.20")
        assertTrue(vm.state().form.codeStep)
        assertNull(vm.state().form.rejectedBy)
        assertEquals(emptyList(), service.keyChecks, "a stranger is never sent a key")
        vm.onCodeChange("7KQM-4ZPX")
        vm.submitForm()
        assertEquals("New PC", assertNotNull(vm.state().message).computer)
        assertEquals(setOf(LAPTOP.computerId, PAIRING.computerId), store.saved.keys)
        assertEquals(PAIRING.computerId, vm.state().selected?.id)
        visible.cancel()
    }

    @Test fun pairAgainReplacesTheEntryOfTheChangedCertificate() {
        saveBoth()
        service.pingResult = { SxmicOutcome.Failed(SxmicFailure.IdentityChanged("e".repeat(64))) }
        val vm = viewModel()
        val visible = vm.show()
        assertEquals(SxmicConnection.IdentityChanged, vm.state().connection)
        val fresh = ByteArray(32) { 7 }
        service.pairResult = { SxmicOutcome.Ok(SxmicSyncFixtures.RESULT.copy(fingerprint = fresh)) }
        vm.openPairAgain()
        vm.onCodeChange("7KQM-4ZPX")
        vm.submitForm()
        assertEquals(2, store.saved.size)
        assertFalse(PAIRING.computerId in store.saved)
        assertTrue(LAPTOP.computerId in store.saved)
        visible.cancel()
    }

    @Test fun aPairingThatCannotBeSavedKeepsTheOldEntry() {
        saveBoth()
        val vm = viewModel()
        vm.openPairAgain()
        store.failing = true
        vm.onCodeChange("7KQM-4ZPX")
        vm.submitForm()
        assertEquals(R.string.sxmic_error_save, vm.state().form.error)
        assertEquals(2, store.saved.size)
    }

    @Test fun atTheLimitNoComputerCanBeAdded() {
        repeat(FileSxmicComputerStore.MAX_COMPUTERS - 1) { seed ->
            val pairing = pairing(seed)
            store.saved[pairing.computerId] = SxmicComputer(pairing)
        }
        val almost = viewModel()
        assertFalse(almost.state().full)
        store.saved[PAIRING.computerId] = SxmicComputer(PAIRING)
        session = null
        val vm = viewModel()
        assertTrue(vm.state().full)
        vm.openAddComputer()
        assertFalse(vm.state().formVisible)
    }

    private fun pairing(seed: Int) = SxmicPairing(
        "d_Many${seed}Many00",
        "Test phone",
        ByteArray(32) { (it + 40 + seed).toByte() },
        SxmicEndpoint("192.168.50.${100 + seed}", 8713),
        10,
        PAIRING.deviceKey,
    )

    @Test fun aTransferDisablesSwitchingAddingAndUnpairing() {
        saveBoth()
        jobStore.save(job())
        service.pingResult = { offline }
        val vm = viewModel()
        val visible = vm.show()
        assertEquals(SxmicLock.TRANSFER, vm.state().lock)
        assertEquals("Example PC", vm.state().lockedTo)
        vm.selectComputer(LAPTOP.computerId)
        assertEquals("Example PC", vm.state().selected?.label)
        vm.openAddComputer()
        assertFalse(vm.state().formVisible)
        vm.requestUnpair()
        assertFalse(vm.state().unpairConfirmVisible)
        vm.confirmUnpair()
        assertEquals(2, store.saved.size)
        assertEquals(emptyList(), service.unpaired)
        visible.cancel()
    }

    @Test fun aLibrarySendBlocksUntilItEnds() {
        saveBoth()
        val vm = viewModel()
        val visible = vm.show()
        val sent = CompletableDeferred<Unit>()
        session!!.work.startMetadataSend("r_send") {
            sent.await()
            SxmicMetadataSendState.Closed("r_send")
        }
        assertEquals(SxmicLock.WORK, vm.state().lock)
        vm.selectComputer(LAPTOP.computerId)
        assertEquals("Example PC", vm.state().selected?.label)
        sent.complete(Unit)
        assertNull(vm.state().lock)
        vm.selectComputer(LAPTOP.computerId)
        assertEquals("Example laptop", vm.state().selected?.label)
        visible.cancel()
    }

    @Test fun aPausedTransferIsCancelledWhileItsComputerIsOffline() {
        saveBoth()
        jobStore.save(job(pause = "pc_unreachable"))
        service.pingResult = { offline }
        api.onCancel = { offline }
        val vm = viewModel()
        val visible = vm.show()
        val sync = vm.syncState.value
        assertTrue(sync.stored, "Cancel is offered from what the phone stored")
        assertEquals(SxmicRequestState.PAUSED, sync.job?.state)
        vm.cancelTransfer()
        assertNull(jobStore.load())
        assertNull(vm.state().lock)
        assertNull(vm.syncState.value.job)
        assertEquals(SxmicCancelNotice.WAITING, vm.syncState.value.cancelNotice)
        vm.selectComputer(LAPTOP.computerId)
        assertEquals("Example laptop", vm.state().selected?.label)
        visible.cancel()
    }

    @Test fun aRetryingTransferIsCancelledWhileItsComputerIsOffline() {
        saveBoth()
        jobStore.save(job(serviceRunning = true, pause = null))
        service.pingResult = { offline }
        api.onCancel = { offline }
        val vm = viewModel()
        session!!.setServiceRunning(true)
        val visible = vm.show()
        assertTrue(assertNotNull(vm.syncState.value.job).running)
        vm.cancelTransfer()
        assertEquals(1, serviceCancels)
        assertEquals(0, serviceStops)
        assertNull(jobStore.load())
        assertNull(vm.state().lock)
        visible.cancel()
    }

    /** An older sXmic cannot be told of a cancel: as before, it hears that the user stopped the transfer. */
    @Test fun aTransferCancelledWithAnOlderSxmicIsOfferedAgainOnTheNextVisit() {
        saveBoth()
        jobStore.save(job())
        api.onCancel = { offline }
        val running = SxmicSyncFixtures.request(state = SxmicRequestState.IN_PROGRESS, action = "upload")
        val paused = SxmicSyncFixtures.request(SxmicRequestKind.TRANSFER, SxmicRequestState.PAUSED, "user_stop", "wait")
        service.pingResult = { offline }
        val vm = viewModel()
        val visible = vm.show()
        vm.cancelTransfer()
        api.calls.clear()
        // The computer missed the cancel: it is told once it is back, and nothing starts or is asked here.
        api.onCancel = { SxmicOutcome.Failed(SxmicFailure.Server(SxmicErrorCode.NOT_FOUND, 404, false)) }
        api.onRequest = { SxmicOutcome.Ok(running) }
        api.onPause = { SxmicOutcome.Ok(paused).also { answer -> api.onRequest = { answer } } }
        answer(paused)
        session!!.pingSoon()
        assertEquals(listOf("pause $REQUEST_ID user_stop"), api.calls.filter { it.startsWith("pause") })
        assertEquals(0, serviceStarts)
        assertEquals(SxmicCancelNotice.LISTED_THERE, vm.syncState.value.cancelNotice)
        session!!.pingSoon()
        assertNull(vm.syncState.value.resume)
        assertNull(vm.state().lock)
        visible.cancel()

        val again = viewModel()
        val shown = again.show()
        assertEquals(SxmicPauseReason.USER_STOP, assertNotNull(again.syncState.value.resume).reason)
        assertNull(again.state().lock, "an offer alone blocks nothing")
        again.resumeTransfer()
        assertEquals(REQUEST_ID, assertNotNull(jobStore.load()).requestId, "the phone holds the transfer again")
        assertEquals(1, serviceStarts)
        assertEquals(SxmicLock.TRANSFER, again.state().lock)
        shown.cancel()
    }

    @Test fun anOfferedLeftoverCanBeCancelledToo() {
        saveBoth()
        answer(SxmicSyncFixtures.request(SxmicRequestKind.TRANSFER, SxmicRequestState.PAUSED, "user_stop", "wait"))
        val vm = viewModel()
        val visible = vm.show()
        assertNotNull(vm.syncState.value.resume)
        vm.cancelTransfer()
        assertNull(vm.syncState.value.resume)
        session!!.pingSoon()
        assertNull(vm.syncState.value.resume)
        visible.cancel()
    }

    @Test fun whatUnpairingSaysDependsOnTheComputersAnswer() {
        val notFound = SxmicOutcome.Failed(SxmicFailure.Server(SxmicErrorCode.NOT_FOUND, 404, false))
        val answers = mapOf(
            SxmicOutcome.Ok(Unit) to R.string.sxmic_unpaired,
            offline to R.string.sxmic_unpaired_remove_there,
            notFound to R.string.sxmic_unpaired_remove_there,
            unauthenticated to R.string.sxmic_unpaired_already_removed,
        )
        for ((answer, text) in answers) {
            store.saved.clear()
            session = null
            saveBoth()
            service.unpairResult = { answer }
            val vm = viewModel()
            val visible = vm.show()
            vm.requestUnpair()
            vm.confirmUnpair()
            assertEquals(SxmicMessage(text, "Example PC"), vm.state().message, "$answer")
            assertEquals(listOf(LAPTOP.computerId), store.saved.keys.toList(), "$answer")
            assertNull(vm.state().selected, "no other computer takes its place")
            assertFalse(vm.state().unpairing)
            visible.cancel()
        }
    }

    @Test fun enteringPicksAndARecreatedPageDoesNot() {
        saveBoth()
        val saved = SavedStateHandle()
        val vm = viewModel(saved = saved)
        val visible = vm.show()
        vm.selectComputer(LAPTOP.computerId)
        visible.cancel()

        // Android ended the process: a new session, the page's saved state.
        session = null
        store.saved[LAPTOP.computerId] = SxmicComputer(LAPTOP, "Example laptop", 100L)
        store.saved[PAIRING.computerId] = SxmicComputer(PAIRING, "Example PC", 200L)
        service.identified.clear()
        val recreated = viewModel(saved = SavedStateHandle(saved.keys().associateWith { saved.get<Any?>(it) }))
        assertEquals("Example laptop", recreated.state().selected?.label)
        assertEquals(0, service.identified.size)

        val entered = viewModel()
        val shown = entered.show()
        assertEquals("Example PC", entered.state().selected?.label)
        shown.cancel()
    }

    @Test fun twoComputersWithOneNameShowTheirAddresses() {
        saveBoth()
        store.saved[LAPTOP.computerId] = SxmicComputer(LAPTOP, "example pc", 100L)
        val rows = viewModel().state().computers
        assertEquals(setOf("192.168.50.20:8713", "192.168.50.21:8713"), rows.map { it.address }.toSet())
        store.saved[LAPTOP.computerId] = SxmicComputer(LAPTOP, "Example laptop", 100L)
        session = null
        assertEquals(setOf<String?>(null), viewModel().state().computers.map { it.address }.toSet())
    }

    @Test fun damagedAndLockedRecordsAreReported() {
        saveBoth()
        store.damaged = 1
        store.locked = 2
        val vm = viewModel()
        assertEquals(1, vm.state().damaged)
        assertEquals(2, vm.state().locked)
        assertEquals(2, vm.state().computers.size)
    }
}
