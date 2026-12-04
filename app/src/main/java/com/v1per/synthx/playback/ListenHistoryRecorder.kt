package com.v1per.synthx.playback

import android.content.Context
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import com.v1per.synthx.data.repository.QueueSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The [MediaItem] metadata extra holding the slot's song id, read by the listening history. */
internal const val SONG_ID_EXTRA = "com.v1per.synthx.song_id"

/** The song id [buildMediaItem] put on this item, or null. */
internal fun MediaItem.songIdExtra(): String? = mediaMetadata.extras?.getString(SONG_ID_EXTRA)

/**
 * The process's listening-history recorder: one [ListenSession], fed by [SynthXPlaybackService]'s own
 * player (what is actually loaded and playing, independent of how many engines are connected) and by
 * the engine (why playback moved, the shuffle flag and the queue's source), writing through one
 * [ListenHistoryWriter]. Every entry point runs on the main thread, where both callers already are.
 * While a play is playing, its progress is saved every [LISTEN_CHECKPOINT_INTERVAL_MS].
 */
internal object ListenHistoryRecorder {

    private val clock = object : ListenClock {
        override fun elapsedMs(): Long = SystemClock.elapsedRealtime()

        override fun wallMs(): Long = System.currentTimeMillis()
    }

    private var session: ListenSession? = null
    private var writer: ListenHistoryWriter? = null
    private val playing = MutableStateFlow(false)
    private var tickerJob: Job? = null

    /** Test seam only; always null in production. Used in place of the Room-backed writer. */
    @VisibleForTesting
    @Volatile
    var sinkOverride: ListenSink? = null

    private fun session(context: Context): ListenSession = session ?: run {
        val sink = sinkOverride ?: ListenHistoryWriter(RoomListenHistoryStore(context.applicationContext))
            .also { writer = it }
        ListenSession(clock, sink).also { created ->
            session = created
            tickerJob = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
                periodicCheckpointDriver(playing, LISTEN_CHECKPOINT_INTERVAL_MS).collect { session?.checkpoint() }
            }
        }
    }

    /** The listener [SynthXPlaybackService] adds to its raw player. */
    fun playerListener(context: Context): Player.Listener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            session(context).onTransition(
                slotId = mediaItem?.mediaId?.takeIf { it.isNotEmpty() },
                songId = mediaItem?.songIdExtra(),
                natural = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO ||
                    reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT,
            )
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            session(context).onIsPlayingChanged(isPlaying)
            playing.value = isPlaying
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_ENDED) session(context).onQueueEnded()
        }
    }

    fun noteCause(context: Context, targetSlotId: String?, cause: ListenCause) =
        session(context).noteCause(targetSlotId, cause)

    fun restartCurrent(context: Context, cause: ListenCause) = session(context).restartCurrent(cause)

    fun onPlaybackError(context: Context) = session(context).onPlaybackError()

    fun setShuffle(context: Context, enabled: Boolean) {
        session(context).shuffle = enabled
    }

    fun setSource(context: Context, source: QueueSource?) {
        session(context).source = source
    }

    /** The last owning controller is gone and the player is stopped: the open play ends with logout. */
    fun closeForTeardown() {
        session?.closeForTeardown()
    }

    /** The service releases its player (task removed or destroyed): the open play ends with logout. */
    fun closeForRelease() {
        session?.onPlayerReleased()
        playing.value = false
    }

    /** Restore's teardown: closes the open play, then drains the writer and stops it for good. */
    suspend fun closeAndQuiesceForRestore() {
        withContext(Dispatchers.Main.immediate) { session?.closeForTeardown() }
        writer?.quiesce()
    }

    /** Forgets the session so the next use builds a fresh one (and reads [sinkOverride] again). */
    @VisibleForTesting
    fun resetForTest() {
        tickerJob?.cancel()
        tickerJob = null
        session = null
        writer = null
        playing.value = false
    }
}
