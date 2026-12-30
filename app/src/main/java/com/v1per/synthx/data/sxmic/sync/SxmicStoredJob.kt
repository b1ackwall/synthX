package com.v1per.synthx.data.sxmic.sync

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** The one stored job ([SxmicJobStore]) with its contents published, so the page sees every change at once. */
class SxmicStoredJob(private val store: SxmicJobStore, private val io: CoroutineDispatcher) {
    private val _current = MutableStateFlow<SxmicJobState?>(null)

    /** The stored job, whichever computer it belongs to; null before [load] as well. */
    val current: StateFlow<SxmicJobState?> = _current.asStateFlow()
    private val mutex = Mutex()

    suspend fun load(): SxmicJobState? = publish { store.load() }

    suspend fun save(state: SxmicJobState) {
        publish {
            store.save(state)
            state
        }
    }

    suspend fun update(change: (SxmicJobState) -> SxmicJobState): SxmicJobState? = publish { store.update(change) }

    suspend fun clear() {
        publish {
            store.clear()
            null
        }
    }

    private suspend fun publish(work: () -> SxmicJobState?): SxmicJobState? = mutex.withLock {
        withContext(io) { work() }.also { _current.value = it }
    }
}

/** Why the page stays with its computer: no switching, adding or unpairing meanwhile. */
enum class SxmicLock {
    /** A stored transfer or delivery of vectors: running, retrying or paused. The user can cancel it. */
    TRANSFER,

    /** An answer, a library send, delivered plays or an undo: it ends by itself. */
    WORK,
}

/** Every kind of work that keeps the current computer, as one value. */
internal fun sxmicLock(
    job: SxmicJobState?,
    serviceRunning: Boolean,
    send: SxmicMetadataSendState?,
    run: SxmicHistoryRunState?,
    answering: Boolean,
): SxmicLock? = when {
    job != null || serviceRunning -> SxmicLock.TRANSFER
    answering || send is SxmicMetadataSendState.Sending || run is SxmicHistoryRunState.Running -> SxmicLock.WORK
    else -> null
}
