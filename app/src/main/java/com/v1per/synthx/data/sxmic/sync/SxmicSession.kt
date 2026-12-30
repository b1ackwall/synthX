package com.v1per.synthx.data.sxmic.sync

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.v1per.synthx.data.sxmic.FileSxmicComputerStore
import com.v1per.synthx.data.sxmic.LibraryFingerprintWire
import com.v1per.synthx.data.sxmic.SxmicBackoff
import com.v1per.synthx.data.sxmic.SxmicSyncApi
import com.v1per.synthx.data.sxmic.SxmicSyncClient
import com.v1per.synthx.data.sxmic.KeystoreSecretWrapper
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicPairing
import com.v1per.synthx.data.sxmic.SxmicPairingService
import com.v1per.synthx.data.sxmic.SxmicComputerStore
import com.v1per.synthx.data.sxmic.SxmicPauseReason
import com.v1per.synthx.data.sxmic.SxmicPermissionCheck
import com.v1per.synthx.data.sxmic.SxmicProtocol
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import com.v1per.synthx.data.sxmic.SxmicService
import com.v1per.synthx.data.sxmic.isUnauthenticated
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/**
 * The current computer, the one heartbeat of the process (PROTOCOL.md 7.0 and 10.1 to 10.2) and the shared sync state.
 *
 * Several computers may be saved ([computers]); one is current. [enterPage] chooses it, by [SxmicComputerPicker] or as the
 * computer of an open transfer, and [select] is the user's choice. Nothing else changes it: a computer that stops
 * answering stays current. While [lock] is set neither the page nor the user can change it.
 *
 * The ping loop runs
 * only while the sXmic page is visible and holds it ([Holder.PAGE]); the transfer service never pings (its own calls
 * count as contact). Each ping is held by the PC for up to 25 s and the next one goes out as soon as an answer
 * arrives. It publishes the open request, which the page reads. Built once per process by [get] (manual DI, like
 * RestoreCoordinator).
 */
