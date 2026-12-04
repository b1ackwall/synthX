package com.v1per.synthx.playback

import android.util.Log
import androidx.media3.common.C
import androidx.media3.session.MediaController
import com.v1per.synthx.data.PlaybackCacheRevision
import com.v1per.synthx.data.repository.QueueSlot
import com.v1per.synthx.data.repository.QueueSlotRecord
import com.v1per.synthx.data.repository.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID
import com.v1per.synthx.data.repository.QueueSourceWrite

private const val TAG = "SynthXQueue"

internal suspend fun ExoPlayerEngine.playQueueInternal(
    songs: List<Song>,
    startIndex: Int,
    shuffle: Boolean?,
    origin: PlayOrigin,
) {
    if (songs.isEmpty()) return
    // Captured BEFORE the snapshot below and the artwork suspension that follows — see
    // reconcileIfRevisionChanged's kdoc. A remap/deletion landing in that window is
    // checked against a cache this call hasn't installed yet, correctly (but now stalely)
    // finds nothing to do, and is discarded; the revision bump alone is what lets this call
    // notice, after installing, that its own snapshot may already be wrong.
    val revisionBeforeSnapshot = PlaybackCacheRevision.current()
    val start = startIndex.coerceIn(0, songs.lastIndex)
    val slots = songs.map { song -> QueueSlot(UUID.randomUUID().toString(), song) }
    val startSlot = slots[start]

    // Only the starting item gets its artwork up front — building bytes for every song in the
    // queue would mean decoding/generating hundreds of bitmaps before a single note plays. The
    // rest are filled in by prefetchArtwork() as they approach.
    val startArtwork = buildArtworkData(startSlot.song)

    // MediaController is main-thread-only and buildArtworkData above may have moved us off it.
    withContext(Dispatchers.Main.immediate) {
        // Waits out a connection still being made or retried rather than dropping
        // the tap; null only once the whole round of attempts has failed.
        val ctrl = awaitController() ?: run {
            reportUnavailable("playQueue")
            return@withContext
        }
        // A fresh play is a user action: a failure in the new queue starts its own burst.
        resetFailureBurst()
        songsBySlotId.clear()
        slots.forEach { songsBySlotId[it.slotId] = it.song }
        artworkLoadedSlotIds.clear()
        artworkLoadedSlotIds.add(startSlot.slotId)

        // Store before timeline: every queue flow is derived from the store, so it has to
        // be correct before the transition callback for the starting item can land. A fresh
        // queue always fully replaces both orders — never merges with whatever existed before.
        val baselineRecords = slots.map { QueueSlotRecord(it.slotId, it.song.id) }
        // An explicit choice lands before the order is built, so flag, order and the one unified
        // write below are a single step — no current slot needed, unlike setShuffleEnabled.
        if (shuffle != null) _shuffleEnabled.value = shuffle
        if (_shuffleEnabled.value) {
            // A fresh play issued while shuffle is already on must actually shuffle the
            // incoming queue rather than leaving the flag true against an unshuffled order;
            // a flag and order that disagree also make re-enabling shuffle later read as a
            // rejected no-op.
            val liveRecords = freshShuffledOrder(baselineRecords, start)
            orderStore.captureFreshShuffled(liveRecords, baselineRecords, writeBaseline = false)
        } else {
            orderStore.captureFresh(baselineRecords, writeBaseline = false)
        }
        refreshQueue()
        publishCurrentSlot(startSlot.slotId)
        refreshCurrentIndex()

        val playIndex = orderStore.indexOfSlot(startSlot.slotId).coerceAtLeast(0)
        noteQueueLoadCause(startSlot.slotId, origin.cause, origin.source)
        seedWindow(playIndex, C.TIME_UNSET, startArtwork)
        ctrl.play()

        refreshUpcomingQueue()
        refreshNavigationState()
        // The new queue is installed and its Up Next published: a new generation (Up Next to the top).
        _queueGeneration.value++
        _isQueueCustomized.value = false
        // Baseline + active order + shuffle + repeat + cursor, all in one atomic write.
        persistUnifiedQueueState(QueueSourceWrite.Set(origin.source))
        prefetchArtwork()
    }
    // After install, not inside the Main.immediate block above: reconciliation does its own
    // suspending DB read and re-enters Main.immediate itself.
    reconcileIfRevisionChanged(revisionBeforeSnapshot)
}

