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
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Runs one accepted sXmic job in the foreground (type dataSync, PROTOCOL.md 10.2), and keeps the app in the foreground
 * while [SxmicAcceptedWork] runs a library send, a delivery of plays or an undo. Started only as
 * synthX is on screen or was just left; declared only in the debug manifest. It never pings (its own calls count as contact, PROTOCOL.md
 * 10.1), works for its job's computer whichever one is current, shows counts in a silent notification with a Stop action, and keeps a partial wake lock with a timeout (no
 * Wi-Fi lock). It stops when the job says `done`, when download mode may disconnect with nothing to pull, on Stop
 * (pause `user_stop`), on Android's time limit (pause `fgs_timeout`), after about 10 minutes without the PC (pause
 * `pc_unreachable`), and when the local network permission is missing. At the time limit the PC hears of the pause before
 * the service stops; accepted work cannot be paused and ends there. START_NOT_STICKY: after a crash or a reboot the page offers to
 * resume (10.4).
 */
class SxmicSyncService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var runner: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastNotified = 0L
    private var lastStartId = 0
    private val session: SxmicSession get() = SxmicSession.get(this)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        SxmicSyncNotification.createChannel(this)
        val work = session.work.running.value.firstOrNull()
        val running = runner?.isActive == true
        // Called first, every time: startForegroundService requires it within seconds, Stop included.
        val allowed = goForeground(work)
        when {
            // Accepted work offers no Stop or Cancel: it cannot be resumed.
            intent?.action == ACTION_STOP -> if (work == null) pauseAndStop(SxmicPauseReason.USER_STOP)

            intent?.action == ACTION_CANCEL -> if (work == null) cancelAndStop()

            running -> Unit

            !allowed -> refused()

            work != null -> {
                SxmicNotices.clearEnding(this)
                stayFor(work)
            }

            // The work ended before Android got here.
            intent?.action == ACTION_WORK -> stopNow()

            !session.permission.granted() -> finish { it.copy(serviceRunning = false) }

            else -> {
                SxmicNotices.clearEnding(this)
                begin()
            }
        }
        return START_NOT_STICKY
    }

    private fun goForeground(work: SxmicWork?): Boolean = sxmicForegroundAllowed {
        ServiceCompat.startForeground(
            this,
            SxmicSyncNotification.NOTIFICATION_ID,
            if (work == null) {
                SxmicSyncNotification.build(this, session.jobProgress.value)
            } else {
                SxmicSyncNotification.build(this, work, computerOf(work.deviceId))
            },
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
    }

    /** Nothing is lost: a stored transfer starts again with a later answer, and accepted work goes on in the process. */
    private fun refused() {
        session.noteServiceRefused()
        stopNow()
    }

    private fun computerOf(deviceId: String?): String? = session.computers.list.value.byDevice(deviceId)?.label

    /** Android 15 and later: the dataSync time limit was reached. The service must stop within seconds. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        // stayFor then says so and stops the service.
        session.work.stopAtLimit()
        val transfer = runner
        if (transfer == null || !session.serviceRunning.value) return
        transfer.cancel()
        runner = null
        session.launchDetached {
            session.pauseAtLimit()?.let {
                val kind = SxmicRequestKind.fromWire(it.kind)
                SxmicNotices.showLimit(applicationContext, kind, computerOf(it.deviceId))
            }
            withContext(Dispatchers.Main) { stopNow() }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        releaseHolds()
        super.onDestroy()
    }

    /** Stays in the foreground until [work] has ended, and says how. */
    private fun stayFor(work: SxmicWork) {
        runner = scope.launch {
            do {
                // Work reports no progress, so the lock is refreshed here while it runs.
                acquireWakeLock()
                val ended = withTimeoutOrNull(WAKE_LOCK_REFRESH_MS) { session.work.running.first { work !in it } }
            } while (ended == null)
            session.work.ending(work)?.let {
                SxmicNotices.showEnding(applicationContext, work.kind, it, computerOf(work.deviceId))
            }
            leave()
        }
    }

    /** The runner is done: stops the service, unless something was accepted while it ended. */
    private suspend fun leave() = withContext(Dispatchers.Main) {
        runner = null
        val next = session.work.running.value.firstOrNull() ?: return@withContext stopNow()
        session.setServiceRunning(false)
        goForeground(next)
        stayFor(next)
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
            if (job == null || api == null) return@launch leave()
            // The computer may get another address while it is sent to, whether or not synthX is on screen.
            val following = launch {
                launch { sxmicNetworkChanges(applicationContext).collect { session.retrySoon() } }
                session.followAddresses()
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
                onReach = session::noteTransferReach,
                record = session.jobRecord,
            ).run(job.jobId)
            following.cancel()
            val computer = computerOf(job.deviceId)
            val result =
                session.jobRecord.ended(job.requestId, outcome, api, session.state.value.serverAheadMillis)
            session.settle(job, outcome, result)
            sxmicEnding(outcome)?.let {
                val kind = SxmicRequestKind.fromWire(job.kind)
                SxmicNotices.showEnding(applicationContext, kind, it, computer, result)
            }
            if (outcome == SxmicRunOutcome.PcUnreachable) session.reportOwedPause()
            session.pingSoon()
            leave()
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
            session.recordPause(reason)
            withContext(Dispatchers.Main) { stopNow() }
            session.reportOwedPause()
        }
    }

    /** Cancel: the job ends here at once, whether or not its computer answers. */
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
        // A start that is on its way keeps the service: it must reach startForeground.
        stopSelf(lastStartId)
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
        private const val ACTION_WORK = "com.v1per.synthx.sxmic.WORK"
        private const val WAKE_LOCK_TAG = "synthX:sxmicTransfer"
        private const val WAKE_LOCK_TIMEOUT_MS = 10 * 60 * 1_000L
        private const val WAKE_LOCK_REFRESH_MS = WAKE_LOCK_TIMEOUT_MS / 2
        private const val NOTIFY_EVERY_MS = 1_000L

        /** Starts the stored job. False when Android refuses (the app is not in front). */
        fun start(context: Context): Boolean = start(context, Intent(context, SxmicSyncService::class.java))

        /** Keeps the app in the foreground while the accepted work runs. False when Android refuses. */
        fun startForWork(context: Context): Boolean =
            start(context, Intent(context, SxmicSyncService::class.java).setAction(ACTION_WORK))

        private fun start(context: Context, intent: Intent): Boolean =
            sxmicForegroundAllowed { ContextCompat.startForegroundService(context, intent) }

        internal fun stopIntent(context: Context): Intent =
            Intent(context, SxmicSyncService::class.java).setAction(ACTION_STOP)

        internal fun cancelIntent(context: Context): Intent =
            Intent(context, SxmicSyncService::class.java).setAction(ACTION_CANCEL)
    }
}
