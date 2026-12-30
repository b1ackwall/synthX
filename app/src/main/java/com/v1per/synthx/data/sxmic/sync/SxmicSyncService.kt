package com.v1per.synthx.data.sxmic.sync

import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.v1per.synthx.data.repository.SongRepositoryImpl
import com.v1per.synthx.data.sxmic.SxmicPauseReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Runs one accepted sXmic job in the foreground (type dataSync, PROTOCOL.md 10.2). Started only from the visible
 * sXmic page; declared only in the debug manifest. It never pings (its own calls count as contact, PROTOCOL.md
 * 10.1), works for its job's computer whichever one is current, shows counts in a silent notification with a Stop action, and keeps a partial wake lock with a timeout (no
 * Wi-Fi lock). It stops when the job says `done`, when download mode may disconnect with nothing to pull, on Stop
 * (pause `user_stop`), on Android's time limit (pause `fgs_timeout`), after about 10 minutes without the PC (pause
 * `pc_unreachable`), and when the local network permission is missing. START_NOT_STICKY: after a crash or a reboot the page offers to
 * resume (10.4).
 */
class SxmicSyncService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var runner: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastNotified = 0L
    private val session: SxmicSession get() = SxmicSession.get(this)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        SxmicSyncNotification.createChannel(this)
        // Called first, every time: startForegroundService requires it within seconds, Stop included.
        ServiceCompat.startForeground(
            this,
            SxmicSyncNotification.NOTIFICATION_ID,
            SxmicSyncNotification.build(this, session.jobProgress.value),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
        when {
            intent?.action == ACTION_STOP -> pauseAndStop(SxmicPauseReason.USER_STOP)
            intent?.action == ACTION_CANCEL -> cancelAndStop()
            runner?.isActive == true -> Unit
            !session.permission.granted() -> finish { it.copy(serviceRunning = false) }
            else -> begin()
        }
        return START_NOT_STICKY
    }

    /** Android 15 and later: the dataSync time limit was reached. Pause, record it, and stop at once. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        pauseAndStop(SxmicPauseReason.FGS_TIMEOUT)
    }

    override fun onDestroy() {
        scope.cancel()
        releaseHolds()
        super.onDestroy()
    }

    private fun begin() {
        session.setServiceRunning(true)
        acquireWakeLock()
        runner = scope.launch {
            session.load()
            val job = session.storedJob.update {
                it.copy(serviceRunning = true, stoppedOnError = false, lastPause = null, pauseReported = true)
            }
            // The job's own computer, whichever one is current.
            val api = job?.let { session.apiOf(it.deviceId) }
            if (job == null || api == null) {
                stopNow()
                return@launch
            }
            val outcome = SxmicJobRunner(
                api = api,
                files = AndroidSxmicSongFiles(
                    SongRepositoryImpl.create(applicationContext),
                    SxmicProviderFiles(contentResolver),
                ),
                vectors = RoomSxmicVectorStore(SxmicVectorDatabase.getInstance(applicationContext).vectorDao()),
                library = sxmicLibraryReader(applicationContext)::state,
                onProgress = ::onProgress,
            ).run(job.jobId)
            when (outcome) {
                SxmicRunOutcome.PairingLost ->
                    session.computers.list.value.byDevice(job.deviceId)?.let {
                        session.forget(it.id, removedOnPc = true)
                    }

                SxmicRunOutcome.JobGone -> session.storedJob.clear()

                else -> session.storedJob.update { sxmicJobAfter(it, outcome) }
            }
            if (outcome == SxmicRunOutcome.PcUnreachable) session.reportOwedPause()
            session.pingSoon()
            stopNow()
        }
    }

    private fun onProgress(progress: SxmicJobProgress) {
        session.publishProgress(progress)
        val now = System.currentTimeMillis()
        if (now - lastNotified < NOTIFY_EVERY_MS) return
        lastNotified = now
        acquireWakeLock()
        // Updates the notification startForeground posted; the platform manager needs no permission for that.
        getSystemService(NotificationManager::class.java)
            ?.notify(SxmicSyncNotification.NOTIFICATION_ID, SxmicSyncNotification.build(this, progress))
    }

    /** Records the pause before the service reports itself stopped, so the page never mistakes it for a reboot. */
    private fun pauseAndStop(reason: SxmicPauseReason) {
        runner?.cancel()
        runner = null
        session.launchDetached {
            session.storedJob.update { it.copy(serviceRunning = false, lastPause = reason.wire, pauseReported = false) }
            withContext(Dispatchers.Main) { stopNow() }
            session.reportOwedPause()
        }
    }

    /** Cancel: forgets the job at once, whether or not its computer answers. */
    private fun cancelAndStop() {
        runner?.cancel()
        runner = null
        session.launchDetached {
            session.cancelJob()
            withContext(Dispatchers.Main) { stopNow() }
        }
    }

    private fun finish(change: (SxmicJobState) -> SxmicJobState) {
        session.launchDetached { session.storedJob.update(change) }
        stopNow()
    }

    private fun stopNow() {
        releaseHolds()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun acquireWakeLock() {
        val lock = wakeLock ?: getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
            ?.also {
                it.setReferenceCounted(false)
                wakeLock = it
            }
        // Refreshed while the job reports progress; it lapses by itself if the runner hangs.
        lock?.acquire(WAKE_LOCK_TIMEOUT_MS)
    }

    @Synchronized
    private fun releaseHolds() {
        wakeLock?.takeIf { it.isHeld }?.release()
        session.setServiceRunning(false)
    }

    companion object {
        private const val ACTION_STOP = "com.v1per.synthx.sxmic.STOP"
        private const val ACTION_CANCEL = "com.v1per.synthx.sxmic.CANCEL"
        private const val WAKE_LOCK_TAG = "synthX:sxmicTransfer"
        private const val WAKE_LOCK_TIMEOUT_MS = 10 * 60 * 1_000L
        private const val NOTIFY_EVERY_MS = 1_000L

        /** Starts the service from the visible page. False when Android refuses (the app is not in front). */
        fun start(context: Context): Boolean = try {
            ContextCompat.startForegroundService(context, Intent(context, SxmicSyncService::class.java))
            true
        } catch (_: IllegalStateException) {
            false
        } catch (_: SecurityException) {
            false
        }

        internal fun stopIntent(context: Context): Intent =
            Intent(context, SxmicSyncService::class.java).setAction(ACTION_STOP)

        internal fun cancelIntent(context: Context): Intent =
            Intent(context, SxmicSyncService::class.java).setAction(ACTION_CANCEL)
    }
}

/**
 * The stored job after a run ended with [outcome]. A run interrupted by a restore keeps `service_running`, so the
 * page resumes it like after a reboot.
 */
internal fun sxmicJobAfter(state: SxmicJobState, outcome: SxmicRunOutcome): SxmicJobState = when (outcome) {
    SxmicRunOutcome.Interrupted -> state

    SxmicRunOutcome.PcUnreachable -> state.copy(
        serviceRunning = false,
        lastPause = SxmicPauseReason.PC_UNREACHABLE.wire,
        pauseReported = false,
    )

    is SxmicRunOutcome.Paused -> state.copy(
        serviceRunning = false,
        lastPause = outcome.job.reason,
        pauseReported = true,
    )

    is SxmicRunOutcome.Stopped -> state.copy(serviceRunning = false, stoppedOnError = true)

    else -> state.copy(serviceRunning = false)
}
