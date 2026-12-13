package com.v1per.synthx.data.sxmic.sync

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.v1per.synthx.data.sxmic.FileSxmicPairingStore
import com.v1per.synthx.data.sxmic.SxmicBackoff
import com.v1per.synthx.data.sxmic.SxmicSyncApi
import com.v1per.synthx.data.sxmic.SxmicSyncClient
import com.v1per.synthx.data.sxmic.KeystoreSecretWrapper
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicPairing
import com.v1per.synthx.data.sxmic.SxmicPairingService
import com.v1per.synthx.data.sxmic.SxmicPairingStore
import com.v1per.synthx.data.sxmic.SxmicPermissionCheck
import com.v1per.synthx.data.sxmic.SxmicProtocol
import com.v1per.synthx.data.sxmic.SxmicRequest
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import com.v1per.synthx.data.sxmic.SxmicService
import com.v1per.synthx.data.sxmic.isUnauthenticated
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** The link to the paired PC as the heartbeat sees it. */
enum class SxmicLink { CHECKING, CONNECTED, NOT_REACHABLE, IDENTITY_CHANGED, PERMISSION_NEEDED, FAILED }

/** What the session knows. [pairing] holds the device key: never put it in UI state. */
data class SxmicSessionState(
    val loaded: Boolean = false,
    val pairing: SxmicPairing? = null,
    val link: SxmicLink = SxmicLink.CHECKING,
    /** The last failure when [link] is [SxmicLink.FAILED] or [SxmicLink.NOT_REACHABLE]. */
    val failure: SxmicFailure? = null,
    val lastContactMillis: Long? = null,
    /** The device's open request of a kind this phone knows, from the last heartbeat answer. */
    val openRequest: SxmicRequest? = null,
    /** Counts heartbeat answers, so two equal answers can be told apart. */
    val answers: Long = 0,
    /** Set when the PC answered 401: the pairing was removed there and has been forgotten here. */
    val removedOnPc: Boolean = false,
)

/** A holder's claim on the heartbeat. Release it exactly once. */
fun interface SxmicHold {
    fun release()
}

/**
 * The one heartbeat of the process (PROTOCOL.md 7.0 and 10.1 to 10.2) and the shared sync state. The ping loop runs
 * while at least one holder holds it: the sXmic page while it is visible ([Holder.PAGE]) and the transfer service
 * while a job runs ([Holder.JOB]), so there is never a second loop. It publishes the open request, which the page and
 * the service both read. Built once per process by [get] (manual DI, like RestoreCoordinator).
 */
