package com.v1per.synthx.data.sxmic.sync

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.v1per.synthx.R
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import com.v1per.synthx.data.sxmic.SxmicRequestState

/**
 * The transfer service's notification: a low-importance, silent, ongoing notification on the "sXmic transfer"
 * channel, with counts only (never a song title or path). A transfer has a Stop action; accepted work names itself and
 * its computer and offers nothing, because it cannot be resumed.
 */
internal object SxmicSyncNotification {
    const val CHANNEL_ID = "sxmic_transfer"

    /** 1001 is the library scan's, 1002 the restore's. */
    const val NOTIFICATION_ID = 1003

    private const val PERCENT = 100
    private const val STOP_REQUEST_CODE = 1
    private const val OPEN_REQUEST_CODE = 2

    fun createChannel(context: Context) {
        val channel = NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
            .setName(context.getString(R.string.sxmic_channel_name))
            .setDescription(context.getString(R.string.sxmic_channel_description))
            .setShowBadge(false)
            .build()
        NotificationManagerCompat.from(context).createNotificationChannel(channel)
    }

    /** For a transfer or a delivery of vectors. */
    fun build(context: Context, progress: SxmicJobProgress?): Notification {
        val builder = ongoing(context)
            .setContentTitle(context.getString(R.string.sxmic_notification_title))
            .setContentText(text(context, progress))
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                context.getString(R.string.sxmic_action_stop),
                PendingIntent.getService(
                    context,
                    STOP_REQUEST_CODE,
                    SxmicSyncService.stopIntent(context),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
        val percent = progress?.let(::percent)
        if (percent == null) builder.setProgress(0, 0, true) else builder.setProgress(PERCENT, percent, false)
        return builder.build()
    }

    /** For a library send, a delivery of plays or an undo with [computer] (null: its name is not known). */
    fun build(context: Context, work: SxmicWork, computer: String?): Notification {
        val title = when (work.kind) {
            SxmicRequestKind.HISTORY -> R.string.sxmic_notification_history
            SxmicRequestKind.HISTORY_UNDO -> R.string.sxmic_notification_history_undo
            else -> R.string.sxmic_notification_metadata
        }
        return ongoing(context)
            .setContentTitle(context.getString(title, computer ?: context.getString(R.string.sxmic_the_computer)))
            .setProgress(0, 0, true)
            .build()
    }

    private fun ongoing(context: Context): NotificationCompat.Builder {
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        context.packageManager.getLaunchIntentForPackage(context.packageName)?.let { launch ->
            launch.flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
            builder.setContentIntent(
                PendingIntent.getActivity(context, OPEN_REQUEST_CODE, launch, PendingIntent.FLAG_IMMUTABLE),
            )
        }
        return builder
    }

    /** Whole percent of the current phase, or null when there is nothing to measure. */
    private fun percent(progress: SxmicJobProgress): Int? = when {
        progress.bytesTotal > 0 && progress.songsDone < progress.songsTotal ->
            (progress.bytesDone * PERCENT / progress.bytesTotal).toInt()

        progress.vectorsTotal > 0 && progress.phase == PHASE_DELIVER ->
            (progress.vectorsAcked * PERCENT / progress.vectorsTotal).toInt()

        else -> null
    }.let { it?.coerceIn(0, PERCENT) }

    private fun text(context: Context, progress: SxmicJobProgress?): String {
        val resources = context.resources
        return when {
            progress == null -> context.getString(R.string.sxmic_notification_starting)

            progress.reconnecting -> context.getString(R.string.sxmic_notification_reconnecting)

            progress.state == SxmicRequestState.PAUSED -> context.getString(R.string.sxmic_notification_paused)

            progress.computePaused && progress.phase != PHASE_DELIVER && progress.phase != PHASE_RECONCILE ->
                context.getString(
                    if (progress.sendingSongs) R.string.sxmic_paused_sending else R.string.sxmic_paused_waiting,
                )

            progress.queuePosition != null && progress.queuePosition > 0 ->
                context.getString(R.string.sxmic_notification_queued)

            progress.songsTotal > 0 && progress.songsDone < progress.songsTotal ->
                resources.getQuantityString(
                    R.plurals.sxmic_notification_songs,
                    progress.songsTotal.toQuantity(),
                    progress.songsDone,
                    progress.songsTotal,
                )

            progress.phase == PHASE_DELIVER && progress.vectorsTotal > 0 ->
                resources.getQuantityString(
                    R.plurals.sxmic_notification_vectors,
                    progress.vectorsTotal.toQuantity(),
                    progress.vectorsAcked,
                    progress.vectorsTotal,
                )

            progress.phase == PHASE_RECONCILE -> context.getString(R.string.sxmic_notification_checking)

            progress.mayDisconnect -> context.getString(R.string.sxmic_notification_computing)

            else -> context.getString(R.string.sxmic_notification_waiting)
        }
    }

    private fun Long.toQuantity(): Int = coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    private const val PHASE_DELIVER = "delivering"
    private const val PHASE_RECONCILE = "reconciling"
}
