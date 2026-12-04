package com.v1per.synthx.playback

import com.v1per.synthx.data.repository.QueueSource

/**
 * The listening-history state machine: turns player events and the engine's recorded causes into
 * [ListenSink] writes. Pure and main-thread-confined; [ListenHistoryRecorder] feeds it from the
 * playback service's player and from the engine.
 *
 * A play opens the first time its slot actually plays (never on load, so a restored or skipped-to
 * slot that is never started writes nothing) and stays open across pauses, seeks and buffering. Its
 * playing time is [ListenClock.elapsedMs] summed over the spans the player reported playing, so a
 * seek or a stall adds nothing. Progress is written on pause, on [checkpoint] and when the play
 * closes; every write stamps `ended_at` with [ListenClock.wallMs].
 *
 * The cause of a move to a new slot comes from [noteCause], recorded where the engine issues the
 * command for that slot. A natural move (Media3's auto or repeat transition) is always
 * [ListenCause.TRACKDONE]; any other move without a matching cause is [ListenCause.UNKNOWN].
 */
internal class ListenSession(private val clock: ListenClock, private val sink: ListenSink) {

    private class OpenPlay(val token: Long, var accumulatedMs: Long, var playingSince: Long?)

    private data class Cause(val slotId: String?, val cause: ListenCause)

    private var isPlaying = false
    private var currentSlotId: String? = null
    private var currentSongId: String? = null
    private var pendingStart: ListenReason? = null
    private var pendingCause: Cause? = null
    private var open: OpenPlay? = null
    private var nextToken = 1L
    private var anyPlayOpened = false

    /** The app's shuffle flag, recorded on each play when it opens. */
    var shuffle: Boolean = false

    /** The current queue's source, recorded on each play when it opens. */
    var source: QueueSource? = null

    val hasOpenPlay: Boolean get() = open != null

    /**
     * The cause of the next move to [targetSlotId] (null: whichever slot the next move lands on).
     * Replaces any earlier unused cause; consumed by the next slot change.
     */
    fun noteCause(targetSlotId: String?, cause: ListenCause) {
        pendingCause = Cause(targetSlotId, cause)
    }

    /**
     * The current slot starts over without a slot change (Previous restarting it, or a skip that lands
     * on the same slot): the open play ends with [cause]'s end reason and the next starts with its
     * start reason, at once when the player is playing.
     */
    fun restartCurrent(cause: ListenCause) {
        close(cause.end)
        pendingStart = cause.start
        if (isPlaying) openPlay()
    }

    /**
     * The player moved to [slotId] (null: nothing loaded) holding [songId]. [natural] is a Media3 auto
     * or repeat transition. Any other move to the slot already current is a timeline edit around it
     * and only refreshes its song id.
     */
    fun onTransition(slotId: String?, songId: String?, natural: Boolean) {
        if (!natural && slotId == currentSlotId) {
            if (songId != null) currentSongId = songId
            return
        }
        val noted = pendingCause
        pendingCause = null
        val cause = when {
            natural -> ListenCause.TRACKDONE
            noted != null && (noted.slotId == null || noted.slotId == slotId) -> noted.cause
            else -> ListenCause.UNKNOWN
        }
        close(cause.end)
        currentSlotId = slotId
        currentSongId = songId
        pendingStart = cause.start
        if (isPlaying) openPlay()
    }

    fun onIsPlayingChanged(playing: Boolean) {
        if (playing == isPlaying) return
        isPlaying = playing
        val play = open
        if (playing) {
            if (play == null) openPlay() else play.playingSince = clock.elapsedMs()
        } else if (play != null) {
            accumulate(play, stillPlaying = false)
            write(play, ListenReason.UNKNOWN)
        }
    }

    /** The periodic save: an open, playing play writes its progress so far. */
    fun checkpoint() {
        val play = open ?: return
        if (!isPlaying) return
        accumulate(play, stillPlaying = true)
        write(play, ListenReason.UNKNOWN)
    }

    /** The queue played out to its end: the play is done, and a later Play starts with playbtn. */
    fun onQueueEnded() {
        close(ListenReason.TRACKDONE)
        pendingStart = ListenReason.PLAYBTN
    }

    /**
     * The current song failed: its play ends with trackerror. An error skip records its own cause for
     * the next slot; staying on the failed song, a later Play starts with playbtn.
     */
    fun onPlaybackError() {
        close(ListenReason.TRACKERROR)
        pendingStart = ListenReason.PLAYBTN
    }

    /** The session is torn down: the open play ends with logout. */
    fun closeForTeardown() {
        close(ListenReason.LOGOUT)
        pendingStart = ListenReason.PLAYBTN
        pendingCause = null
    }

    /**
     * The player is released after [closeForTeardown]: its later callbacks never arrive, so the session
     * forgets the slot and the playing state, and the next player starts from nothing.
     */
    fun onPlayerReleased() {
        closeForTeardown()
        isPlaying = false
        currentSlotId = null
        currentSongId = null
    }

    private fun openPlay() {
        currentSlotId ?: return
        val songId = currentSongId ?: return
        var start = pendingStart ?: ListenReason.UNKNOWN
        // appload belongs to the first play of a process only.
        if (start == ListenReason.APPLOAD && anyPlayOpened) start = ListenReason.PLAYBTN
        pendingStart = null
        anyPlayOpened = true
        val play = OpenPlay(nextToken++, accumulatedMs = 0L, playingSince = if (isPlaying) clock.elapsedMs() else null)
        open = play
        sink.open(ListenOpen(play.token, songId, clock.wallMs(), start, shuffle, source))
    }

    private fun close(reasonEnd: ListenReason) {
        val play = open ?: return
        accumulate(play, stillPlaying = false)
        open = null
        write(play, reasonEnd)
    }

    private fun accumulate(play: OpenPlay, stillPlaying: Boolean) {
        val now = clock.elapsedMs()
        play.playingSince?.let { since -> play.accumulatedMs += (now - since).coerceAtLeast(0L) }
        play.playingSince = if (stillPlaying) now else null
    }

    private fun write(play: OpenPlay, reasonEnd: ListenReason) {
        sink.progress(ListenProgress(play.token, clock.wallMs(), play.accumulatedMs, reasonEnd))
    }
}
