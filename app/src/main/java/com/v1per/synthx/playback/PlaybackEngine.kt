package com.v1per.synthx.playback

import com.v1per.synthx.data.repository.Song
import com.v1per.synthx.data.repository.QueueSlot
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf

/** One-off playback failures, surfaced to the UI as transient messages. */
sealed class PlaybackError {
    data class PlaybackFailed(val songTitle: String) : PlaybackError()

    /**
     * A request that needs the playback session could not reach it: the engine is between
     * connection attempts to [SynthXPlaybackService] and a queue insert can't wait, or a queue
     * load waited out a whole round of attempts without one succeeding.
     */
    data object ServiceUnavailable : PlaybackError()
}

/** Queue repeat behaviour, mapped 1:1 onto media3's Player.REPEAT_MODE_* constants. */
enum class RepeatMode {
    Off,
    All,
    One,
}

interface PlaybackEngine {
    val isPlaying: Flow<Boolean>

    /**
     * True while ExoPlayer is rebuffering (STATE_BUFFERING) — a stalled/slow-storage track,
     * distinct from an intentional pause. UI consumers show a spinner in place of the
     * play/pause icon rather than leaving the two states visually identical.
     */
    val isBuffering: Flow<Boolean>

    /**
     * True from the moment the queue runs out naturally (last song finished, nothing next) until
     * playback moves again. The current song stays published in that state — the player sits
     * paused on the last track — so "there is a current song" does not imply "there is a
     * queue still worth prompting about or inserting into". Defaults to never-ended for
     * engines that have no such state.
     */
    val isQueueEnded: Flow<Boolean> get() = flowOf(false)

    /** Content identity ([Song.id]) of the current slot, used for library-row highlighting. */
    val currentSongId: Flow<String?>

    /** Fully resolved current song, published by the engine from its slot-to-song lookup. */
    val currentSong: Flow<Song?>
    val currentPosition: Flow<Long>
    val duration: Flow<Long>
    val errors: Flow<PlaybackError>

    /**
     * The full intended play order, in its entirety; app-managed shuffle physically reorders
     * these slots. Note this is *not* what the player has loaded — implementations are free to
     * keep only a bounded window of it live (see [ExoPlayerEngine]'s
     * [QueueOrderStore]/`maintainWindow`) — but it is the order playback will actually follow.
     */
    val queue: Flow<List<QueueSlot>>

    /** Index into [queue] of the item currently playing, or -1 when the queue is empty. */
    val currentIndex: Flow<Int>

    /**
     * The real forward playback order starting immediately after the current item, and
     * excluding it — i.e. exactly what [next] will walk through, one call at a time — for the
     * whole rest of the queue, not just the part the player currently holds. When
     * [shuffleEnabled] is on this is shuffle order: the order is app-managed end to end, so
     * what this shows is what actually plays next rather than a display-only approximation.
     */
    val upcomingQueue: Flow<List<QueueSlot>>

    val shuffleEnabled: Flow<Boolean>

    /**
     * True while the user has moved a song in the shuffled queue since the last shuffle toggle or
     * fresh play. Turning shuffle off then puts the moved songs back in their original order,
     * which the app asks about first. Saved with the queue, so it survives a restart.
     */
    val shuffleReorderedByUser: Flow<Boolean>
    val repeatMode: Flow<RepeatMode>

    /**
     * Whether [next] would move to a genuinely different item. False only at the end of
     * the queue with repeat off; Repeat All wraps and Repeat One is treated as always
     * having a next (media3's own navigation ignores repeat-one's looping, but a track a
     * user is repeating is one they'd still expect to be able to skip off of).
     */
    val hasNext: Flow<Boolean>

    /**
     * Whether [previous] would do anything — true whenever a current item exists. Always
     * true during active playback: with nothing before it to jump to, [previous] restarts
     * the current item instead of doing nothing (see [previous]'s kdoc).
     */
    val hasPrevious: Flow<Boolean>

    /**
     * True once the queue has been hand-modified since it was last set wholesale — by
     * [playNext], [addToQueue], [moveQueueItem] or [removeQueueItem]; a shuffle toggle or a song
     * deletion does not set it. Saved with the queue: a restore and the adoption of a running
     * session bring it back, and the next [playQueue] puts it back to false.
     */
    val isQueueCustomized: Flow<Boolean>

    /**
     * A counter that goes up by one each time a whole new play order is installed: when a fresh
     * [playQueue] has installed its queue, and when a [setShuffleEnabled] toggle is applied. Nothing
     * else moves it: Play Next, Add to Queue, a move or a remove, a track change, an auto-skip, a
     * refused toggle, the restore of the saved queue and the adoption of a running session leave it as
     * it is. The Up Next list scrolls to its top when the value changes.
     *
     * [upcomingQueue] is published before the counter, in the same main-thread step, so a screen that
     * reacts to the change already holds the new order. A [StateFlow] so a screen reads the current
     * value on its first frame and never takes the first value it sees for a change.
     */
    val queueGeneration: StateFlow<Long>

    /**
     * Replaces the whole queue with [songs] and starts playing at [startIndex]. A non-null
     * [shuffle] sets the shuffle flag as part of the same replacement (shuffled: [startIndex]
     * first, the rest shuffled after it; unshuffled: list order); null keeps the current flag.
     */
    suspend fun playQueue(songs: List<Song>, startIndex: Int, shuffle: Boolean? = null)

