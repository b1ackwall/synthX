package com.v1per.synthx.data.sxmic.sync

import android.app.ActivityManager
import android.app.NotificationManager
import android.content.Context
import androidx.core.content.ContextCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.v1per.synthx.ui.testing.TestTimeouts
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * The transfer service's lifecycle on a device, with no pairing and no stored job (it never reaches a PC): a start
 * goes to the foreground and stops by itself, Stop stops it, and neither leaves its notification, a running flag
 * or a job file behind. Skipped when this debug app holds a pairing, so a real pairing is never disturbed.
 */
@RunWith(AndroidJUnit4::class)
class SxmicSyncServiceInstrumentedTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.device()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val session get() = SxmicSession.get(context)
    private val jobFile get() = File(context.noBackupFilesDir, SxmicJobStore.FILE_NAME)

    private fun assumeUnpaired() {
        val saved = runBlocking { session.computers.load() }
        assumeTrue(
            "this app holds an sXmic pairing; the test leaves it alone",
            saved.computers.isEmpty() && saved.damaged == 0 && saved.locked == 0,
        )
        assumeTrue("a job file exists; the test leaves it alone", !jobFile.exists())
    }

    @Test fun aStartWithNothingToDoStopsByItself() {
        assumeUnpaired()
        assertTrue("Android refused the foreground start", SxmicSyncService.start(context))
        waitUntilStopped()
    }

    @Test fun stopEndsTheServiceAndItsNotification() {
        assumeUnpaired()
        ContextCompat.startForegroundService(context, SxmicSyncService.stopIntent(context))
        waitUntilStopped()
    }

    /** Accepted work keeps the service in the foreground until it ends, and Stop does not cut it short. */
    @Test fun acceptedWorkHoldsTheForegroundUntilItEnds() {
        assumeUnpaired()
        val release = CompletableDeferred<Unit>()
        session.work.startHistoryRun("r_service_test") {
            release.await()
            SxmicHistoryRunState.Closed("r_service_test")
        }
        assertTrue("Android refused the foreground start", SxmicSyncService.startForWork(context))
        waitFor("the service is in the foreground") { inForeground() }
        ContextCompat.startForegroundService(context, SxmicSyncService.stopIntent(context))
        Thread.sleep(1_000)
        assertTrue("still in the foreground", inForeground())
        assertFalse("work is no transfer", session.serviceRunning.value)
        release.complete(Unit)
        waitFor("the service stopped") { !inForeground() }
        waitUntilStopped()
    }

    @Test fun aStartForWorkThatHasEndedStopsByItself() {
        assumeUnpaired()
        assertTrue(SxmicSyncService.startForWork(context))
        waitUntilStopped()
        waitFor("the service stopped") { !inForeground() }
    }

    // Deprecated for other apps' services; it still lists this app's own.
    @Suppress("DEPRECATION")
    private fun inForeground(): Boolean = context.getSystemService(ActivityManager::class.java)
        .getRunningServices(Int.MAX_VALUE)
        .any { it.service.className == SxmicSyncService::class.java.name && it.foreground }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!condition()) {
            assertTrue(what, System.nanoTime() < deadline)
            Thread.sleep(50)
        }
    }

    private fun waitUntilStopped() {
        val manager = context.getSystemService(NotificationManager::class.java)
        val deadline = System.nanoTime() + 10_000_000_000L
        while (System.nanoTime() < deadline) {
            val shown = manager.activeNotifications.any { it.id == SxmicSyncNotification.NOTIFICATION_ID }
            if (!shown && !session.serviceRunning.value &&
                SxmicSession.Holder.entries.sumOf { session.holderCount(it) } == 0
            ) {
                break
            }
            Thread.sleep(50)
        }
        assertFalse(
            "the notification is gone",
            manager.activeNotifications.any {
                it.id ==
                    SxmicSyncNotification.NOTIFICATION_ID
            },
        )
        assertFalse("not running", session.serviceRunning.value)
        assertTrue("no heartbeat holder left", SxmicSession.Holder.entries.sumOf { session.holderCount(it) } == 0)
        assertFalse("no job file written", jobFile.exists())
    }
}
