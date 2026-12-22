package com.v1per.synthx.data.sxmic.sync

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.v1per.synthx.data.sxmic.FileSxmicPairingStore
import com.v1per.synthx.data.sxmic.LibraryFingerprintWire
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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.selects.select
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
import java.io.IOException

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
 * only while the sXmic page is visible and holds it ([Holder.PAGE]); the transfer service never pings (its own calls
 * count as contact). Each ping is held by the PC for up to 25 s and the next one goes out as soon as an answer
 * arrives. It publishes the open request, which the page reads. Built once per process by [get] (manual DI, like
 * RestoreCoordinator).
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
    /** This phone's library fingerprint, or null when it cannot be read; it must not throw. */
    private val library: suspend () -> LibraryFingerprintWire? = { null },
) {
    /** Who may hold the heartbeat: only the visible sXmic page (PROTOCOL.md 10.1). */
    enum class Holder { PAGE, }

    private val _state = MutableStateFlow(SxmicSessionState())
    val state: StateFlow<SxmicSessionState> = _state.asStateFlow()

    private val _jobProgress = MutableStateFlow<SxmicJobProgress?>(null)

    /** The running job's progress, published by the service's runner; null when no job runs. */
    val jobProgress: StateFlow<SxmicJobProgress?> = _jobProgress.asStateFlow()

    private val _serviceRunning = MutableStateFlow(false)

    /** True while the transfer service runs in this process. */
    val serviceRunning: StateFlow<Boolean> = _serviceRunning.asStateFlow()

    private val _metadataSend = MutableStateFlow<SxmicMetadataSendState?>(null)

    /** The latest library information send of this process, running or finished. Counts only. */
    val metadataSend: StateFlow<SxmicMetadataSendState?> = _metadataSend.asStateFlow()

    private val _historyRun = MutableStateFlow<SxmicHistoryRunState?>(null)

    /** The latest delivery of plays or undo of this process, running or finished. Counts only. */
    val historyRun: StateFlow<SxmicHistoryRunState?> = _historyRun.asStateFlow()

    private val lock = Any()
    private val holders = IntArray(Holder.entries.size)
    private var loop: Job? = null
    private var metadataJob: Job? = null
    private var historyJob: Job? = null
    private var checkJob: Job? = null
    private var lastCheckId: String? = null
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

    /** How many holders hold the heartbeat now, by kind (for tests). */
    fun holderCount(holder: Holder): Int = synchronized(lock) { holders[holder.ordinal] }

    /** Sends the next heartbeat now: a held ping is given up and a new one sent (the PC answers the older one). */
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

    /**
     * Forgets the pairing, with its "Always allow for this PC" choice, and its job (the vectors stay). [removedOnPc]
     * marks a removal the PC reported.
     */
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
     * Sends the library information of the accepted `metadata` request [requestId] in the process scope, so leaving
     * the page does not cut it in half. Each request is sent at most once per process: false when a send runs, or
     * this request was already sent (a resend is the user's to ask for on the PC).
     */
    fun startMetadataSend(requestId: String, send: suspend () -> SxmicMetadataSendState): Boolean = synchronized(lock) {
        if (metadataJob?.isActive == true || _metadataSend.value?.requestId == requestId) return false
        _metadataSend.value = SxmicMetadataSendState.Sending(requestId)
        metadataJob = scope.launch { _metadataSend.value = send() }
        true
    }

    /**
     * Runs the accepted `history` or `history_undo` request [requestId] in the process scope, like
     * [startMetadataSend]: at most once per request and process, one at a time.
     */
    fun startHistoryRun(requestId: String, run: suspend () -> SxmicHistoryRunState): Boolean = synchronized(lock) {
        if (historyJob?.isActive == true || _historyRun.value?.requestId == requestId) return false
        _historyRun.value = SxmicHistoryRunState.Running(requestId)
        historyJob = scope.launch { _historyRun.value = run() }
        true
    }

    /**
     * Answers a library check (PROTOCOL.md 7.18) beside the heartbeat: silent, nothing of it reaches [state]. The PC
     * repeats an open check in every answer, so each is looked at once. A failure is not retried or shown.
     */
    private fun answerLibraryCheck(requestId: String, deviceId: String): Unit = synchronized(lock) {
        if (requestId == lastCheckId) return
        lastCheckId = requestId
        checkJob?.cancel()
        checkJob = scope.launch {
            val fingerprint = library() ?: return@launch
            if (_state.value.pairing?.deviceId == deviceId) api()?.libraryCheck(requestId, fingerprint)
        }
    }

    /** Whether the user chose "Always allow for this PC" on a metadata prompt of the current pairing. */
    fun metadataAlwaysAllowed(): Boolean = _state.value.pairing?.metadataAlwaysAllowed == true

    /**
     * Stores "Always allow for this PC" with the current pairing (PROTOCOL.md 10.11): it is deleted with the pairing,
     * on unpair or a 401. False when it could not be stored.
     */
    suspend fun allowMetadataAlways(): Boolean {
        val pairing = _state.value.pairing ?: return false
        if (pairing.metadataAlwaysAllowed) return true
        val saved = withContext(io) {
            try {
                pairingStore.allowMetadataAlways(pairing.deviceId)
            } catch (_: IOException) {
                false
            }
        }
        if (saved) {
            _state.update { if (it.pairing === pairing) it.copy(pairing = pairing.withMetadataAlwaysAllowed()) else it }
            // The ping in flight belongs to the replaced pairing object, so its answer is dropped: ask again now.
            pingSoon()
        }
        return saved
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
            val waitMs = coroutineScope { pingOrWake() }
            if (waitMs > 0) withTimeoutOrNull(waitMs) { wake.receive() }
        }
    }

    /**
     * One ping, given up when [pingSoon] wakes the loop meanwhile; returns the milliseconds to wait before the next.
     * After an answer the next ping follows at once, but never sooner than [MIN_PING_GAP_MS] after this one started,
     * so a PC that does not hold pings is not pinged in a tight loop.
     */
    private suspend fun CoroutineScope.pingOrWake(): Long {
        val gap = launch { delay(MIN_PING_GAP_MS) }
        val ping = async { pingOnce() }
        val seconds = select {
            ping.onAwait { it }
            wake.onReceive { null }
        }
        if (seconds == null) {
            ping.cancel()
            gap.cancel()
            return 0
        }
        if (seconds == 0) {
            select {
                gap.onJoin { }
                wake.onReceive { }
            }
        }
        gap.cancel()
        return seconds * MILLIS_PER_SECOND
    }

    /** One heartbeat; returns the seconds to wait before the next one: 0 after an answer. */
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
                val requests = outcome.value.requests
                requests.firstOrNull { it.kind == SxmicRequestKind.LIBRARY_CHECK }
                    ?.let { answerLibraryCheck(it.id, pairing.deviceId) }
                _state.update {
                    it.copy(
                        link = SxmicLink.CONNECTED,
                        failure = null,
                        lastContactMillis = clock(),
                        openRequest = requests.firstOrNull { request ->
                            request.kind != SxmicRequestKind.UNKNOWN && request.kind != SxmicRequestKind.LIBRARY_CHECK
                        },
                        answers = it.answers + 1,
                    )
                }
                0
            }

            is SxmicOutcome.Failed -> {
                val failure = outcome.failure
                if (failure.isUnauthenticated()) {
                    // Not cut short by a wake: the pairing and its "Always allow" choice go together.
                    withContext(NonCancellable) { forgetPairing(removedOnPc = true) }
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

        /** The shortest time from one ping to the next, however fast the PC answers. */
        const val MIN_PING_GAP_MS = 1_000L

        @Volatile private var instance: SxmicSession? = null

        /** The process's session, built from the application context on first use. */
        fun get(context: Context): SxmicSession = instance ?: synchronized(this) {
            instance ?: create(context.applicationContext).also { instance = it }
        }

        private fun create(app: Context): SxmicSession = createSession(app).also { session ->
            // A delivery's staged chunks that a dead process left behind (PROTOCOL.md 7.16, step 4).
            session.launchDetached { withContext(Dispatchers.IO) { SxmicHistoryStaging.of(app).clear() } }
        }

        private fun createSession(app: Context): SxmicSession = SxmicSession(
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
            library = { sxmicLibraryReader(app).state()?.fingerprint() },
        )
    }
}
