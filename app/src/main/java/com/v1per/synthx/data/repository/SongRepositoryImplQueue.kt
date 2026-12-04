package com.v1per.synthx.data.repository

import com.v1per.synthx.BuildConfig
import com.v1per.synthx.data.db.PlaybackCursorEntity
import com.v1per.synthx.data.db.QueueItemEntity
import com.v1per.synthx.data.db.queryInBatches
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// SongRepositoryImpl's persisted play-queue reads and writes.

internal suspend fun SongRepositoryImpl.getQueueSlotsInternal(): List<QueueSlot> = dbOperation {
    withContext(Dispatchers.IO) {
        resolveQueueSlots(queueDao.getQueueItems().map { QueueSlotRecord(it.slotId, it.songId) })
    }
}

internal suspend fun SongRepositoryImpl.getQueueSnapshotInternal(): QueueSnapshot = dbOperation {
    withContext(Dispatchers.IO) {
        val (items, cursor) = queueDao.getQueueAndCursor()
        queueSnapshotOf(items, cursor)
    }
}

/** The read model of the live rows and the cursor, shared by both snapshot reads. */
private suspend fun SongRepositoryImpl.queueSnapshotOf(
    items: List<QueueItemEntity>,
    cursor: PlaybackCursorEntity?,
): QueueSnapshot {
    val records = items.map { QueueSlotRecord(it.slotId, it.songId) }
    val (slots, missingSlots) = resolveQueueSlotsWithMissing(records)
    return QueueSnapshot(
        slots = slots,
        storedSlotCount = records.size,
        cursor = cursor?.let {
            QueueCursor(
                currentSlotId = it.currentSlotId,
                positionMs = it.positionMs,
                shuffleEnabled = it.shuffleEnabled,
                repeatMode = it.repeatMode,
                shuffleReordered = it.shuffleReordered,
                queueCustomized = it.queueCustomized,
                source = QueueSource.fromStored(it.playSource, it.sourceId),
            )
        },
        extras = items.mapNotNull { item ->
            val kind = QueueExtraKind.fromStoredValue(item.extraKind) ?: return@mapNotNull null
            val sequence = item.extraSequence ?: return@mapNotNull null
            item.slotId to QueueExtraTag(kind, sequence)
        }.toMap(),
        storedPositions = items.associate { it.slotId to it.position },
        currentQueuePosition = cursor?.currentQueuePosition,
        missingSlots = missingSlots,
    )
}

internal suspend fun SongRepositoryImpl.setQueueStateInternal(
    slots: List<QueueSlotRecord>,
    currentSlotId: String?,
    positionMs: Long,
    extras: Map<String, QueueExtraTag>,
    shuffleReordered: Boolean?,
    queueCustomized: Boolean?,
) = withContext(Dispatchers.IO) {
    queueDao.replaceQueueAndCursor(slots, currentSlotId, positionMs, extras, shuffleReordered, queueCustomized)
    // The one place both sides are guaranteed to have landed together —
    // a violation here means replaceQueueAndCursor's transaction itself is broken,
    // never a legitimate runtime state, so this must never silently pass in debug.
    if (BuildConfig.DEBUG) {
        check(currentSlotId == null || slots.any { it.slotId == currentSlotId }) {
            "Playback cursor invariant violated: currentSlotId=$currentSlotId is not in " +
                "the ${slots.size} just-persisted queue slots"
        }
    }
}

internal suspend fun SongRepositoryImpl.setCursorAlreadyAdmittedInternal(currentSlotId: String?, positionMs: Long) =
    withContext(Dispatchers.IO) {
        queueDao.updateCursor(currentSlotId, positionMs)
    }

internal suspend fun SongRepositoryImpl.setShuffleEnabledAlreadyAdmittedInternal(enabled: Boolean) =
    withContext(Dispatchers.IO) {
        queueDao.updateShuffleEnabled(enabled)
    }

internal suspend fun SongRepositoryImpl.setRepeatModeAlreadyAdmittedInternal(mode: Int) = withContext(Dispatchers.IO) {
    queueDao.updateRepeatMode(mode)
}

internal suspend fun SongRepositoryImpl.getBaselineQueueSlotsInternal(): List<QueueSlot> = dbOperation {
    withContext(Dispatchers.IO) {
        resolveQueueSlots(queueDao.getBaselineQueueItems().map { QueueSlotRecord(it.slotId, it.songId) })
    }
}

internal suspend fun SongRepositoryImpl.setBaselineQueueSlotsInternal(slots: List<QueueSlotRecord>) =
    withContext(Dispatchers.IO) {
        queueDao.replaceBaselineQueue(slots)
    }

internal suspend fun SongRepositoryImpl.getQueueSnapshotWithBaselineInternal(): Pair<QueueSnapshot, List<QueueSlot>> =
    dbOperation {
        withContext(Dispatchers.IO) {
            val (items, baselineItems, cursor) = queueDao.getFullQueueSnapshot()
            val baselineRecords = baselineItems.map { QueueSlotRecord(it.slotId, it.songId) }
            queueSnapshotOf(items, cursor) to resolveQueueSlots(baselineRecords)
        }
    }

internal suspend fun SongRepositoryImpl.setUnifiedQueueStateInternal(
    activeSlots: List<QueueSlotRecord>,
    baselineSlots: List<QueueSlotRecord>,
    currentSlotId: String?,
    positionMs: Long,
    shuffleEnabled: Boolean,
    repeatMode: Int,
    extras: Map<String, QueueExtraTag>,
    shuffleReordered: Boolean,
    queueCustomized: Boolean,
    sourceWrite: QueueSourceWrite,
) = withContext(Dispatchers.IO) {
    queueDao.replaceQueueBaselineAndCursor(
        activeSlots,
        baselineSlots,
        currentSlotId,
        positionMs,
        shuffleEnabled,
        repeatMode,
        extras,
        shuffleReordered,
        queueCustomized,
        sourceWrite,
    )
    if (BuildConfig.DEBUG) {
        check(currentSlotId == null || activeSlots.any { it.slotId == currentSlotId }) {
            "Playback cursor invariant violated: currentSlotId=$currentSlotId is not in " +
                "the ${activeSlots.size} just-persisted active queue slots"
        }
    }
}

private suspend fun SongRepositoryImpl.resolveQueueSlots(records: List<QueueSlotRecord>): List<QueueSlot> =
    resolveQueueSlotsWithMissing(records).first

/**
 * [records] resolved to songs, in order: the slots whose song is playable, and the slots whose song
 * row exists but is flagged missing. A record whose song row is gone is in neither.
 */
private suspend fun SongRepositoryImpl.resolveQueueSlotsWithMissing(
    records: List<QueueSlotRecord>,
): Pair<List<QueueSlot>, List<QueueSlot>> {
    if (records.isEmpty()) return emptyList<QueueSlot>() to emptyList()
    val songIds = records.map { it.songId }.distinct()
    // Room expands each IN-list element to one SQLite bind parameter. Queues can contain
    // well over 999 entries, so hydrate in bounded batches instead of failing restore for
    // a large queue with "too many SQL variables".
    val details = songIds.queryInBatches(songDao::getSongsWithDetailsByIds)
    val refsBySongId = details.map { it.song.id }
        .queryInBatches(songDao::getSongArtistRefsForSongs)
        .groupBy { it.songId }
    val songsById = details.associate { it.song.id to it.toDomain(refsBySongId[it.song.id] ?: emptyList()) }
    val resolved = records.mapNotNull { record ->
        songsById[record.songId]?.let { song -> QueueSlot(record.slotId, song) }
    }
    return resolved.partition { !it.song.isMissing }
}
