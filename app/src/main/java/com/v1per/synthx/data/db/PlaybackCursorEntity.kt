package com.v1per.synthx.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Single-row table holding "where playback is" — the stable slot id within `queue_items`
 * and the playback position within it, plus the shuffle/repeat mode of the queue. Lives in
 * Room, not SharedPreferences, so [QueueDao.replaceQueueAndCursor] can commit cursor and queue
 * in one transaction, closing the window where a process death between two independent writes
 * leaves the cursor pointing at a queue structure that is not persisted (or vice versa).
 * [shuffleEnabled]/[repeatMode]/[shuffleReordered]/[queueCustomized] are here for the same reason: a
 * restore installs a whole database file, so state that lives outside it (SharedPreferences) cannot
 * travel atomically with the queue it describes.
 *
 * `id` is always 0 — there is only ever one cursor, so this is an upsert target rather than a
 * growing table. No foreign key to `queue_items`: [currentSlotId] may name a slot whose row a song
 * deletion's cascade took. [currentQueuePosition] is the `queue_items.position` of [currentSlotId]'s
 * row, read from the rows inside every cursor write and kept while the slot is unchanged and its
 * row is gone, so a restore can still start at the slot after the missing song (see
 * `resolveRestoreStart`). [playSource] and [sourceId] are the saved queue's QueueSource, set by a
 * fresh play and copied by every other cursor write, so a restored queue keeps recording its source.
 */
@Entity(tableName = "playback_cursor")
data class PlaybackCursorEntity(
    @PrimaryKey val id: Int = 0,
    @ColumnInfo(name = "current_slot_id") val currentSlotId: String?,
    @ColumnInfo(name = "position_ms") val positionMs: Long,
    @ColumnInfo(name = "shuffle_enabled", defaultValue = "0") val shuffleEnabled: Boolean = false,
    /** media3's Player.REPEAT_MODE_* int, stored raw so no mapping is needed at either end. */
    @ColumnInfo(name = "repeat_mode", defaultValue = "0") val repeatMode: Int = 0,
    /** True while the user has reordered a shuffled queue by hand; shuffle OFF asks first then. */
    @ColumnInfo(name = "shuffle_reordered", defaultValue = "0") val shuffleReordered: Boolean = false,
    /** True after a hand edit since the queue's last fresh play; song taps then ask first. */
    @ColumnInfo(name = "queue_customized", defaultValue = "0") val queueCustomized: Boolean = false,
    /** The current slot's row position in the live order; NULL when there is no current slot. */
    @ColumnInfo(name = "current_queue_position") val currentQueuePosition: Int? = null,
    @ColumnInfo(name = "play_source") val playSource: String? = null,
    @ColumnInfo(name = "source_id") val sourceId: String? = null,
)