class SxmicSession internal constructor(
    store: SxmicComputerStore,
    jobStore: SxmicJobStore,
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

    val computers = SxmicComputers(store, io, clock)

    /** The stored transfer, of whichever computer. */
    val storedJob = SxmicStoredJob(jobStore, io)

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

    /** An answer that may start a transfer is on its way to the current computer. */
    private val answering = MutableStateFlow(false)

    /** Every kind of work that keeps the current computer, as one value; null when it may be changed. */
    val lock: Flow<SxmicLock?> = combine(storedJob.current, _serviceRunning, _metadataSend, _historyRun, answering) {
            job,
            running,
            send,
            run,
            answer,
        ->
        sxmicLock(job, running, send, run, answer)
    }.distinctUntilChanged()

    private val monitor = Any()
    private val heartbeat = SxmicPingLoop(scope) {
        load()
        if (_state.value.choosing) chooseOnce() else pingOnce()
    }

    /** The computer being unpaired: the heartbeat's 401 from it is no news. */
    @Volatile private var leaving: String? = null
    private var metadataJob: Job? = null
    private var historyJob: Job? = null
    private var checkJob: Job? = null
    private var lastCheckId: String? = null
    private val loadMutex = Mutex()
    private val pauseMutex = Mutex()

    /** What keeps the current computer now, or null. */
    fun lockNow(): SxmicLock? = sxmicLock(
        storedJob.current.value,
        _serviceRunning.value,
        _metadataSend.value,
        _historyRun.value,
        answering.value,
    )

    /** Keeps the current computer while [block] answers a request of it. */
    suspend fun <T> whileAnswering(block: suspend () -> T): T {
        answering.value = true
        try {
            return block()
        } finally {
            answering.value = false
        }
    }

    /**
     * Loads the saved computers and the stored job once per process; [again] retries records that could not be read. A
     * job whose computer is no longer saved is deleted.
     */
    suspend fun load(again: Boolean = false): SxmicPairing? = loadMutex.withLock {
        if (!_state.value.loaded || (again && computers.list.value.locked > 0)) {
            val list = computers.load()
            val job = storedJob.load()
            if (job != null && list.locked == 0 && list.byDevice(job.deviceId) == null) storedJob.clear()
            _state.update { it.copy(loaded = true) }
        }
        _state.value.pairing
    }

    /** The page was entered: an open transfer's computer is current, or the automatic choice starts. */
    suspend fun enterPage() {
        load(again = true)
        val owner = computers.list.value.byDevice(storedJob.current.value?.deviceId)
        when {
            owner != null -> if (_state.value.pairing?.computerId != owner.id) makeCurrent(owner.pairing)
            lockNow() != null -> Unit
            else -> makeCurrent(computers.list.value.byLastUse.firstOrNull()?.pairing, choosing = true)
        }
    }

    /**
     * Android recreated the page, which had [id] as its computer (null: none). Not an entry: the computer stays, even
     * when the process was replaced too.
     */
    suspend fun restorePage(id: String?) {
        load()
        val list = computers.list.value
        val computer = list.byDevice(storedJob.current.value?.deviceId) ?: list.byId(id)
        if (_state.value.pairing?.computerId != computer?.id) makeCurrent(computer?.pairing)
    }

    /** The user tapped a computer: it is current, online or not. False while [lock] is set. */
    fun select(id: String): Boolean {
        if (lockNow() != null) return false
        val pairing = computers.list.value.byId(id)?.pairing ?: return false
        if (_state.value.pairing?.computerId == id) {
            _state.update { it.copy(choosing = false) }
            pingSoon()
        } else {
            makeCurrent(pairing)
        }
        return true
    }

    /** Claims the heartbeat; it runs from the first holder to the last one's release. */
    fun acquire(holder: Holder): SxmicHold = heartbeat.acquire(holder.ordinal)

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
    fun holderCount(holder: Holder): Int = heartbeat.holderCount(holder.ordinal)

    /** Sends the next heartbeat now: a held ping is given up and a new one sent (the PC answers the older one). */
    fun pingSoon() = heartbeat.wake()

    /** Makes [pairing] (new, changed or another computer's) the current one and pings it at once. */
    fun makeCurrent(pairing: SxmicPairing?, choosing: Boolean = false) {
        _state.update {
            SxmicSessionState(
                loaded = true,
                pairing = pairing,
                choosing = choosing && pairing != null,
                answers = it.answers,
                removedOnPc = it.removedOnPc,
            )
        }
        pingSoon()
    }

    /**
     * Forgets one computer, with its "Always allow for this PC" choice and its job (the vectors stay); the others are
     * untouched and none takes its place. [removedOnPc] marks a removal the computer reported.
     */
    suspend fun forget(id: String, removedOnPc: Boolean) {
        val computer = computers.list.value.byId(id) ?: return
        computers.remove(id)
        if (storedJob.current.value?.deviceId == computer.pairing.deviceId) storedJob.clear()
        _state.update {
            val rest = if (it.pairing?.computerId == id) SxmicSessionState(loaded = true, answers = it.answers) else it
            if (removedOnPc) rest.copy(removedOnPc = computer) else rest
        }
    }

    /**
     * Unpairs from the computer [id]: it is asked to remove this phone, and is forgotten here whatever it answers. Runs
     * in the process scope, so leaving the page does not stop it between the two. Null when [id] is not saved.
     */
    suspend fun unpair(id: String): SxmicOutcome<Unit>? = scope.async {
        val pairing = computers.list.value.byId(id)?.pairing ?: return@async null
        leaving = id
        try {
            val outcome =
                if (permission.granted()) service.unpair(pairing) else SxmicOutcome.Failed(SxmicFailure.Unreachable)
            forget(id, removedOnPc = false)
            outcome
        } finally {
            leaving = null
        }
    }.await()

    fun consumeRemovedNotice() {
        _state.update { it.copy(removedOnPc = null) }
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
    fun startMetadataSend(requestId: String, send: suspend () -> SxmicMetadataSendState): Boolean =
        synchronized(monitor) {
            if (metadataJob?.isActive == true || _metadataSend.value?.requestId == requestId) return false
            _metadataSend.value = SxmicMetadataSendState.Sending(requestId)
            metadataJob = scope.launch { _metadataSend.value = send() }
            true
        }

    /**
     * Runs the accepted `history` or `history_undo` request [requestId] in the process scope, like
     * [startMetadataSend]: at most once per request and process, one at a time.
     */
    fun startHistoryRun(requestId: String, run: suspend () -> SxmicHistoryRunState): Boolean = synchronized(monitor) {
        if (historyJob?.isActive == true || _historyRun.value?.requestId == requestId) return false
        _historyRun.value = SxmicHistoryRunState.Running(requestId)
        historyJob = scope.launch { _historyRun.value = run() }
        true
    }

    /**
     * Answers a library check (PROTOCOL.md 7.18) beside the heartbeat: silent, nothing of it reaches [state]. The PC
     * repeats an open check in every answer, so each is looked at once. A failure is not retried or shown.
     */
    private fun answerLibraryCheck(requestId: String, deviceId: String): Unit = synchronized(monitor) {
        if (requestId == lastCheckId) return
        lastCheckId = requestId
        checkJob?.cancel()
        checkJob = scope.launch {
            val fingerprint = library() ?: return@launch
            if (_state.value.pairing?.deviceId == deviceId) apiOf(deviceId)?.libraryCheck(requestId, fingerprint)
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
        val allowed = computers.allowMetadataAlways(pairing.computerId)?.pairing ?: return false
        _state.update { if (it.pairing === pairing) it.copy(pairing = allowed) else it }
        // The ping in flight belongs to the replaced pairing object, so its answer is dropped: ask again now.
        pingSoon()
        return true
    }

    /** The sync API of the current pairing, or null when there is none. */
    internal fun api(): SxmicSyncApi? = _state.value.pairing?.let(apiFactory)

    /** The sync API of the saved computer that knows this phone as [deviceId], current or not. */
    internal fun apiOf(deviceId: String): SxmicSyncApi? =
        computers.list.value.byDevice(deviceId)?.pairing?.let(apiFactory)

    /** The stored job, when it is the current computer's. */
    suspend fun loadJob(): SxmicJobState? {
        val deviceId = load()?.deviceId
        return storedJob.load()?.takeIf { it.deviceId == deviceId }
    }

    /**
     * Forgets the stored transfer without waiting for its computer, which is told in the background when it can be
     * reached: to it the transfer is one the user stopped.
     */
    suspend fun cancelJob() {
        val job = storedJob.current.value ?: return
        storedJob.clear()
        val api = apiOf(job.deviceId) ?: return
        launchDetached { api.pause(job.requestId, SxmicPauseReason.USER_STOP) }
    }

    /**
     * Sends the pause the stored job still owes the PC (PROTOCOL.md 7.4), if any. True once nothing is owed: the
     * pause was taken, or the PC answered it cannot be paused any more (the request ended or is paused already).
     * False when the PC could not be reached; the page tries again later.
     */
    suspend fun reportOwedPause(): Boolean = pauseMutex.withLock {
        load()
        val job = storedJob.load() ?: return true
        val owed = job.owedPause ?: return true
        val api = apiOf(job.deviceId) ?: return false
        val outcome = api.pause(job.requestId, owed)
        val settled = when (outcome) {
            is SxmicOutcome.Ok -> true
            is SxmicOutcome.Failed -> !SxmicBackoff.isTransient(outcome.failure)
        }
        if (settled) storedJob.update { if (it.requestId == job.requestId) it.copy(pauseReported = true) else it }
        settled
    }

    /** Runs [block] in the process scope (work that must outlive the page, such as reporting a pause). */
    fun launchDetached(block: suspend CoroutineScope.() -> Unit): Job = scope.launch(block = block)

    /**
     * One round of the automatic choice: the computer that wins is current from then on and is pinged at once. When
     * none answers the last used one shows why, and the next round follows after the returned seconds.
     */
    private suspend fun chooseOnce(): Int {
        val candidates = computers.list.value.byLastUse
        if (!permission.granted()) {
            _state.update { it.copy(link = SxmicLink.PERMISSION_NEEDED, failure = null) }
            return CHOOSE_EVERY_SECONDS
        }
        val failures = ConcurrentHashMap<String, SxmicFailure>()
        val found = SxmicComputerPicker { computer ->
            when (val answer = service.identify(computer.pairing.endpoint, computer.pairing.fingerprint)) {
                is SxmicOutcome.Ok -> true

                is SxmicOutcome.Failed -> {
                    failures[computer.id] = answer.failure
                    false
                }
            }
        }.pick(candidates)
        if (found != null) {
            _state.update {
                if (it.choosing) it.copy(pairing = found.pairing, choosing = false, link = SxmicLink.CHECKING) else it
            }
            return pingOnce()
        }
        _state.update { if (it.choosing) it.failed(it.pairing?.let { p -> failures[p.computerId] }) else it }
        return CHOOSE_EVERY_SECONDS
    }

    /** The state after the current computer could not be used because of [failure]. */
    private fun SxmicSessionState.failed(failure: SxmicFailure?): SxmicSessionState = when {
        failure == null || failure == SxmicFailure.Unreachable ->
            copy(link = SxmicLink.NOT_REACHABLE, failure = SxmicFailure.Unreachable)

        // Another saved computer has this address now: the one meant is just not there.
        failure is SxmicFailure.IdentityChanged && computers.list.value.byId(failure.seenComputerId) != null ->
            copy(link = SxmicLink.NOT_REACHABLE, failure = SxmicFailure.Unreachable)

        failure is SxmicFailure.IdentityChanged -> copy(link = SxmicLink.IDENTITY_CHANGED, failure = failure)

        else -> copy(link = SxmicLink.FAILED, failure = failure)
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
                computers.noteConnected(pairing.computerId, outcome.value.computerName)
                if (_state.value.pairing !== pairing) return SxmicProtocol.DEFAULT_HEARTBEAT_SECONDS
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
                    if (leaving == pairing.computerId) return SxmicProtocol.DEFAULT_HEARTBEAT_SECONDS
                    // Not cut short by a wake: the pairing and its "Always allow" choice go together.
                    withContext(NonCancellable) { forget(pairing.computerId, removedOnPc = true) }
                    return SxmicProtocol.DEFAULT_HEARTBEAT_SECONDS
                }
                _state.update { if (it.pairing === pairing) it.failed(failure) else it }
                pairing.heartbeatSeconds
            }
        }
    }

    companion object {
        /** The shortest time from one ping to the next, however fast the PC answers. */
        const val MIN_PING_GAP_MS = SxmicPingLoop.MIN_GAP_MS

        /** The pause between two rounds of the automatic choice while no computer answers. */
        const val CHOOSE_EVERY_SECONDS = 3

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
            store = FileSxmicComputerStore(app.noBackupFilesDir, KeystoreSecretWrapper()),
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