/**
 * Restores without playing, whatever the player's playWhenReady held before: it is cleared ahead of
 * the new timeline, so `MediaController.prepare` buffers to STATE_READY and the mini player comes up
 * loaded and paused (Apple Music's behaviour) and the user starts it.
 *
 * A saved cursor whose queue has no surviving slot still brings back its modes ([adoptSavedModes]);
 * a read that fails leaves them unknown. A restored queue comes back with its customised-queue flag.
 *
 * The library can change while the restore waits for artwork, the baseline read and the session
 * (a launch scan that gives a changed file a new id repoints the saved rows and publishes a remap
 * this engine, with nothing installed yet, cannot apply). When [PlaybackCacheRevision] moved during
 * those waits, the saved rows are read once more just before installing, so the queue installed is
 * the one the rows now hold. One re-read at most: a change during the re-read is left to the
 * reconciliation after the install.
 */
internal suspend fun ExoPlayerEngine.restoreSavedQueueInternal() {
    Log.d(TAG, "Queue restore begin")
    // See playQueueInternal's identical capture — this path has THREE suspension points before
    // install (restored-songs read, artwork, baseline read), each an equally valid window for a
    // revision bump to land in.
    var revisionBeforeSnapshot = PlaybackCacheRevision.current()
    var read = readSavedQueue() ?: return
    var installed = false

    withContext(Dispatchers.Main.immediate) {
        // Same wait as playQueueInternal, so a launch-time restore survives a failed first
        // connection attempt that a retry then recovers. Logged rather than surfaced on errors:
        // nobody tapped anything to restore.
        val ctrl = awaitController() ?: run {
            Log.w(TAG, "Queue restore skipped: could not connect to the playback session")
            return@withContext
        }
        if (PlaybackCacheRevision.current() != revisionBeforeSnapshot) {
            Log.d(TAG, "Queue restore: the library changed during the wait; reading the saved queue again")
            revisionBeforeSnapshot = PlaybackCacheRevision.current()
            read = readSavedQueue() ?: return@withContext
        }
        // Not restored over an in-progress session: the user has already started something, and
        // replacing it with last session's queue would be a surprise.
        if (ctrl.mediaItemCount > 0) {
            Log.d(
                TAG,
                "Queue restore skipped: adopting existing running timeline; " +
                    "slot=${_currentSlotId.value}, queue=${orderStore.size}",
            )
            return@withContext
        }
        installRestoredQueue(ctrl, read)
        installed = true
    }
    // Only when this call actually installed a snapshot — the "adopting existing running
    // timeline" bail-out above did not, and has nothing here for a revision bump to invalidate.
    if (installed) reconcileIfRevisionChanged(revisionBeforeSnapshot)
}

/** A saved queue read for installing: the queue, its start song's artwork and the baseline order. */
private class SavedQueueRead(
    val restored: QueuePersistence.RestoredQueue,
    val startArtwork: ByteArray,
    val baseline: List<QueueSlot>,
)

/**
 * Reads the saved queue, its start song's artwork and its baseline order; null when there is no
 * queue to install, after applying the saved modes of a cursor whose queue has no surviving slot.
 */
private suspend fun ExoPlayerEngine.readSavedQueue(): SavedQueueRead? {
    val restored = when (val read = persistence.loadRestore()) {
        is QueuePersistence.RestoreRead.Queue -> read.queue

        is QueuePersistence.RestoreRead.ModesOnly -> {
            Log.d(TAG, "Queue restore: no surviving queue; applying the saved modes")
            adoptSavedModes(read)
            return null
        }

        QueuePersistence.RestoreRead.Empty -> {
            Log.d(TAG, "Queue restore: no persisted queue; starting fresh")
            return null
        }
    }
    val startSlot = restored.slots[restored.startIndex]
    Log.d(
        TAG,
        "Queue restore loaded: songs=${restored.slots.size}, startIndex=${restored.startIndex}, " +
            "slot=${startSlot.slotId}",
    )
    val startArtwork = buildArtworkData(startSlot.song)
    // Loaded alongside the active queue rather than derived from it — baseline legitimately
    // differs from the active list while shuffle is on, so it needs its own read, not a
    // recomputation. A failed or stale read is made safe by the repair in adoptRestoredOrders.
    val baseline = persistence.loadBaselineQueue()
    return SavedQueueRead(restored, startArtwork, baseline)
}

