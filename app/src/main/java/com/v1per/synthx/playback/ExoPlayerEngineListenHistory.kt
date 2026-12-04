package com.v1per.synthx.playback

import com.v1per.synthx.data.repository.QueueSource
import kotlinx.coroutines.launch

// ExoPlayerEngine's side of the listening history: the causes it records where it issues commands,
// and the shuffle flag and queue source it hands to ListenHistoryRecorder.

/**
 * Records [cause] for a navigation command (next, previous, an Up Next tap) about to move playback to
 * [targetSlotId]. A target that is the current slot restarts it rather than changing slots, so the
 * open play ends and a new one starts here.
 */
internal fun ExoPlayerEngine.noteNavigationCause(targetSlotId: String?, cause: ListenCause) {
    if (targetSlotId != null && targetSlotId == _currentSlotId.value) {
        ListenHistoryRecorder.restartCurrent(appContext, cause)
    } else {
        ListenHistoryRecorder.noteCause(appContext, targetSlotId, cause)
    }
}

/** Records [cause] for a queue load (a fresh play or the launch restore) that starts on [startSlotId]. */
internal fun ExoPlayerEngine.noteQueueLoadCause(startSlotId: String, cause: ListenCause, source: QueueSource?) {
    ListenHistoryRecorder.setSource(appContext, source)
    ListenHistoryRecorder.noteCause(appContext, startSlotId, cause)
}

/** The current song failed and the engine reported it (late errors for a left slot excluded). */
internal fun ExoPlayerEngine.noteListenPlaybackError() {
    ListenHistoryRecorder.onPlaybackError(appContext)
}

/** Keeps the recorder's shuffle flag on the engine's for this engine's lifetime. */
internal fun ExoPlayerEngine.startListenHistoryFeeds() {
    engineScope.launch {
        _shuffleEnabled.collect { ListenHistoryRecorder.setShuffle(appContext, it) }
    }
}
