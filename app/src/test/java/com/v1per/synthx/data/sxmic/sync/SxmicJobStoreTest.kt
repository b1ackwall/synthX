package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.sxmic.SxmicPauseReason
import com.v1per.synthx.ui.testing.TestTimeouts
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SxmicJobStoreTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm()

    @get:Rule
    val folder = TemporaryFolder()

    private val store by lazy { SxmicJobStore(folder.root) }
    private val file get() = File(folder.root, SxmicJobStore.FILE_NAME)
    private val state = SxmicJobState(
        deviceId = SxmicSyncFixtures.DEVICE_ID,
        requestId = SxmicSyncFixtures.REQUEST_ID,
        jobId = SxmicSyncFixtures.JOB_ID,
        kind = "transfer",
        mode = "stream",
        songs = 1270,
        bytes = 52_000_000_000,
        vectors = 1270,
        serviceRunning = true,
    )

    @Test fun aSavedJobLoadsBackForItsPairing() {
        store.save(state)
        assertEquals(state, store.load(SxmicSyncFixtures.DEVICE_ID))
        assertFalse(File(folder.root, "${SxmicJobStore.FILE_NAME}.tmp").exists(), "written through a temporary file")
    }

    @Test fun theFileHoldsNothingPerSong() {
        store.save(state)
        val text = file.readText()
        assertTrue("\"songs\":1270" in text)
        assertFalse(Regex("[0-9a-f]{64}").containsMatchIn(text), "no song ID")
        assertFalse("content://" in text || "/storage/" in text, "no path")
    }

    @Test fun anotherPairingsJobIsDeleted() {
        store.save(state)
        assertNull(store.load("d_SomeOtherOne1"))
        assertFalse(file.exists())
    }

    @Test fun noPairingDeletesTheJob() {
        store.save(state)
        assertNull(store.load(null))
        assertFalse(file.exists())
    }

    @Test fun aDamagedOrForeignFileIsDeleted() {
        file.writeText("{not json")
        assertNull(store.load(SxmicSyncFixtures.DEVICE_ID))
        assertFalse(file.exists())
        file.writeText("""{"version":99,"job":{"device_id":"x","request_id":"r","job_id":"j","kind":"transfer"}}""")
        assertNull(store.load("x"))
        assertFalse(file.exists())
    }

    @Test fun aReplacedFileIsWholeEvenIfAnOldTemporaryFileWasLeft() {
        File(folder.root, "${SxmicJobStore.FILE_NAME}.tmp").writeText("half")
        store.save(state)
        store.save(state.copy(serviceRunning = false))
        assertFalse(assertNotNullState().serviceRunning)
    }

    @Test fun anOwedPauseIsKeptUntilReported() {
        store.save(state.copy(lastPause = SxmicPauseReason.PC_UNREACHABLE.wire, pauseReported = false))
        assertEquals(SxmicPauseReason.PC_UNREACHABLE, assertNotNullState().owedPause)
        store.update(SxmicSyncFixtures.DEVICE_ID) { it.copy(pauseReported = true) }
        assertNull(assertNotNullState().owedPause)
        assertNull(store.update("d_SomeOtherOne1") { it.copy(pauseReported = false) })
    }

    private fun assertNotNullState() = checkNotNull(store.load(SxmicSyncFixtures.DEVICE_ID))
}