    /**
     * [playQueue] with how the queue was started ([origin]), which the listening history records for
     * its first song and for every play of the queue.
     */
    suspend fun playQueue(songs: List<Song>, startIndex: Int, shuffle: Boolean?, origin: PlayOrigin) =
        playQueue(songs, startIndex, shuffle)

    /**
     * Reloads the queue persisted by the previous session and prepares it *paused*, at the
     * saved item and position. A no-op when nothing was saved.
     */
    suspend fun restoreSavedQueue()

    /** Snapshots the current item index and position so a restart can resume there. */
    fun persistPlaybackState()

    fun next()

    /** [next] on behalf of a tapped song (Keep), which the listening history records as a song tap. */
    fun nextFromTap() = next()

    /**
     * Restarts the current item if more than
     * [media3's default 3s][androidx.media3.common.C.DEFAULT_MAX_SEEK_TO_PREVIOUS_POSITION_MS]
     * into it, otherwise jumps to the actual previous queue item — standard player
     * convention (Apple Music, Spotify), and it likewise falls back to restarting the current
     * item when there is no previous one.
     *
     * How far back "previous" can walk is bounded by whatever history the implementation keeps
     * loaded — for [ExoPlayerEngine] that is [WINDOW_BACK] items, after which this restarts the
     * current item rather than extending the loaded window backwards. An accepted, deliberate
     * limit: extending it would mean a timeline mutation in the middle of exactly the kind of
     * rapid interaction windowing exists to keep cheap.
     */
    fun previous()

    /**
     * Suspend so implementations can order the reorder against the main thread rather than
     * assuming a caller's dispatcher — [ExoPlayerEngine] confines the whole operation to
     * `Main.immediate`, since it is a records-only list permutation plus a bounded window
     * reconciliation. Always executes: in-app callers go through
     * [PlaybackViewModel.setShuffleEnabled] or [PlaybackViewModel.toggleShuffle], which ask before
     * discarding a reorder.
     */
    suspend fun setShuffleEnabled(enabled: Boolean)

    /**
     * Refused, changing nothing, while the engine is not connected to its playback session; the
     * refusal is reported on [errors] as [PlaybackError.ServiceUnavailable].
     */
    fun setRepeatMode(mode: RepeatMode)

    /**
     * The repeat mode at this moment, including a [setRepeatMode] that has not yet come back
     * through [repeatMode]: what a repeat button steps from.
     */
    fun currentRepeatMode(): RepeatMode

    /**
     * Inserts [song] directly after the current item. Returns `false`, leaving the queue
     * untouched, when the engine is not connected to its playback session — the failure is
     * also reported on [errors] as [PlaybackError.ServiceUnavailable].
     */
    fun playNext(song: Song): Boolean

    /** Appends [song] to the end of the queue. Same `false` contract as [playNext]. */
    fun addToQueue(song: Song): Boolean

    /**
     * Moves the item identified by [slotId] to [toIndex] within [upcomingQueue], leaving
     * playback running. Honoured whether or not shuffle is enabled — ordering is app-managed
     * end to end, so a reorder while shuffled is a safe (if temporary, per spec) edit of the
     * live order — and honoured whether or not either position is currently loaded into the
     * player, since both are resolved against the full order rather than a timeline index.
     *
     * Identified by stable slot id, like [removeQueueItem] — a position
     * captured by the UI at drag-start can be invalidated by any queue mutation landing before
     * the move actually executes (auto-advance, a deletion, another reorder), and acting on a
     * stale one moves the wrong song. Implementations must resolve [slotId]'s position fresh, at
     * call time, from their own live queue state, and reject the move outright if [slotId] no
     * longer exists there. [toIndex] remains a plain position — only the source needs identity.
     */
    fun moveQueueItem(slotId: String, toIndex: Int)

    /**
     * Removes the item with [slotId] from [upcomingQueue]. Safe under shuffle.
     *
     * Identified by stable slot id rather than by position. Removal is the destructive one:
     * a position captured by the UI can be invalidated by any queue mutation that lands
     * first, and acting on a stale one removes the wrong song permanently. Implementations
     * must resolve the position fresh, at call time, from their own live queue state.
     */
    fun removeQueueItem(slotId: String)

    /**
     * Jumps playback to the item identified by [slotId] in [upcomingQueue] and plays it.
     *
     * Identified by stable slot id, not a display index — the same
     * argument [removeQueueItem]'s doc comment makes applies here just as much: a position
     * captured at tap time can name a different song by the time this actually executes.
     * Implementations must resolve [slotId] fresh, at call time, and reject the jump outright
     * (a no-op) if [upcomingQueue] does not hold it. Refused like [setRepeatMode] while the
     * engine is not connected to its playback session.
     */
    fun seekToQueueItem(slotId: String)

    fun pause()
    fun resume()

    /** The seek bar's seek within the current song. Refused like [setRepeatMode] while not connected. */
    fun seekTo(positionMs: Long)
    fun release()

    /**
     * The re-sync each time the Activity reaches STARTED: re-verifies the whole cache against the
     * database regardless of whether anything has actually been missed — the general-purpose
     * backstop for a missed/interrupted event emission that a revision comparison alone cannot
     * catch (see [com.v1per.synthx.data.PlaybackCacheRevision]'s kdoc).
     */
    suspend fun reconcileWithDatabase()
}
