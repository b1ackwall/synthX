package com.v1per.synthx.playback

import android.content.Context
import android.util.Log
import com.v1per.synthx.data.backup.RestoreCoordinator
import com.v1per.synthx.data.db.ListenHistoryDao
import com.v1per.synthx.data.db.ListenHistoryEntity
import com.v1per.synthx.data.db.SynthXDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/** The database side of [ListenHistoryWriter]; called only from its single writer coroutine. */
internal interface ListenHistoryStore {
    /** Inserts [play] and returns its row id. */
    suspend fun insert(play: ListenOpen): Long

    suspend fun update(rowId: Long, update: ListenProgress)
}

/** [ListenHistoryStore] over the app's Room database; [dao] is resolved on each write. */
internal class RoomListenHistoryStore(private val dao: () -> ListenHistoryDao) : ListenHistoryStore {
    constructor(context: Context) : this({ SynthXDatabase.getInstance(context).listenHistoryDao() })

    override suspend fun insert(play: ListenOpen): Long = dao().insert(
        ListenHistoryEntity(
            songId = play.songId,
            endedAt = play.endedAt,
            msPlayed = 0L,
            reasonStart = play.reasonStart.storedValue,
            reasonEnd = ListenReason.UNKNOWN.storedValue,
            shuffle = play.shuffle,
            skipped = isSkippedPlay(0L),
            playSource = play.source?.source?.storedValue,
            sourceId = play.source?.sourceId,
        ),
    )

    override suspend fun update(rowId: Long, update: ListenProgress) {
        dao().updateProgress(
            id = rowId,
            endedAt = update.endedAt,
            msPlayed = update.msPlayed,
            reasonEnd = update.reasonEnd.storedValue,
            skipped = isSkippedPlay(update.msPlayed),
        )
    }
}

/**
 * The listening history's [ListenSink]: every write is queued without blocking the caller (the main
 * thread, inside player callbacks) and applied in call order by one IO coroutine. Each write takes a
 * [RestoreCoordinator] operation permit when it is queued and releases it when applied, so a restore
 * drains it like every other database write; a write refused admission is dropped. A play's later
 * writes find its row through the row id its insert returned; when the insert was dropped or failed,
 * they are dropped too.
 */
internal class ListenHistoryWriter(private val store: ListenHistoryStore) : ListenSink {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writeQueue = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private val admissionLock = Any()
    private var acceptingWrites = true

    // Play token to row id; touched only by the writer coroutine.
    private val rowIds = HashMap<Long, Long>()

    private val writer: Job = scope.launch {
        for (write in writeQueue) write()
    }

    override fun open(play: ListenOpen) = enqueue("insert") {
        rowIds[play.token] = store.insert(play)
    }

    override fun progress(update: ListenProgress) = enqueue("update") {
        val rowId = rowIds[update.token] ?: return@enqueue
        if (update.reasonEnd != ListenReason.UNKNOWN) rowIds.remove(update.token)
        store.update(rowId, update)
    }

    private fun enqueue(label: String, write: suspend () -> Unit) {
        val permit = runCatching { RestoreCoordinator.acquireOperation() }.getOrNull() ?: return
        synchronized(admissionLock) {
            if (!acceptingWrites) {
                permit.release()
                return
            }
            val accepted = writeQueue.trySend {
                try {
                    write()
                } catch (e: Exception) {
                    runCatching { Log.w(TAG, "Listen history $label failed: ${e.message}") }
                } finally {
                    permit.release()
                }
            }
            if (accepted.isFailure) permit.release()
        }
    }

    /** Stops admission and waits for every accepted write to finish. */
    suspend fun quiesce() {
        synchronized(admissionLock) {
            if (acceptingWrites) {
                acceptingWrites = false
                writeQueue.close()
            }
        }
        writer.join()
    }

    private companion object {
        const val TAG = "SynthXListen"
    }
}
