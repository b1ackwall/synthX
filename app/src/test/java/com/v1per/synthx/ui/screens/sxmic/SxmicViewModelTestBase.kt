package com.v1per.synthx.ui.screens.sxmic

import com.v1per.synthx.data.sxmic.sync.FakeHistoryStore
import com.v1per.synthx.data.sxmic.sync.SxmicKeptPlaysStore
import java.io.File
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.v1per.synthx.R
import com.v1per.synthx.data.sxmic.SxmicEndpoint
import com.v1per.synthx.data.sxmic.SxmicErrorCode
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicPairingResult
import com.v1per.synthx.data.sxmic.SxmicPauseReason
import com.v1per.synthx.data.sxmic.SxmicPermissionCheck
import com.v1per.synthx.data.sxmic.SxmicPing
import com.v1per.synthx.data.sxmic.SxmicRequest
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import com.v1per.synthx.data.sxmic.SxmicRequestState
import com.v1per.synthx.data.sxmic.sync.FakePairingService
import com.v1per.synthx.data.sxmic.sync.FakeComputerStore
import com.v1per.synthx.data.sxmic.sync.FakeDiscovery
import com.v1per.synthx.data.sxmic.sync.FakeJobTransactionDao
import com.v1per.synthx.data.sxmic.sync.FakePlayTransactionDao
import com.v1per.synthx.data.sxmic.sync.SxmicPlayRecorder
import com.v1per.synthx.data.sxmic.sync.FakeSyncApi
import com.v1per.synthx.data.sxmic.sync.FakeTransactionDao
import com.v1per.synthx.data.sxmic.sync.SxmicCancelStore
import com.v1per.synthx.data.sxmic.sync.SxmicJobRecorder
import com.v1per.synthx.data.sxmic.sync.SxmicJobState
import com.v1per.synthx.data.sxmic.sync.SxmicJobStore
import com.v1per.synthx.data.sxmic.SxmicMetadataSummary
import com.v1per.synthx.data.sxmic.sync.SxmicHistoryRunState
import com.v1per.synthx.data.sxmic.sync.SxmicHistoryRunner
import com.v1per.synthx.data.sxmic.sync.SxmicMetadataRunner
import com.v1per.synthx.data.sxmic.sync.SxmicMetadataSendState
import com.v1per.synthx.data.sxmic.sync.SxmicSession
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures
import com.v1per.synthx.data.sxmic.sync.SxmicTransactionFollower
import com.v1per.synthx.data.sxmic.sync.SxmicTransactionLog
import com.v1per.synthx.data.sxmic.sync.SxmicTransactionRecorder
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures.PAIRING
import com.v1per.synthx.ui.testing.TestTimeouts
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The page's fixture: a session over fakes, a job store in a temporary folder, and a recorded service. */
@OptIn(ExperimentalCoroutinesApi::class)
internal abstract class SxmicViewModelTestBase {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm()

    @get:Rule
    val folder = TemporaryFolder()

    protected val scheduler = TestCoroutineScheduler()
    protected val dispatcher = UnconfinedTestDispatcher(scheduler)
    protected val service = FakePairingService()
    protected val store = FakeComputerStore()
    protected val api = FakeSyncApi()
    protected val discovery = FakeDiscovery()
    protected var granted = true
    protected var serviceStarts = 0
    protected var serviceStops = 0
    protected var serviceCancels = 0

    /** Whether Android allows the foreground, the starts for accepted work, and the removed time limit notices. */
    protected var foregroundAllowed = true
    protected var workStarts = 0
    protected var limitNoticesCleared = 0

    /** The `metadata` requests whose send the page started, and what each send ends in. */
    protected val historyRuns = mutableListOf<String>()
    protected var historyResult: (String) -> SxmicHistoryRunState = { SxmicHistoryRunState.Added(it, 1, 0) }
    protected val metadataSends = mutableListOf<String>()
    protected var metadataResult: suspend (String) -> SxmicMetadataSendState = {
        SxmicMetadataSendState.Done(it, SxmicMetadataSummary(3, 1, 1, 2))
    }
    protected var ownSongCount: Int? = 7
    protected val viewModels = mutableListOf<SxmicViewModel>()
    protected val transactionRows = FakeTransactionDao()
    protected val jobRows = FakeJobTransactionDao()
    protected val playRows = FakePlayTransactionDao()
    protected val sessionScope = CoroutineScope(dispatcher)
    protected val jobStore by lazy { SxmicJobStore(folder.root) }
    protected var session: SxmicSession? = null
    private var controller: SxmicSyncController? = null