/** Installs [read] paused on [ctrl]; main thread, with no suspension, so nothing interleaves. */
private fun ExoPlayerEngine.installRestoredQueue(ctrl: MediaController, read: SavedQueueRead) {
    val restored = read.restored
    val startSlot = restored.slots[restored.startIndex]
    songsBySlotId.clear()
    restored.slots.forEach { songsBySlotId[it.slotId] = it.song }
    artworkLoadedSlotIds.clear()
    artworkLoadedSlotIds.add(startSlot.slotId)

    // Plain field sets — no media3 involvement, no rebuild. The active order just loaded
    // already reflects whatever order (shuffled or not) the app last saved,
    // with its session extras and reorder flag.
    adoptRestoredOrders(restored, read.baseline, currentSlotId = startSlot.slotId)
    // Repeat has to be adopted here rather than left to the callback `ctrl.repeatMode =`
    // below triggers, because the window built a few lines down reads it for its
    // repeat-all wraparound rule.
    _repeatMode.value = restored.repeatMode.toRepeatMode()
    // Populate queue state before publishing cursor identity, as defense in depth for any
    // consumer that depends on that ordering.
    refreshQueue()
    publishCurrentSlot(startSlot.slotId)
    refreshCurrentIndex()

    // The session player outlives the Activity, so it can still be set to play.
    ctrl.playWhenReady = false
    noteQueueLoadCause(startSlot.slotId, ListenCause.APPLOAD, restored.source)
    seedWindow(restored.startIndex, restored.positionMs, read.startArtwork)
    ctrl.repeatMode = restored.repeatMode

    // Not routed through onQueueStructureChanged: the persist below is conditional, and a
    // restore is not an edit. The customised-queue flag comes back with the orders above.
    refreshUpcomingQueue()
    refreshNavigationState()
    // The stored rows disagree with what actually loaded — rewrite them so the saved cursor
    // and the queue cannot drift further apart on the next restore. Written from the order
    // store, which is the full restored order, not from the window just seeded. The cursor
    // names the start slot just chosen; the stored customised-queue flag is kept.
    if (restored.droppedCount > 0) {
        Log.i(
            ExoPlayerEngine.TAG,
            "Restored ${restored.slots.size} queue items, " +
                "${restored.droppedCount} no longer available",
        )
        persistence.saveQueueRecords(
            slots = orderStore.live,
            currentSlotId = startSlot.slotId,
            positionMs = restored.positionMs,
            extras = orderStore.extras,
            shuffleReordered = orderStore.shuffleReordered,
        )
    }
    prefetchArtwork()
    Log.d(
        TAG,
        "Queue restore complete: song=${_currentSong.value?.id}, " +
            "slot=${_currentSlotId.value}, queue=${orderStore.size}",
    )
}

/**
 * The saved modes of a cursor whose queue has no surviving slot, applied once the session is
 * connected: shuffle as the flag only (nothing is pending, so no order changes), repeat on the
 * engine and on the session when a controller exists. A session that already holds a queue, or a
 * queue this engine started meanwhile, keeps its own modes.
 */
private suspend fun ExoPlayerEngine.adoptSavedModes(modes: QueuePersistence.RestoreRead.ModesOnly) {
    withContext(Dispatchers.Main.immediate) {
        val ctrl = awaitController()
        if (!orderStore.isEmpty || (ctrl?.mediaItemCount ?: 0) > 0) return@withContext
        _shuffleEnabled.value = modes.shuffleEnabled
        _repeatMode.value = modes.repeatMode.toRepeatMode()
        ctrl?.repeatMode = modes.repeatMode
    }
}

/**
 * Builds the first window of a session and hands it to the player in one `setMediaItems`.
 * Distinct from [rebuildWindowAround] only in that it carries pre-fetched artwork for the
 * starting item and leaves `play()`/`prepare()` sequencing to the caller, so the restore path
 * can come up paused.
 */
private fun ExoPlayerEngine.seedWindow(startIndex: Int, positionMs: Long, startArtwork: ByteArray) {
    val ctrl = controller ?: return
    val startSlotId = orderStore.slotAt(startIndex)?.slotId ?: return
    val window = computeWindow(
        live = orderStore.live,
        currentIndex = startIndex,
        wrapAround = _repeatMode.value == RepeatMode.All,
    )
    val windowStart = window.indexOfFirst { it.slotId == startSlotId }.coerceAtLeast(0)
    ctrl.setMediaItems(
        window.mapNotNull { record ->
            songsBySlotId[record.slotId]?.let { song ->
                buildMediaItem(
                    record.slotId,
                    song,
                    if (record.slotId == startSlotId) startArtwork else null,
                )
            }
        },
        windowStart,
        positionMs,
    )
    ctrl.prepare()
}
