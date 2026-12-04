package com.v1per.synthx.playback

import com.v1per.synthx.data.repository.Song
import com.v1per.synthx.data.repository.QueueSlot
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

class PlaybackController(private val engine: PlaybackEngine) {

    val isPlaying: Flow<Boolean> = engine.isPlaying
    val isBuffering: Flow<Boolean> = engine.isBuffering
    val isQueueEnded: Flow<Boolean> = engine.isQueueEnded
    val currentSongId: Flow<String?> = engine.currentSongId
    val currentSong: Flow<Song?> = engine.currentSong
    val currentPosition: Flow<Long> = engine.currentPosition
    val duration: Flow<Long> = engine.duration
    val errors: Flow<PlaybackError> = engine.errors
    val queue: Flow<List<QueueSlot>> = engine.queue
    val currentIndex: Flow<Int> = engine.currentIndex
    val upcomingQueue: Flow<List<QueueSlot>> = engine.upcomingQueue
    val shuffleEnabled: Flow<Boolean> = engine.shuffleEnabled
    val shuffleReorderedByUser: Flow<Boolean> = engine.shuffleReorderedByUser
    val repeatMode: Flow<RepeatMode> = engine.repeatMode
    val hasNext: Flow<Boolean> = engine.hasNext
    val hasPrevious: Flow<Boolean> = engine.hasPrevious
    val isQueueCustomized: Flow<Boolean> = engine.isQueueCustomized

    /** The engine's own flow, passed through; see [PlaybackEngine.queueGeneration]. */
    val queueGeneration: StateFlow<Long> = engine.queueGeneration

    suspend fun playQueue(songs: List<Song>, startIndex: Int, shuffle: Boolean? = null) =
        engine.playQueue(songs, startIndex, shuffle)
    suspend fun playQueue(songs: List<Song>, startIndex: Int, shuffle: Boolean?, origin: PlayOrigin) =
        engine.playQueue(songs, startIndex, shuffle, origin)
    suspend fun restoreSavedQueue() = engine.restoreSavedQueue()
    fun persistPlaybackState() = engine.persistPlaybackState()
    fun next() = engine.next()
    fun nextFromTap() = engine.nextFromTap()
    fun previous() = engine.previous()
    suspend fun setShuffleEnabled(enabled: Boolean) = engine.setShuffleEnabled(enabled)
    fun setRepeatMode(mode: RepeatMode) = engine.setRepeatMode(mode)

    /** See [PlaybackEngine.currentRepeatMode]. */
    fun currentRepeatMode(): RepeatMode = engine.currentRepeatMode()
    fun playNext(song: Song): Boolean = engine.playNext(song)
    fun addToQueue(song: Song): Boolean = engine.addToQueue(song)

    /** Identity-based, not index-based — see [PlaybackEngine.moveQueueItem] for why. */
    fun moveQueueItem(slotId: String, toIndex: Int) = engine.moveQueueItem(slotId, toIndex)

    /** Identity-based, not index-based — see [PlaybackEngine.removeQueueItem] for why. */
    fun removeQueueItem(slotId: String) = engine.removeQueueItem(slotId)

    /** Identity-based, not index-based — see [PlaybackEngine.seekToQueueItem] for why. */
    fun seekToQueueItem(slotId: String) = engine.seekToQueueItem(slotId)
    fun pause() = engine.pause()
    fun resume() = engine.resume()
    fun seekTo(positionMs: Long) = engine.seekTo(positionMs)
    fun release() = engine.release()
    suspend fun reconcileWithDatabase() = engine.reconcileWithDatabase()
}