    /** This phone's clock, for the session and the popup alike. */
    protected var nowMillis = 1_000L
    protected val networkChanges = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    init {
        Dispatchers.setMain(dispatcher)
    }

    @After fun tearDown() {
        viewModels.forEach { it.viewModelScope.cancel() }
        sessionScope.cancel()
        Dispatchers.resetMain()
    }

    protected fun viewModel(sdkInt: Int = 36, saved: SavedStateHandle = SavedStateHandle()): SxmicViewModel {
        val session = session(sdkInt)
        return SxmicViewModel(
            session = session,
            service = service,
            permission = session.permission,
            deviceName = { "Test phone" },
            build = "debug",
            sync = controller(),
            saved = saved,
        ).also(viewModels::add)
    }

    /** What the last process held in memory is gone; what it stored stays. */
    protected fun newProcess() {
        session = null
        controller = null
    }

    /** The one session of the process. */
    protected fun session(sdkInt: Int = 36, enabled: Boolean = true): SxmicSession = session ?: SxmicSession(
        store = store,
        jobStore = jobStore,
        service = service,
        permission = SxmicPermissionCheck(sdkInt) { granted },
        scope = sessionScope,
        io = dispatcher,
        apiFactory = { api },
        clock = { nowMillis },
        enabled = enabled,
        discovery = discovery,
        cancelStore = SxmicCancelStore(folder.root),
        keptPlays = SxmicKeptPlaysStore(File(folder.root, SxmicKeptPlaysStore.DIRECTORY)),
        playHistory = FakeHistoryStore(),
    ).also { session = it }

    /** The one sync controller of the process. */
    protected fun controller(): SxmicSyncController = controller ?: session().let { session ->
        SxmicSyncController(
            session = session,
            scope = sessionScope,
            // Like the real service, which reports itself running as it starts.
            startService = {
                serviceStarts++
                if (foregroundAllowed) session.setServiceRunning(true)
                foregroundAllowed
            },
            startForWork = {
                workStarts++
                foregroundAllowed
            },
            stopService = { serviceStops++ },
            cancelService = {
                serviceCancels++
                session.setServiceRunning(false)
            },
            clearLimitNotice = { limitNoticesCleared++ },
            metadataRunner = {
                SxmicMetadataRunner { request ->
                    metadataSends += request.id
                    metadataResult(request.id)
                }
            },
            historyRunner = {
                SxmicHistoryRunner { request ->
                    historyRuns += request.id
                    historyResult(request.id)
                }
            },
            songCount = { ownSongCount },
            transactions = transactionLog(session),
        ).also { controller = it }
    }

    /** The record of transactions, over [transactionRows]; like the app's, it follows the session from the start. */
    private fun transactionLog(session: SxmicSession): SxmicTransactionLog {
        val recorder = SxmicTransactionRecorder({ transactionRows }, sessionScope, clock = { nowMillis })
        val jobs = SxmicJobRecorder(recorder, { jobRows }, names = { emptyMap() }, clock = { nowMillis })
        val plays = SxmicPlayRecorder(recorder, { playRows }, names = { emptyMap() }, clock = { nowMillis })
        return SxmicTransactionFollower(session, recorder, jobs, plays).also { it.start(sessionScope) }
    }

    protected fun appViewModel() = SxmicAppViewModel(session(), controller(), networkChanges, now = { nowMillis })

    /** synthX is on screen, on any page; the returned scope stands for its STARTED lifecycle. */
    protected fun SxmicAppViewModel.show(): CoroutineScope = CoroutineScope(dispatcher).also {
        it.launch { runWhileVisible() }
    }

    /** The page is on screen, with the app shell around it. */
    protected fun SxmicViewModel.show(): CoroutineScope = appViewModel().show().also {
        it.launch { runWhileVisible() }
    }

    /** The user leaves the page: its view model ends. */
    protected fun SxmicViewModel.close() {
        val store = ViewModelStore()
        ViewModelProvider.create(store, viewModelFactory { initializer { this@close } })[SxmicViewModel::class]
        store.clear()
    }

    protected fun answer(request: SxmicRequest?) {
        service.pingResult = { SxmicOutcome.Ok(SxmicPing(10, listOfNotNull(request))) }
    }

    /** Through the address step to the code step of a computer that is not saved yet. */
    protected fun SxmicViewModel.fill(address: String = "192.168.50.20", code: String = "7kqm–4zpx") {
        onAddressChange(address)
        if (!uiState.value.form.codeStep) submitForm()
        onCodeChange(code)
    }
}