class SxmicSession internal constructor(
    val pairingStore: SxmicPairingStore,
    val jobStore: SxmicJobStore,
    private val service: SxmicService,
    val permission: SxmicPermissionCheck,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val apiFactory: (SxmicPairing) -> SxmicSyncApi,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    enum class Holder { PAGE, JOB }

    private val _state = MutableStateFlow(SxmicSessionState())
    val state: StateFlow<SxmicSessionState> = _state.asStateFlow()

    private val _jobProgress = MutableStateFlow<SxmicJobProgress?>(null)

    /** The running job's progress, published by the service's runner; null when no job runs. */
    val jobProgress: StateFlow<SxmicJobProgress?> = _jobProgress.asStateFlow()

    private val _serviceRunning = MutableStateFlow(false)

    /** True while the transfer service runs in this process. */
    val serviceRunning: StateFlow<Boolean> = _serviceRunning.asStateFlow()

    private val _libraryCheck = MutableStateFlow<SxmicLibraryCheckState?>(null)

    /** The latest library check of this process, running or finished. */
    val libraryCheck: StateFlow<SxmicLibraryCheckState?> = _libraryCheck.asStateFlow()

    private val _songsSend = MutableStateFlow<SxmicSongsSendState?>(null)

    /** The latest song information send of this process, running or finished. Counts only. */
    val songsSend: StateFlow<SxmicSongsSendState?> = _songsSend.asStateFlow()

    private val lock = Any()
    private val holders = IntArray(Holder.entries.size)
    private var loop: Job? = null
    private var libraryJob: Job? = null
    private var songsJob: Job? = null
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val loadMutex = Mutex()
    private val pauseMutex = Mutex()

    /** Loads the stored pairing once per process; later calls return the current one. */
    suspend fun load(): SxmicPairing? = loadMutex.withLock {
        if (!_state.value.loaded) {
            val loaded = withContext(io) { pairingStore.load() }
            _state.update { it.copy(loaded = true, pairing = loaded) }
        }
        _state.value.pairing
    }

    /** Claims the heartbeat; the loop starts with the first holder and stops when the last one releases. */
    fun acquire(holder: Holder): SxmicHold {
        synchronized(lock) {
            holders[holder.ordinal] += 1
            if (loop?.isActive != true) loop = scope.launch { runLoop() }
        }
        var released = false
        return SxmicHold {
            synchronized(lock) {
                check(!released) { "sXmic heartbeat hold released twice" }
                released = true
                holders[holder.ordinal] -= 1
                if (holders.sum() == 0) {
                    loop?.cancel()
                    loop = null
                }
            }
        }
    }

    /** Holds the heartbeat until the caller is cancelled (the page calls it under repeatOnLifecycle(STARTED)). */
    suspend fun holdWhileActive(holder: Holder): Nothing {
        val hold = acquire(holder)
        try {
            awaitCancellation()
        } finally {
            hold.release()
        }
    }

    /** How many holders hold the heartbeat now, by kind (for tests and the service's checks). */
    fun holderCount(holder: Holder): Int = synchronized(lock) { holders[holder.ordinal] }

    /** Sends the next heartbeat now instead of at the end of the interval. */
    fun pingSoon() {
        wake.trySend(Unit)
    }

    /** A pairing was just made, or its address changed: it replaces the old one and is pinged at once. */
    fun setPairing(pairing: SxmicPairing) {
        _state.update {
            it.copy(
                loaded = true,
                pairing = pairing,
                link = SxmicLink.CHECKING,
                failure = null,
                lastContactMillis = null,
                openRequest = null,
                removedOnPc = false,
            )
        }
        pingSoon()
    }

    /** Forgets the pairing and its job (the vectors stay). [removedOnPc] marks a removal the PC reported. */
    suspend fun forgetPairing(removedOnPc: Boolean) {
        withContext(io) {
            pairingStore.clear()
            jobStore.clear()
        }
        _state.update {
            SxmicSessionState(loaded = true, removedOnPc = removedOnPc)
        }
    }

    fun consumeRemovedNotice() {
        _state.update { it.copy(removedOnPc = false) }
    }

    /** Called by the transfer service as it starts and stops. */
    fun setServiceRunning(running: Boolean) {
        _serviceRunning.value = running
        if (!running) _jobProgress.value = null
    }

    fun publishProgress(progress: SxmicJobProgress?) {
        _jobProgress.value = progress
    }

    /**
     * Runs a library check for [requestId] in the process scope, so leaving the page does not cut a manifest in
     * half. False when a check is already running.
     */
    fun startLibraryCheck(
        requestId: String,
        check: suspend (publish: (SxmicLibraryCheckState) -> Unit) -> SxmicLibraryCheckState,
    ): Boolean = synchronized(lock) {
        if (libraryJob?.isActive == true) return false
        _libraryCheck.value = SxmicLibraryCheckState.Preparing(requestId)
        libraryJob = scope.launch {
            val publish: (SxmicLibraryCheckState) -> Unit = { _libraryCheck.value = it }
            publish(check(publish))
        }
        true
    }

    /**
     * Sends the song information of the accepted `songs` request [requestId] in the process scope, so leaving the
     * page does not cut it in half. Each request is sent at most once per process: false when a send runs, or this
     * request was already sent (a resend is the user's to ask for on the PC).
     */
    fun startSongsSend(requestId: String, send: suspend () -> SxmicSongsSendState): Boolean = synchronized(lock) {
        if (songsJob?.isActive == true || _songsSend.value?.requestId == requestId) return false
        _songsSend.value = SxmicSongsSendState.Sending(requestId)
        songsJob = scope.launch { _songsSend.value = send() }
        true
    }

    /** The sync API of the current pairing, or null when there is none. */
    internal fun api(): SxmicSyncApi? = _state.value.pairing?.let(apiFactory)

    /** The stored job of the current pairing (deleted when it belongs to another one). */
    suspend fun loadJob(): SxmicJobState? {
        val deviceId = load()?.deviceId
        return withContext(io) { jobStore.load(deviceId) }
    }

    suspend fun saveJob(state: SxmicJobState) = withContext(io) { jobStore.save(state) }

    suspend fun clearJob() = withContext(io) { jobStore.clear() }

    /** Changes the stored job of the current pairing, if there is one. */
    suspend fun updateJob(change: (SxmicJobState) -> SxmicJobState): SxmicJobState? {
        val deviceId = load()?.deviceId
        return withContext(io) { jobStore.update(deviceId, change) }
    }

    /**
     * Sends the pause the stored job still owes the PC (PROTOCOL.md 7.4), if any. True once nothing is owed: the
     * pause was taken, or the PC answered it cannot be paused any more (the request ended or is paused already).
     * False when the PC could not be reached; the page tries again later.
     */
    suspend fun reportOwedPause(): Boolean = pauseMutex.withLock {
        val job = loadJob() ?: return true
        val owed = job.owedPause ?: return true
        val api = api() ?: return false
        val outcome = api.pause(job.requestId, owed)
        val settled = when (outcome) {
            is SxmicOutcome.Ok -> true
            is SxmicOutcome.Failed -> !SxmicBackoff.isTransient(outcome.failure)
        }
        if (settled) updateJob { if (it.requestId == job.requestId) it.copy(pauseReported = true) else it }
        settled
    }

    /** Runs [block] in the process scope (work that must outlive the page, such as reporting a pause). */
    fun launchDetached(block: suspend CoroutineScope.() -> Unit): Job = scope.launch(block = block)

    private suspend fun runLoop() {
        load()
        while (true) {
            val seconds = pingOnce()
            withTimeoutOrNull(seconds * MILLIS_PER_SECOND) { wake.receive() }
        }
    }

    /** One heartbeat; returns the seconds to the next one. */
    private suspend fun pingOnce(): Int {
        val pairing = _state.value.pairing ?: return SxmicProtocol.DEFAULT_HEARTBEAT_SECONDS
        if (!permission.granted()) {
            _state.update { it.copy(link = SxmicLink.PERMISSION_NEEDED, failure = null) }
            return pairing.heartbeatSeconds
        }
        val outcome = service.ping(pairing)
        // The pairing may have been replaced or forgotten while the ping was in flight.
        if (_state.value.pairing !== pairing) return SxmicProtocol.DEFAULT_HEARTBEAT_SECONDS
        return when (outcome) {
            is SxmicOutcome.Ok -> {
                _state.update {
                    it.copy(
                        link = SxmicLink.CONNECTED,
                        failure = null,
                        lastContactMillis = clock(),
                        openRequest = outcome.value.requests.firstOrNull { request ->
                            request.kind != SxmicRequestKind.UNKNOWN
                        },
                        answers = it.answers + 1,
                    )
                }
                outcome.value.heartbeatSeconds
            }

            is SxmicOutcome.Failed -> {
                val failure = outcome.failure
                if (failure.isUnauthenticated()) {
                    forgetPairing(removedOnPc = true)
                    return SxmicProtocol.DEFAULT_HEARTBEAT_SECONDS
                }
                val link = when (failure) {
                    SxmicFailure.Unreachable -> SxmicLink.NOT_REACHABLE
                    SxmicFailure.IdentityChanged -> SxmicLink.IDENTITY_CHANGED
                    else -> SxmicLink.FAILED
                }
                _state.update { it.copy(link = link, failure = failure) }
                pairing.heartbeatSeconds
            }
        }
    }

    companion object {
        private const val MILLIS_PER_SECOND = 1_000L

        @Volatile private var instance: SxmicSession? = null

        /** The process's session, built from the application context on first use. */
        fun get(context: Context): SxmicSession = instance ?: synchronized(this) {
            instance ?: create(context.applicationContext).also { instance = it }
        }

        private fun create(app: Context): SxmicSession = SxmicSession(
            pairingStore = FileSxmicPairingStore(app.noBackupFilesDir, KeystoreSecretWrapper()),
            jobStore = SxmicJobStore(app.noBackupFilesDir),
            service = SxmicPairingService(),
            permission = SxmicPermissionCheck(Build.VERSION.SDK_INT) {
                ContextCompat.checkSelfPermission(app, SxmicPermissionCheck.PERMISSION) ==
                    PackageManager.PERMISSION_GRANTED
            },
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            io = Dispatchers.IO,
            apiFactory = { pairing -> SxmicSyncClient(pairing) },
        )
    }
}
