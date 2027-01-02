package com.v1per.synthx.data.sxmic.sync

import android.content.Context
import com.v1per.synthx.data.sxmic.LibraryFingerprintWire
import com.v1per.synthx.data.sxmic.SxmicBackoff
import com.v1per.synthx.data.sxmic.SxmicSyncApi
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicFoundComputer
import com.v1per.synthx.data.sxmic.SxmicNoDiscovery
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicPairing
import com.v1per.synthx.data.sxmic.SxmicComputer
import com.v1per.synthx.data.sxmic.SxmicComputerStore
import com.v1per.synthx.data.sxmic.SxmicDiscovery
import com.v1per.synthx.data.sxmic.SxmicEndpoint
import com.v1per.synthx.data.sxmic.SxmicPauseReason
import com.v1per.synthx.data.sxmic.SxmicPermissionCheck
import com.v1per.synthx.data.sxmic.SxmicRequest
import com.v1per.synthx.data.sxmic.SxmicService
import com.v1per.synthx.data.sxmic.shortId
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The current computer, the one heartbeat of the process (PROTOCOL.md 7.0 and 10.1 to 10.2) and the shared sync state.
 *
 * Several computers may be saved ([computers]); one is current. It is chosen once per process ([startApp]) and as the
 * sXmic page is entered while no computer answers ([enterPage]): by [SxmicComputerPicker], or as the computer of an
 * open transfer. [select] is the user's choice. Nothing else changes it: a computer that stops answering stays
 * current. While [lock] is set it cannot be changed at all. A computer found at a new address ([followAddresses]) is
 * still the same one.
 *
 * The ping loop runs only while synthX is on screen: the app holds it on every page once a computer is saved
 * ([Holder.APP]), and the sXmic page while it is visible ([Holder.PAGE]). The transfer service never pings (its own
 * calls count as contact). Each ping is held by the PC for up to 25 s and the next one goes out as soon as an answer
 * arrives. While [enabled] is false nothing is ever sent. Built once per process by [get] (manual DI, like
 * RestoreCoordinator).
 */
