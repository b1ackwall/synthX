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
import com.v1per.synthx.data.sxmic.sync.FakePairingStore
import com.v1per.synthx.data.sxmic.sync.FakeSyncApi
import com.v1per.synthx.data.sxmic.sync.SxmicJobState
import com.v1per.synthx.data.sxmic.sync.SxmicJobStore
import com.v1per.synthx.data.sxmic.sync.SxmicLibraryCheckState
import com.v1per.synthx.data.sxmic.sync.SxmicLibraryRunner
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

/** The pairing part of the page: the form, the permission, the heartbeat, unpairing and the address change. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class SxmicViewModelTest : SxmicViewModelTestBase() {
    @Test fun aStoredPairingShowsAsPaired() {
        store.pairing = PAIRING
        val vm = viewModel()
        val paired = assertNotNull(vm.uiState.value.paired)
        assertEquals("192.168.50.20:8713", paired.address)
        assertEquals("0001 0203 0405 0607", paired.fingerprintHex)
        assertEquals("192.168.50.20:8713", vm.address.value)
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
        vm.pair()
        assertEquals(R.string.sxmic_error_address, vm.uiState.value.formError)
        vm.fill(code = "7KQM-4ZP0")
        vm.pair()
        assertEquals(R.string.sxmic_error_code, vm.uiState.value.formError)
        assertEquals(0, service.pairCalls)
    }

    @Test fun aSuccessfulPairingIsStoredAndShown() {
        val vm = viewModel()
        vm.fill()
        vm.pair()
        assertEquals(listOf("7KQM4ZPX"), service.codes)
        assertEquals(SxmicEndpoint("192.168.50.20", 8713), service.endpoints.single())
        assertEquals("d_6yuQMIee0j9E", store.pairing?.deviceId)
        assertEquals("d_6yuQMIee0j9E", session?.state?.value?.pairing?.deviceId, "the session uses the new pairing")
        assertEquals("Test phone", store.pairing?.deviceName)
        assertNotNull(vm.uiState.value.paired)
        assertEquals("", vm.code.value, "the code is never kept after it was used")
        assertEquals(R.string.sxmic_paired_message, vm.uiState.value.transientMessage)
        scheduler.advanceTimeBy(4_001)
        assertNull(vm.uiState.value.transientMessage)
    }

    @Test fun aSecondTapWhilePairingIsIgnored() {
        val gate = CompletableDeferred<SxmicOutcome<SxmicPairingResult>>()
        service.pairResult = { gate.await() }
        val vm = viewModel()
        vm.fill()
        vm.pair()
        vm.pair()
        assertTrue(vm.uiState.value.isPairing)
        assertEquals(1, service.pairCalls)
        gate.complete(SxmicOutcome.Ok(SxmicSyncFixtures.RESULT))
        assertFalse(vm.uiState.value.isPairing)
    }

    @Test fun everyPairingFailureShowsItsFixedMessageAndStoresNothing() {
        val failures = listOf(
            SxmicFailure.Unreachable,
            SxmicFailure.IdentityChanged,
            SxmicFailure.IdentityChangedDuringPairing,
            SxmicFailure.ConfirmationFailed,
            SxmicFailure.TlsFailed,
            SxmicFailure.MalformedResponse,
        ) + SxmicErrorCode.entries.map { SxmicFailure.Server(it, 403, false) }
        for (failure in failures) {
            service.pairResult = { SxmicOutcome.Failed(failure) }
            val vm = viewModel()
            vm.fill()
            vm.pair()
            assertEquals(SxmicErrorText.forFailure(failure), vm.uiState.value.formError, "$failure")
            assertNull(store.pairing, "$failure must store nothing")
            assertNull(vm.uiState.value.paired)
            val codeKept = failure == SxmicFailure.Unreachable || failure == SxmicFailure.TlsFailed
            assertEquals(if (codeKept) "7kqm–4zpx" else "", vm.code.value, "$failure")
        }
    }

    @Test fun belowAndroid17NoPermissionIsAsked() {
        granted = false
        val vm = viewModel(sdkInt = 36)
        assertEquals(SxmicPermissionState.NotRequired, vm.uiState.value.permission)
        vm.fill()
        vm.pair()
        assertFalse(vm.uiState.value.rationaleVisible)
        assertEquals(1, service.pairCalls)
    }

    @Test fun onAndroid17ThePermissionIsAskedBeforeConnecting() {
        granted = false
        val vm = viewModel(sdkInt = 37)
        assertEquals(SxmicPermissionState.NotGranted, vm.uiState.value.permission)
        vm.fill()
        vm.pair()
        assertTrue(vm.uiState.value.rationaleVisible)
        assertEquals(0, service.pairCalls, "nothing may connect before the permission is held")
        vm.onRationaleContinue()
        assertTrue(vm.uiState.value.permissionRequestPending)
        vm.onPermissionRequestLaunched()
        assertFalse(vm.uiState.value.permissionRequestPending)
        granted = true
        vm.onPermissionResult(true)
        assertEquals(SxmicPermissionState.Granted, vm.uiState.value.permission)
        assertEquals(1, service.pairCalls)
    }

    @Test fun aDeniedPermissionShowsTheDeniedStateAndDoesNotConnect() {
        granted = false
        val vm = viewModel(sdkInt = 37)
        vm.fill()
        vm.pair()
        vm.onRationaleContinue()
        vm.onPermissionResult(false)
        assertEquals(SxmicPermissionState.Denied, vm.uiState.value.permission)
        assertEquals(0, service.pairCalls)
        granted = true
        vm.refreshPermission()
        assertEquals(SxmicPermissionState.Granted, vm.uiState.value.permission)
    }

    @Test fun dismissingTheRationaleDropsThePendingPairing() {
        granted = false
        val vm = viewModel(sdkInt = 37)
        vm.fill()
        vm.pair()
        vm.onRationaleDismiss()
        granted = true
        vm.onPermissionResult(true)
        assertEquals(0, service.pairCalls)
    }

    @Test fun theHeartbeatRunsEveryIntervalAndStopsWhenThePageStops() {
        store.pairing = PAIRING
        val vm = viewModel()
        val visible = vm.show()
        assertEquals(1, service.pings)
        assertEquals(SxmicConnection.Connected, vm.uiState.value.connection)
        assertEquals(1_000L, vm.uiState.value.lastContactMillis)
        scheduler.advanceTimeBy(10_001)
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
        assertEquals(1, store.clears)
        assertNull(vm.uiState.value.paired)
        assertEquals(R.string.sxmic_unpaired_on_pc, vm.uiState.value.notice)
        scheduler.advanceTimeBy(60_000)
        assertEquals(1, service.pings)
        visible.cancel()
    }

    @Test fun aChangedCertificateKeepsThePairingAndOffersPairAgain() {
        store.pairing = PAIRING
        service.pingResult = { SxmicOutcome.Failed(SxmicFailure.IdentityChanged) }
        val vm = viewModel()
        val visible = vm.show()
        assertEquals(SxmicConnection.IdentityChanged, vm.uiState.value.connection)
        assertNotNull(store.pairing)
        assertEquals(0, store.clears)
        vm.openPairAgain()
        assertTrue(vm.uiState.value.formVisible)
        visible.cancel()
    }

    @Test fun anUnreachablePcAndOtherErrorsShowAsStatus() {
        store.pairing = PAIRING
        service.pingResult = { SxmicOutcome.Failed(SxmicFailure.Unreachable) }
        val vm = viewModel()
        val visible = vm.show()
        assertEquals(SxmicConnection.NotReachable, vm.uiState.value.connection)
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

    @Test fun unpairAsksFirstThenForgetsThePc() {
        store.pairing = PAIRING
        val vm = viewModel()
        vm.requestUnpair()
        assertTrue(vm.uiState.value.unpairConfirmVisible)
        vm.dismissUnpair()
        assertNotNull(store.pairing)
        vm.requestUnpair()
        vm.confirmUnpair()
        assertNull(store.pairing)
        assertNull(vm.uiState.value.paired)
        assertFalse(vm.uiState.value.unpairConfirmVisible)
        assertEquals(R.string.sxmic_unpaired_message, vm.uiState.value.transientMessage)
    }

    @Test fun aNewAddressIsVerifiedWithAPingBeforeItIsSaved() {
        store.pairing = PAIRING
        val vm = viewModel()
        vm.openAddressEdit()
        assertTrue(vm.uiState.value.addressEditOpen)
        assertEquals("192.168.50.20:8713", vm.newAddress.value)
        vm.onNewAddressChange("pc.local")
        vm.saveAddress()
        assertEquals(R.string.sxmic_error_address, vm.uiState.value.addressError)
        assertEquals(0, service.pings)

        service.pingResult = { SxmicOutcome.Failed(SxmicFailure.Unreachable) }
        vm.onNewAddressChange("192.168.50.30:8713")
        vm.saveAddress()
        assertEquals(R.string.sxmic_error_unreachable, vm.uiState.value.addressError)
        assertEquals(SxmicEndpoint("192.168.50.30", 8713), service.pinged.single())
        assertEquals(0, store.updates, "an address the PC did not answer on is never saved")

        service.pingResult = { SxmicOutcome.Ok(SxmicPing(10)) }
        vm.saveAddress()
        assertEquals(1, store.updates)
        assertEquals(SxmicEndpoint("192.168.50.30", 8713), store.pairing?.endpoint)
        assertEquals("FH80gxmOjqV-XKYIOMt3DefZUd_ZveZzRFcxfZhEhNk", store.pairing?.deviceKey, "the key is kept")
        assertEquals(SxmicEndpoint("192.168.50.30", 8713), session?.state?.value?.pairing?.endpoint)
        assertFalse(vm.uiState.value.addressEditOpen)
        assertEquals("192.168.50.30:8713", vm.uiState.value.paired?.address)
        assertEquals(R.string.sxmic_address_saved, vm.uiState.value.transientMessage)
    }
}
