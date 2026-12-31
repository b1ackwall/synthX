package com.v1per.synthx.ui.screens.sxmic

import com.v1per.synthx.R
import com.v1per.synthx.data.sxmic.SxmicComputer
import com.v1per.synthx.data.sxmic.SxmicEndpoint
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicPing
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures.LAPTOP
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures.PAIRING
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Add computer: the computers found on the network, the way without them, and the permission it all needs. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class SxmicViewModelFindTest : SxmicViewModelTestBase() {
    private val second = SxmicEndpoint("10.20.30.40", 8713)

    private fun saveLaptop() {
        store.saved[LAPTOP.computerId] = SxmicComputer(LAPTOP, "Example laptop", 100L)
        service.pingResult = { SxmicOutcome.Ok(SxmicPing(10, computerName = "Example laptop")) }
    }

    private fun SxmicViewModel.form() = uiState.value.form

    private fun SxmicViewModel.listed() = form().found.map { it.endpoints.first().display }

    @Test fun theNetworkIsSearchedWhileTheFormIsOpenAndOnScreen() {
        saveLaptop()
        val vm = viewModel()
        val visible = vm.show()
        assertEquals(0, discovery.searches, "only the form searches")
        vm.openAddComputer()
        assertEquals(SxmicFormStep.FIND, vm.form().step)
        assertEquals(1, discovery.running)
        scheduler.advanceTimeBy(20 * 60_000L)
        assertEquals(1, discovery.running, "for as long as it is open")
        vm.cancelForm()
        assertEquals(0, discovery.running)
        vm.openAddComputer()
        visible.cancel()
        assertEquals(0, discovery.running)
    }

    @Test fun aSavedComputerIsNotListed() {
        saveLaptop()
        discovery.announce(LAPTOP to listOf(LAPTOP.endpoint), PAIRING to listOf(PAIRING.endpoint, second))
        val vm = viewModel()
        val visible = vm.show()
        vm.openAddComputer()
        assertEquals(listOf("192.168.50.20:8713"), vm.listed(), "one row, with its first address")
        discovery.announce(LAPTOP to listOf(LAPTOP.endpoint))
        assertEquals(emptyList<String>(), vm.listed())
        visible.cancel()
    }

    @Test fun aTappedComputerAsksForTheCodeAndIsThenSavedAndNoLongerListed() {
        service.identifyResult = { _, pinned -> SxmicOutcome.Ok(pinned ?: PAIRING.fingerprint) }
        discovery.announce(PAIRING to listOf(PAIRING.endpoint))
        val vm = viewModel()
        val visible = vm.show()
        vm.chooseFound(vm.form().found.single())
        val (asked, pin) = service.identified.single()
        assertEquals(PAIRING.endpoint, asked)
        assertNull(pin, "it is only asked who it is")
        assertEquals(SxmicFormStep.CODE, vm.form().step)
        assertEquals("192.168.50.20:8713", vm.address.value)
        assertEquals(0, service.pairCalls)
        vm.onCodeChange("7KQM-4ZPX")
        vm.submitForm()
        assertEquals(listOf(PAIRING.endpoint), service.endpoints)
        assertEquals(setOf(PAIRING.computerId), store.saved.keys)
        assertFalse(vm.uiState.value.formVisible)
        assertEquals(0, discovery.running)
        vm.openAddComputer()
        assertEquals(emptyList<String>(), vm.listed())
        visible.cancel()
    }

    @Test fun aComputerWithSeveralAddressesIsReachedAtTheOneThatAnswers() {
        service.identifyResult = { endpoint, _ ->
            if (endpoint == second) {
                SxmicOutcome.Ok(PAIRING.fingerprint)
            } else {
                SxmicOutcome.Failed(SxmicFailure.Unreachable)
            }
        }
        discovery.announce(PAIRING to listOf(PAIRING.endpoint, second))
        val vm = viewModel()
        val visible = vm.show()
        vm.chooseFound(vm.form().found.single())
        assertEquals(second.display, vm.address.value)
        vm.onCodeChange("7KQM-4ZPX")
        vm.submitForm()
        assertEquals(listOf(second), service.endpoints)
        visible.cancel()
    }

    @Test fun aFoundComputerThatDoesNotAnswerLeavesTheList() {
        service.identifyResult = { _, _ -> SxmicOutcome.Failed(SxmicFailure.Unreachable) }
        discovery.announce(PAIRING to listOf(PAIRING.endpoint))
        val vm = viewModel()
        val visible = vm.show()
        vm.chooseFound(vm.form().found.single())
        assertEquals(R.string.sxmic_error_unreachable, vm.form().error)
        assertEquals(SxmicFormStep.FIND, vm.form().step)
        assertEquals(1, vm.listed().size, "it can be tapped again")
        visible.cancel()
    }

    /** An announcement with an unknown ID may still lead to a saved computer; its certificate decides. */
    @Test fun aFoundAddressOfASavedComputerNeedsNoCode() {
        saveLaptop()
        service.identifyResult = { _, pinned -> SxmicOutcome.Ok(pinned ?: LAPTOP.fingerprint) }
        discovery.announce(PAIRING to listOf(PAIRING.endpoint))
        val vm = viewModel()
        val visible = vm.show()
        vm.openAddComputer()
        vm.chooseFound(vm.form().found.single())
        assertEquals(0, service.pairCalls)
        assertEquals(1, store.saved.size)
        assertEquals(PAIRING.endpoint, store.saved.getValue(LAPTOP.computerId).pairing.endpoint)
        assertFalse(vm.uiState.value.formVisible)
        visible.cancel()
    }

    @Test fun theAddressCanAlwaysBeTypedInstead() {
        saveLaptop()
        val vm = viewModel()
        val visible = vm.show()
        vm.openAddComputer()
        assertEquals(emptyList<String>(), vm.listed())
        vm.enterAddress()
        assertEquals(SxmicFormStep.ADDRESS, vm.form().step)
        assertEquals(1, discovery.running, "the form is still open")
        service.identifyResult = { _, pinned -> SxmicOutcome.Ok(pinned ?: PAIRING.fingerprint) }
        vm.onAddressChange("192.168.50.20")
        vm.submitForm()
        assertEquals(SxmicFormStep.CODE, vm.form().step)
        vm.onCodeChange("7KQM-4ZPX")
        vm.submitForm()
        assertEquals(2, store.saved.size)
        visible.cancel()
    }

    @Test fun cancellingTheTypedAddressWithNoComputerSavedShowsTheListAgain() {
        discovery.announce(PAIRING to listOf(PAIRING.endpoint))
        val vm = viewModel()
        val visible = vm.show()
        vm.enterAddress()
        vm.cancelForm()
        assertTrue(vm.uiState.value.formVisible)
        assertEquals(SxmicFormStep.FIND, vm.form().step)
        assertEquals(1, vm.listed().size, "the search has gone on")
        assertEquals(1, discovery.searches)
        visible.cancel()
    }

    @Test fun pairingAgainSearchesForNothing() {
        saveLaptop()
        val vm = viewModel()
        val visible = vm.show()
        vm.openPairAgain()
        assertEquals(SxmicFormStep.CODE, vm.form().step)
        assertEquals(0, discovery.searches)
        visible.cancel()
    }

    @Test fun withoutThePermissionNothingIsSearchedOrAskedUntilTheUserAllowsIt() {
        granted = false
        val vm = viewModel(sdkInt = 37)
        val visible = vm.show()
        assertTrue(vm.uiState.value.formVisible)
        assertFalse(vm.uiState.value.rationaleVisible, "opening the page asks for nothing")
        assertEquals(SxmicPermissionState.NotGranted, vm.uiState.value.permission)
        assertEquals(0, discovery.searches)
        vm.allowSearch()
        assertTrue(vm.uiState.value.rationaleVisible)
        vm.onRationaleContinue()
        vm.onPermissionRequestLaunched()
        granted = true
        vm.onPermissionResult(true)
        assertEquals(1, discovery.running)
        assertNull(vm.form().error)
        visible.cancel()
    }

    @Test fun aRefusedPermissionLeavesTheSearchOff() {
        granted = false
        val vm = viewModel(sdkInt = 37)
        val visible = vm.show()
        vm.allowSearch()
        vm.onRationaleContinue()
        vm.onPermissionResult(false)
        assertEquals(SxmicPermissionState.Denied, vm.uiState.value.permission)
        assertEquals(0, discovery.searches)
        visible.cancel()
    }
}
