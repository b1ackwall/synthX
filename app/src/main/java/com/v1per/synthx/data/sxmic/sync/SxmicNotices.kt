package com.v1per.synthx.data.sxmic.sync

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.annotation.StringRes
import androidx.core.app.NotificationCompat
import com.v1per.synthx.R
import com.v1per.synthx.data.sxmic.SxmicRequestKind

/**
 * The notifications the transfer service leaves behind: ordinary ones on its channel that can be swiped away, with the
 * computer's name and never a song detail. Tapping one opens the sXmic page.
 */
internal object SxmicNotices {
    /** Next to [SxmicSyncNotification.NOTIFICATION_ID]. */
    const val LIMIT_ID = 1004
    const val ENDED_ID = 1005

    /** MainActivity opens the sXmic page for an intent with this action. */
    const val ACTION_OPEN_PAGE = "com.v1per.synthx.sxmic.OPEN"
    private const val OPEN_PAGE_REQUEST_CODE = 3

    /** Android's time limit stopped a transfer that goes on by itself when synthX next connects. */
    fun showLimit(context: Context, kind: SxmicRequestKind, computer: String?) =
        show(context, LIMIT_ID, context.getString(kindText(kind)), SxmicLine(R.string.sxmic_notice_limit), computer)

    fun clearLimit(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.cancel(LIMIT_ID)
    }

    /**
     * Says how a job ended, when synthX is not on screen. What the time limit stopped for good is said in any case: it
     * has to be started again. [result] is the recorded transaction of a transfer or delivery: its numbers are said.
     */
    fun showEnding(
        context: Context,
        kind: SxmicRequestKind,
        ending: SxmicEnding,
        computer: String?,
        result: SxmicTransactionEntity? = null,
    ) {
        if (ending != SxmicEnding.TIME_LIMIT && isOnScreen()) return
        val text = result?.let(::sxmicResultLine) ?: SxmicLine(endingText(ending))
        show(context, ENDED_ID, context.getString(kindText(kind)), text, computer)
    }

    /** The last job's ending is old news once another one starts. */
    fun clearEnding(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.cancel(ENDED_ID)
    }

    private fun show(context: Context, id: Int, title: String, text: SxmicLine, computer: String?) {
        SxmicSyncNotification.createChannel(context)
        val message = text.read(context.resources)
        val notification: Notification = NotificationCompat.Builder(context, SxmicSyncNotification.CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setSubText(computer)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setAutoCancel(true)
            // A bundle that Android makes by itself opens the app's first page when tapped, so each stands alone.
            .setGroup("sxmic_notice_$id")
            .setContentIntent(openPage(context))
            .build()
        context.getSystemService(NotificationManager::class.java)?.notify(id, notification)
    }

    private fun openPage(context: Context): PendingIntent? {
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)?.component ?: return null
        val intent = Intent(ACTION_OPEN_PAGE)
            .setComponent(launch)
            .addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP,
            )
        return PendingIntent.getActivity(context, OPEN_PAGE_REQUEST_CODE, intent, PendingIntent.FLAG_IMMUTABLE)
    }

    /** With an activity in front the process is a foreground one; behind the lock screen or another app it is not. */
    private fun isOnScreen(): Boolean {
        val state = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(state)
        return state.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }

    @StringRes
    internal fun kindText(kind: SxmicRequestKind): Int = when (kind) {
        SxmicRequestKind.METADATA -> R.string.sxmic_kind_metadata

        SxmicRequestKind.DELIVER -> R.string.sxmic_kind_deliver

        SxmicRequestKind.HISTORY -> R.string.sxmic_kind_history

        SxmicRequestKind.HISTORY_UNDO -> R.string.sxmic_kind_history_undo

        SxmicRequestKind.TRANSFER, SxmicRequestKind.LIBRARY_CHECK, SxmicRequestKind.UNKNOWN ->
            R.string.sxmic_kind_transfer
    }

    @StringRes
    internal fun endingText(ending: SxmicEnding): Int = when (ending) {
        SxmicEnding.FINISHED -> R.string.sxmic_notice_finished
        SxmicEnding.FAILED -> R.string.sxmic_notice_failed
        SxmicEnding.CANCELLED -> R.string.sxmic_cancelled_pc_cancelled
        SxmicEnding.CLOSED -> R.string.sxmic_error_request_closed
        SxmicEnding.TIME_LIMIT -> R.string.sxmic_work_time_limit
    }
}
