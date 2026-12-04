package com.v1per.synthx.playback

import com.v1per.synthx.data.repository.QueueSource

/** A listen_history `reason_start` or `reason_end` value; [storedValue] is the stored text. */
enum class ListenReason(val storedValue: String) {
    TRACKDONE("trackdone"),
    CLICKROW("clickrow"),
    FWDBTN("fwdbtn"),
    BACKBTN("backbtn"),
    PLAYBTN("playbtn"),
    APPLOAD("appload"),
    ENDPLAY("endplay"),
    LOGOUT("logout"),
    TRACKERROR("trackerror"),
    UNKNOWN("unknown"),
}

/**
 * Why playback moved to a slot: the reason the play it replaces ends with ([end]) and the reason
 * the play of the new slot starts with ([start]). Recorded by the engine where it issues the
 * command, since Media3 reports every engine-driven jump as a plain seek or playlist change.
 */
enum class ListenCause(val end: ListenReason, val start: ListenReason) {
    TRACKDONE(ListenReason.TRACKDONE, ListenReason.TRACKDONE),
    FWDBTN(ListenReason.FWDBTN, ListenReason.FWDBTN),
    BACKBTN(ListenReason.BACKBTN, ListenReason.BACKBTN),
    CLICKROW(ListenReason.ENDPLAY, ListenReason.CLICKROW),
    PLAYBTN(ListenReason.ENDPLAY, ListenReason.PLAYBTN),

    /** The saved queue restored on launch; nothing is open to end. */
    APPLOAD(ListenReason.UNKNOWN, ListenReason.APPLOAD),
    TRACKERROR(ListenReason.TRACKERROR, ListenReason.TRACKERROR),
    UNKNOWN(ListenReason.UNKNOWN, ListenReason.UNKNOWN),
}

/**
 * How a fresh queue was started: [cause] is [ListenCause.CLICKROW] for a song tap and
 * [ListenCause.PLAYBTN] for a Play or Shuffle button; [source] is the queue's source, if any.
 */
data class PlayOrigin(val cause: ListenCause, val source: QueueSource?) {
    companion object {
        /** A fresh play whose caller gave no origin. */
        val UNSPECIFIED = PlayOrigin(ListenCause.UNKNOWN, null)
    }
}

/** Below this much playing time a play counts as skipped, whatever its reasons. */
internal const val LISTEN_SKIP_THRESHOLD_MS = 15_000L

/** How often an open play's progress is saved while it plays. */
internal const val LISTEN_CHECKPOINT_INTERVAL_MS = 10_000L

internal fun isSkippedPlay(msPlayed: Long): Boolean = msPlayed < LISTEN_SKIP_THRESHOLD_MS

/** A new play to insert, identified by [token] until the writer knows its row id. */
internal data class ListenOpen(
    val token: Long,
    val songId: String,
    val endedAt: Long,
    val reasonStart: ListenReason,
    val shuffle: Boolean,
    val source: QueueSource?,
)

/** A progress or end write for the play [token]: [reasonEnd] is UNKNOWN while it is still open. */
internal data class ListenProgress(val token: Long, val endedAt: Long, val msPlayed: Long, val reasonEnd: ListenReason)

/** Where [ListenSession] sends its writes; implementations must not block the caller. */
internal interface ListenSink {
    fun open(play: ListenOpen)

    fun progress(update: ListenProgress)
}

/** [elapsedMs] measures playing time (monotonic); [wallMs] stamps `ended_at` (UTC epoch ms). */
internal interface ListenClock {
    fun elapsedMs(): Long

    fun wallMs(): Long
}