class SxmicSession internal constructor(
    store: SxmicComputerStore,
    jobStore: SxmicJobStore,
    private val service: SxmicService,
    val permission: SxmicPermissionCheck,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    /** The API of a computer whose pairing is read again for every call: its address may change. */
    private val apiFactory: (() -> SxmicPairing) -> SxmicSyncApi,
    private val clock: () -> Long = System::currentTimeMillis,
    /** This phone's library fingerprint, or null when it cannot be read; it must not throw. */
    library: suspend () -> LibraryFingerprintWire? = { null },
    /** False in release and benchmark builds: they never connect. */
    val enabled: Boolean = true,
    private val discovery: SxmicDiscovery = SxmicNoDiscovery,
) {
    /** Who may hold the heartbeat, each only while synthX is on screen (PROTOCOL.md 10.1). */
    enum class Holder {
        /** The app, on any page, with a computer saved. */
        APP,

        /** The visible sXmic page: an unreachable computer is tried again every few seconds. */
        PAGE,
    }

    val computers = SxmicComputers(store, io, clock)

    /** The stored transfer, of whichever computer. */
    val storedJob = SxmicStoredJob(jobStore, io)

    private val _state = MutableStateFlow(SxmicSessionState())
    val state: StateFlow<SxmicSessionState> = _state.asStateFlow()

    private val _jobProgress = MutableStateFlow<SxmicJobProgress?>(null)

    /** The running job's progress, published by the service's runner; null when no job runs. */
    val jobProgress: StateFlow<SxmicJobProgress?> = _jobProgress.asStateFlow()

    private val _serviceRunning = MutableStateFlow(false)

    /** True while the service runs a transfer in this process. */
    val serviceRunning: StateFlow<Boolean> = _serviceRunning.asStateFlow()

    private val _serviceRefusals = MutableStateFlow(0)

    /** Counts the times Android refused to run the service in the foreground. */
    val serviceRefusals: StateFlow<Int> = _serviceRefusals.asStateFlow()

    /** The accepted library sends, deliveries of plays and undos. */
    val work = SxmicAcceptedWork(scope)

    /** Records what transfers and deliveries do. */
    internal val jobRecord = SxmicJobRecord()

    /** An answer that may start a transfer is on its way to the current computer. */
    private val answering = MutableStateFlow(false)

    /** Every kind of work that keeps the current computer, as one value; null when it may be changed. */
    val lock: Flow<SxmicLock?> = combine(
        storedJob.current,
        _serviceRunning,
        work.metadataSend,
        work.historyRun,
        answering,
    ) {
            job,
            running,
            send,
            run,
            answer,
        ->
        sxmicLock(job, running, send, run, answer)
    }.distinctUntilChanged()

    private val finder = SxmicAddressFinder(discovery, service, permission)
    private val follower =
        SxmicAddressFollower(finder, _state, computers.list, _serviceRunning) { computer, endpoint ->
            if (moveTo(computer, endpoint) != null) pingSoon()
        }

    private val rounds = SxmicHeartbeat(
        state = _state,
        computers = computers,
        service = service,
        permission = permission,
        findMoved = { computer, limitMs ->
            var moved: SxmicComputer? = null
            finder.search(listOf(computer), limitMs) { found, endpoint -> moved = moveTo(found, endpoint) }
            moved
        },
        libraryCheck = SxmicLibraryCheck(scope, library) { deviceId ->
            apiOf(deviceId)?.takeIf { _state.value.pairing?.deviceId == deviceId }
        },
        clock = clock,
        isLeaving = { it == leaving },
        removedThere = { forget(it, removedOnPc = true) },
    )
    private val heartbeat = SxmicPingLoop(scope, steady = { holderCount(Holder.PAGE) > 0 }) {
        load()
        rounds.beat()
    }

    /** The computer being unpaired: the heartbeat's 401 from it is no news. */
    @Volatile private var leaving: String? = null
    private val loadMutex = Mutex()

    /** Which computer is current was settled in this process; [choiceMutex] keeps two entries in their order. */
    @Volatile private var decided = false
    private val choiceMutex = Mutex()
    private val pauseMutex = Mutex()

    /** What keeps the current computer now, or null. */
    fun lockNow(): SxmicLock? = sxmicLock(
        storedJob.current.value,
        _serviceRunning.value,
        work.metadataSend.value,
        work.historyRun.value,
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

    /** synthX is on screen: the first time in this process the computer is chosen, later nothing changes. */
    suspend fun startApp(): Unit = choiceMutex.withLock {
        load()
        if (!decided) choose()
    }

    /** The sXmic page was entered: unless a computer is connected, it is chosen again. */
    suspend fun enterPage(): Unit = choiceMutex.withLock {
        load(again = true)
        if (!decided || !(isConnected() || _state.value.choosing)) choose()
    }

    /**
     * Android recreated the page, which had [id] as its computer (null: none). Not an entry: the computer stays, even
     * when the process was replaced too.
     */
    suspend fun restorePage(id: String?): Unit = choiceMutex.withLock {
        load()
        if (decided) return
        val list = computers.list.value
        makeCurrent((list.byDevice(storedJob.current.value?.deviceId) ?: list.byId(id))?.pairing)
    }

    /** An open transfer's computer is current; without one the automatic choice starts. */
    private fun choose() {
        val owner = computers.list.value.byDevice(storedJob.current.value?.deviceId)
        when {
            owner != null -> if (_state.value.pairing?.computerId != owner.id) makeCurrent(owner.pairing)
            lockNow() != null -> Unit
            else -> makeCurrent(computers.list.value.byLastUse.firstOrNull()?.pairing, choosing = true)
        }
    }

    /** The current computer answered within the time that a held ping and its successor take. */
    private fun isConnected(): Boolean {
        val state = _state.value
        val last = state.lastContactMillis ?: return false
        return state.link == SxmicLink.CONNECTED && clock() - last < CONTACT_COUNTS_MS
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

    /** Claims the heartbeat; it runs from the first holder to the last one's release, and never unless [enabled]. */
    fun acquire(holder: Holder): SxmicHold {
        if (!enabled) return SxmicHold { }
        if (holder == Holder.PAGE) retrySoon()
        return heartbeat.acquire(holder.ordinal)
    }

    /** Holds the heartbeat until the caller is cancelled (callers run it under repeatOnLifecycle(STARTED)). */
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

    /**
     * Tries an unreachable computer again now, and every few seconds at first, and looks for it on the network again; a
     * ping in flight is left alone.
     */
    fun retrySoon() {
        heartbeat.retrySoon()
        follower.searchAgain()
    }

    /**
     * Finds a computer again whose address changed (PROTOCOL.md 4.4); returns only when cancelled. Run while synthX is
     * on screen and while a transfer runs, and never unless [enabled].
     */
    suspend fun followAddresses() {
        if (enabled) follower.follow()
    }

    /** The running transfer lost its computer, or reached it again. */
    fun noteTransferReach(lost: Boolean) =
        follower.noteTransfer(computers.list.value.byDevice(storedJob.current.value?.deviceId)?.id?.takeIf { lost })

    /** The sXmic computers on the network that are not saved here, searched for while collected. */
    fun newComputers(): Flow<List<SxmicFoundComputer>> = if (!enabled) {
        emptyFlow()
    } else {
        combine(discovery.found(), computers.list) { found, list ->
            found.filter { new -> list.computers.none { it.shortId == new.shortId } }
        }
    }

    /**
     * Saves [endpoint], at which the computer just proved to be [computer]. Null when it is no longer saved, or when it
     * could not be written: then the old address stays.
     */
    private suspend fun moveTo(computer: SxmicComputer, endpoint: SxmicEndpoint): SxmicComputer? =
        withContext(NonCancellable) {
            val saved = computers.list.value.byId(computer.id) ?: return@withContext null
            if (saved.pairing.endpoint == endpoint) return@withContext saved
            val moved = computers.move(saved.id, endpoint) ?: return@withContext null
            _state.update { if (it.pairing?.computerId == moved.id) it.copy(pairing = moved.pairing) else it }
            moved
        }

    /** How long [request] stays open if nothing happens, by the computer's clock; null when it does not expire. */
    fun millisUntilExpiry(request: SxmicRequest): Long? = request.expiresAtSeconds?.let {
        it * MILLIS_PER_SECOND - (clock() + _state.value.serverAheadMillis)
    }

    /** Makes [pairing] (new, changed or another computer's) the current one and pings it at once. */
    fun makeCurrent(pairing: SxmicPairing?, choosing: Boolean = false) {
        decided = true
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

    /** Called by the service as a transfer starts and stops ([work] has its own state). */
    fun setServiceRunning(running: Boolean) {
        _serviceRunning.value = running
        if (!running) {
            _jobProgress.value = null
            follower.noteTransfer(lost = null)
        }
    }

    fun publishProgress(progress: SxmicJobProgress?) {
        _jobProgress.value = progress
    }

    /** Android refused the foreground service; what was accepted is kept. */
    fun noteServiceRefused() = _serviceRefusals.update { it + 1 }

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
    internal fun api(): SxmicSyncApi? = _state.value.pairing?.let(::apiFor)

    /** The sync API of the saved computer that knows this phone as [deviceId], current or not. */
    internal fun apiOf(deviceId: String): SxmicSyncApi? =
        computers.list.value.byDevice(deviceId)?.pairing?.let(::apiFor)

    private fun apiFor(pairing: SxmicPairing): SxmicSyncApi =
        apiFactory { computers.list.value.byId(pairing.computerId)?.pairing ?: pairing }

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
        jobRecord.stopped(job.requestId, SxmicPauseReason.USER_STOP.wire)
        val api = apiOf(job.deviceId) ?: return
        launchDetached { api.pause(job.requestId, SxmicPauseReason.USER_STOP) }
    }

    /**
     * Sends the pause the stored job still owes the PC (PROTOCOL.md 7.4), if any. True once nothing is owed: the
     * pause was taken, or the PC answered it cannot be paused any more (the request ended or is paused already).
     * False when the PC could not be reached; the next answer tries again.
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

    companion object {
        /** The shortest time from one ping to the next, however fast the PC answers. */
        const val MIN_PING_GAP_MS = SxmicPingLoop.MIN_GAP_MS
        private const val CONTACT_COUNTS_MS = 40_000L
        private const val MILLIS_PER_SECOND = 1_000L

        @Volatile private var instance: SxmicSession? = null

        /** The process's session, built from the application context on first use. */
        fun get(context: Context): SxmicSession = instance ?: synchronized(this) {
            instance ?: create(context.applicationContext).also { instance = it }
        }

        private fun create(app: Context): SxmicSession = createSxmicSession(app).also { session ->
            // A delivery's staged chunks that a dead process left behind (PROTOCOL.md 7.16, step 4).
            session.launchDetached { withContext(Dispatchers.IO) { SxmicHistoryStaging.of(app).clear() } }
        }
    }
}
