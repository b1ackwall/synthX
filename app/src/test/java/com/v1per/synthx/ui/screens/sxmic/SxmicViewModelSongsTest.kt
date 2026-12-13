package com.v1per.synthx.ui.screens.sxmic

import com.v1per.synthx.R
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import com.v1per.synthx.data.sxmic.SxmicRequestState
import com.v1per.synthx.data.sxmic.sync.SxmicSongsSendState
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures.PAIRING
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures.REQUEST_ID
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A `songs` request on the page (PROTOCOL.md 7.15, 10.11): pickup, prompt with the own count, one send on Accept. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class SxmicViewModelSongsTest : SxmicViewModelTestBase() {
    private fun songs(state: SxmicRequestState) =
        SxmicSyncFixtures.request(kind = SxmicRequestKind.SONGS, state = state)

    @Test fun aSongsRequestIsPromptedWithTheOwnCountAndSentOnceOnAccept() {
        store.pairing = PAIRING
        answer(songs(SxmicRequestState.PENDING))
        api.onPickup = { SxmicOutcome.Ok(songs(SxmicRequestState.PICKED_UP)) }
        api.onAccept = { SxmicOutcome.Ok(songs(SxmicRequestState.ACCEPTED)) }
        val vm = viewModel()
        val visible = vm.show()
        assertTrue("pickup $REQUEST_ID" in api.calls)
        val prompt = assertNotNull(vm.syncState.value.prompt)
        assertEquals(SxmicRequestKind.SONGS, prompt.kind)
        assertEquals(7, prompt.ownSongs)
        assertTrue(vm.syncState.value.promptDialogVisible)
        assertEquals(emptyList(), songsSends, "nothing is sent before Accept")

        answer(songs(SxmicRequestState.ACCEPTED))
        vm.acceptTransfer()
        assertTrue("accept $REQUEST_ID" in api.calls)
        assertEquals(listOf(REQUEST_ID), songsSends)
        assertIs<SxmicSongsSendState.Done>(session!!.songsSend.value)
        assertNull(vm.syncState.value.prompt)
        assertFalse(vm.syncState.value.promptDialogVisible)
        assertNull(vm.syncState.value.job, "no progress on the phone: the PC shows the result")
        assertEquals(0, serviceStarts, "no foreground service")
        assertNull(jobStore.load(SxmicSyncFixtures.DEVICE_ID), "no job")

        // Later heartbeats with the request still open start nothing again.
        session!!.pingSoon()
        answer(songs(SxmicRequestState.IN_PROGRESS))
        session!!.pingSoon()
        assertEquals(listOf(REQUEST_ID), songsSends)
        visible.cancel()
    }

    /** An accepted request this process did not send (the app died mid-send) is left to the PC's timeout. */
    @Test fun anAcceptedRequestIsNeverResentSilently() {
        store.pairing = PAIRING
        answer(songs(SxmicRequestState.ACCEPTED))
        val vm = viewModel()
        val visible = vm.show()
        assertEquals(emptyList(), songsSends)
        assertNull(vm.syncState.value.prompt)
        assertFalse(api.calls.any { it.startsWith("songs") || it.startsWith("accept") }, "calls: ${api.calls}")
        visible.cancel()
    }

    @Test fun aFailedSendIsShownAndAnUncountableLibraryStillPrompts() {
        store.pairing = PAIRING
        ownSongCount = null
        songsResult = { SxmicSongsSendState.Failed(it, null, null) }
        answer(songs(SxmicRequestState.PICKED_UP))
        api.onAccept = { SxmicOutcome.Ok(songs(SxmicRequestState.ACCEPTED)) }
        val vm = viewModel()
        val visible = vm.show()
        assertNull(assertNotNull(vm.syncState.value.prompt).ownSongs)
        vm.acceptTransfer()
        assertEquals(R.string.sxmic_songs_failed, vm.syncState.value.error)
        visible.cancel()
    }
}
