package com.v1per.synthx.ui.screens.sxmic

import androidx.lifecycle.viewModelScope
import com.v1per.synthx.R
import com.v1per.synthx.data.sxmic.SxmicEndpoint
import com.v1per.synthx.data.sxmic.SxmicErrorCode
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicPairingResult
import com.v1per.synthx.data.sxmic.SxmicPauseReason
import com.v1per.synthx.data.sxmic.SxmicPermissionCheck
import com.v1per.synthx.data.sxmic.SxmicPing
import com.v1per.synthx.data.sxmic.SxmicRequest
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import com.v1per.synthx.data.sxmic.SxmicRequestState
import com.v1per.synthx.data.sxmic.sync.FakePairingService
import com.v1per.synthx.data.sxmic.sync.FakeSyncApi
import com.v1per.synthx.data.sxmic.sync.SxmicJobState
import com.v1per.synthx.data.sxmic.sync.SxmicJobStore
import com.v1per.synthx.data.sxmic.sync.SxmicSession
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures.PAIRING
import com.v1per.synthx.ui.testing.TestTimeouts
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The page with one computer: the form, the permission, the heartbeat and unpairing. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class SxmicViewModelTest : SxmicViewModelTestBase() {
    @Test fun aSavedComputerIsListedAndSelected() {
        store.pairing = PAIRING
        val vm = viewModel()
        val row = assertNotNull(vm.uiState.value.selected)
        assertEquals("192.168.50.20:8713", row.label, "its address while it has sent no name")
        assertFalse(vm.uiState.value.formVisible)
    }

    @Test fun nothingStoredShowsTheForm() {
        val vm = viewModel()
        assertFalse(vm.uiState.value.loading)
        assertTrue(vm.uiState.value.formVisible)
    }

    @Test fun aBadAddressOrCodeIsRefusedWithoutConnecting() {
        val vm = viewModel()
        vm.fill(address = "pc.local")
        vm.submitForm()
        assertEquals(R.string.sxmic_error_address, vm.uiState.value.form.error)
        vm.fill(code = "7KQM-4ZP0")
        vm.submitForm()
        assertEquals(R.string.sxmic_error_code, vm.uiState.value.form.error)
        assertEquals(0, service.pairCalls)
    }

    @Test fun aSuccessfulPairingIsStoredAndShown() {
        val vm = viewModel()
        vm.fill()
        vm.submitForm()
        assertEquals(listOf("7KQM4ZPX"), service.codes)
        assertEquals(SxmicEndpoint("192.168.50.20", 8713), service.endpoints.single())
        assertEquals("d_6yuQMIee0j9E", store.pairing?.deviceId)
        assertEquals("d_6yuQMIee0j9E", session?.state?.value?.pairing?.deviceId, "the session uses the new pairing")
        assertEquals("Test phone", store.pairing?.deviceName)
        assertNotNull(vm.uiState.value.selected)
        assertEquals("", vm.code.value, "the code is never kept after it was used")
        assertEquals(R.string.sxmic_paired_message, vm.uiState.value.message?.text)
        scheduler.advanceTimeBy(4_001)
        assertNull(vm.uiState.value.message)
    }

    @Test fun aSecondTapWhilePairingIsIgnored() {
        val gate = CompletableDeferred<SxmicOutcome<SxmicPairingResult>>()
        service.pairResult = { gate.await() }
        val vm = viewModel()
        vm.fill()
        vm.submitForm()
        vm.submitForm()
        assertTrue(vm.uiState.value.form.busy)
        assertEquals(1, service.pairCalls)
        gate.complete(SxmicOutcome.Ok(SxmicSyncFixtures.RESULT))
        assertFalse(vm.uiState.value.form.busy)
    }

    @Test fun everyPairingFailureShowsItsFixedMessageAndStoresNothing() {
        val failures = listOf(
            SxmicFailure.Unreachable,
            SxmicFailure.IdentityChanged(),
            SxmicFailure.IdentityChangedDuringPairing,
            SxmicFailure.ConfirmationFailed,
            SxmicFailure.TlsFailed,
            SxmicFailure.MalformedResponse,
        ) + SxmicErrorCode.entries.map { SxmicFailure.Server(it, 403, false) }
        for (failure in failures) {
            service.pairResult = { SxmicOutcome.Failed(failure) }
            val vm = viewModel()
            vm.fill()
            vm.submitForm()
            assertEquals(SxmicErrorText.forFailure(failure), vm.uiState.value.form.error, "$failure")
            assertNull(store.pairing, "$failure must store nothing")
            assertNull(vm.uiState.value.selected)
            val codeKept = failure == SxmicFailure.Unreachable || failure == SxmicFailure.TlsFailed
            assertEquals(if (codeKept) "7kqm–4zpx" else "", vm.code.value, "$failure")
        }
    }

    @Test fun belowAndroid17NoPermissionIsAsked() {
        granted = false
        val vm = viewModel(sdkInt = 36)
        assertEquals(SxmicPermissionState.NotRequired, vm.uiState.value.permission)
        vm.fill()
        vm.submitForm()
        assertFalse(vm.uiState.value.rationaleVisible)
        assertEquals(1, service.pairCalls)
    }

    @Test fun onAndroid17ThePermissionIsAskedBeforeConnecting() {
        granted = false
        val vm = viewModel(sdkInt = 37)
        assertEquals(SxmicPermissionState.NotGranted, vm.uiState.value.permission)
        vm.onAddressChange("192.168.50.20")
        vm.submitForm()
        assertTrue(vm.uiState.value.rationaleVisible)
        assertEquals(0, service.identified.size, "nothing may connect before the permission is held")
        vm.onRationaleContinue()
        assertTrue(vm.uiState.value.permissionRequestPending)
        vm.onPermissionRequestLaunched()
        assertFalse(vm.uiState.value.permissionRequestPending)
        granted = true
        vm.onPermissionResult(true)
        assertEquals(SxmicPermissionState.Granted, vm.uiState.value.permission)
        assertEquals(1, service.identified.size, "the step the user pressed goes on")
        assertTrue(vm.uiState.value.form.codeStep)
    }

    @Test fun aDeniedPermissionShowsTheDeniedStateAndDoesNotConnect() {
        granted = false
        val vm = viewModel(sdkInt = 37)
        vm.fill()
        vm.submitForm()
        vm.onRationaleContinue()
        vm.onPermissionResult(false)
        assertEquals(SxmicPermissionState.Denied, vm.uiState.value.permission)
        assertEquals(0, service.identified.size + service.pairCalls)
        granted = true
        vm.refreshPermission()
        assertEquals(SxmicPermissionState.Granted, vm.uiState.value.permission)
    }

    @Test fun dismissingTheRationaleDropsThePendingPairing() {
        granted = false
        val vm = viewModel(sdkInt = 37)
        vm.fill()
        vm.submitForm()
        vm.onRationaleDismiss()
        granted = true
        vm.onPermissionResult(true)
        assertEquals(0, service.identified.size + service.pairCalls)
    }

    /** The next ping follows each answer (no sooner than 1 s, the PC holds it), and none runs after the page stops. */
    @Test fun theHeartbeatFollowsEachAnswerAndStopsWhenThePageStops() {
        store.pairing = PAIRING
        val vm = viewModel()
        val visible = vm.show()
        assertEquals(1, service.pings)
        assertEquals(SxmicConnection.Connected, vm.uiState.value.connection)
        assertEquals(1_000L, vm.uiState.value.selected?.lastConnectedMillis)
        scheduler.advanceTimeBy(1_001)
        assertEquals(2, service.pings)
        visible.cancel()
        scheduler.advanceTimeBy(60_000)
        assertEquals(2, service.pings, "no heartbeat may run after the page stops")
    }

    @Test fun noHeartbeatRunsWhileNotPaired() {
        val vm = viewModel()
        val visible = vm.show()
        scheduler.advanceTimeBy(60_000)
        assertEquals(0, service.pings)
        visible.cancel()
    }

    @Test fun a401ClearsThePairingAndSaysSo() {
        store.pairing = PAIRING
        service.pingResult = { SxmicOutcome.Failed(SxmicFailure.Server(SxmicErrorCode.UNAUTHENTICATED, 401, false)) }
        val vm = viewModel()
        val visible = vm.show()
        assertNull(store.pairing)
        assertEquals(listOf(PAIRING.computerId), store.removed)
        assertNull(vm.uiState.value.selected)
        assertEquals(R.string.sxmic_removed_there, vm.uiState.value.message?.text)
        scheduler.advanceTimeBy(60_000)
        assertEquals(1, service.pings)
        visible.cancel()
    }

    @Test fun aChangedCertificateKeepsThePairingAndOffersPairAgain() {
        store.pairing = PAIRING
        service.pingResult = { SxmicOutcome.Failed(SxmicFailure.IdentityChanged()) }
        val vm = viewModel()
        val visible = vm.show()
        assertEquals(SxmicConnection.IdentityChanged, vm.uiState.value.connection)
        assertNotNull(store.pairing)
        assertEquals(emptyList(), store.removed)
        vm.openPairAgain()
        assertTrue(vm.uiState.value.formVisible)
        assertTrue(vm.uiState.value.form.codeStep, "a new code is needed")
        assertEquals("192.168.50.20:8713", vm.address.value)
        visible.cancel()
    }

    @Test fun anUnreachablePcAndOtherErrorsShowAsStatus() {
        store.pairing = PAIRING
        service.pingResult = { SxmicOutcome.Failed(SxmicFailure.Unreachable) }
        val vm = viewModel()
        val visible = vm.show()
        assertEquals(SxmicConnection.Offline, vm.uiState.value.connection)
        service.pingResult = { SxmicOutcome.Failed(SxmicFailure.Server(SxmicErrorCode.UNKNOWN, 503, true)) }
        scheduler.advanceTimeBy(10_001)
        assertEquals(SxmicConnection.Failed, vm.uiState.value.connection)
        assertEquals(R.string.sxmic_error_busy, vm.uiState.value.connectionError)
        visible.cancel()
    }

    @Test fun aRevokedPermissionStopsPingsOnAndroid17() {
        store.pairing = PAIRING
        granted = false
        val vm = viewModel(sdkInt = 37)
        val visible = vm.show()
        assertEquals(SxmicConnection.PermissionNeeded, vm.uiState.value.connection)
        assertEquals(0, service.pings)
        visible.cancel()
    }

    @Test fun unpairAsksFirstThenForgetsTheComputer() {
        store.pairing = PAIRING
        val vm = viewModel()
        vm.requestUnpair()
        assertTrue(vm.uiState.value.unpairConfirmVisible)
        vm.dismissUnpair()
        assertNotNull(store.pairing)
        assertEquals(emptyList(), service.unpaired)
        vm.requestUnpair()
        vm.confirmUnpair()
        assertNull(store.pairing)
        assertNull(vm.uiState.value.selected)
        assertFalse(vm.uiState.value.unpairConfirmVisible)
        assertEquals(listOf(PAIRING.computerId), service.unpaired)
    }
}
