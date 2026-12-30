package com.v1per.synthx.ui.screens.sxmic

import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The popup waits for other dialogs, and once open it stays. */
class SxmicPopupGateTest {
    private val gate = SxmicPopupGate()
    private val prompt = SxmicSyncFixtures.request().toPrompt(computer = "Example PC")
    private val asking = SxmicSyncUiState(prompt = prompt, promptDialogVisible = true)
    private val ask = SxmicPopupContent.Ask(prompt)

    @Test fun itOpensOnceNothingElseIsOpenAndThenStays() {
        assertNull(gate.show(asking, clear = false))
        assertEquals(ask, gate.show(asking, clear = true))
        assertEquals(ask, gate.show(asking, clear = false), "a dialog that opens later does not close it")
    }

    @Test fun anotherRequestWaitsAgain() {
        gate.show(asking, clear = true)
        val other = asking.copy(prompt = prompt.copy(requestId = "r_AnotherOne00"))
        assertNull(gate.show(other, clear = false))
    }

    @Test fun aHiddenPopupWaitsAgainBeforeItReturns() {
        gate.show(asking, clear = true)
        assertNull(gate.show(asking.copy(promptDialogVisible = false), clear = true))
        assertNull(gate.show(asking, clear = false))
    }

    @Test fun theNoticeWaitsTooAndComesBeforeTheNextRequest() {
        val gone = asking.copy(requestGone = true)
        assertNull(gate.show(gone, clear = false))
        assertEquals(SxmicPopupContent.RequestGone, gate.show(gone, clear = true))
        assertEquals(ask, gate.show(asking, clear = true))
    }
}
