package com.v1per.synthx.ui.screens.sxmic

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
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
import com.v1per.synthx.data.sxmic.sync.FakeSyncApi
import com.v1per.synthx.data.sxmic.sync.SxmicJobState
import com.v1per.synthx.data.sxmic.sync.SxmicJobStore
import com.v1per.synthx.data.sxmic.SxmicMetadataSummary
import com.v1per.synthx.data.sxmic.sync.SxmicHistoryRunState
import com.v1per.synthx.data.sxmic.sync.SxmicHistoryRunner
import com.v1per.synthx.data.sxmic.sync.SxmicMetadataRunner
import com.v1per.synthx.data.sxmic.sync.SxmicMetadataSendState
import com.v1per.synthx.data.sxmic.sync.SxmicSession
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures
import com.v1per.synthx.data.sxmic.sync.SxmicSyncFixtures.PAIRING
import com.v1per.synthx.ui.testing.TestTimeouts
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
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
    protected val sessionScope = CoroutineScope(dispatcher)
    protected val jobStore by lazy { SxmicJobStore(folder.root) }
    protected var session: SxmicSession? = null

    init {
        Dispatchers.setMain(dispatcher)
    }

    @After fun tearDown() {
        viewModels.forEach { it.viewModelScope.cancel() }
        sessionScope.cancel()
        Dispatchers.resetMain()
    }

    protected fun viewModel(sdkInt: Int = 36, saved: SavedStateHandle = SavedStateHandle()): SxmicViewModel {
        val permission = SxmicPermissionCheck(sdkInt) { granted }
        val session = session ?: SxmicSession(
            store = store,
            jobStore = jobStore,
            service = service,
            permission = permission,
            scope = sessionScope,
            io = dispatcher,
            apiFactory = { api },
            clock = { 1_000L },
        ).also { session = it }
        return SxmicViewModel(
            session = session,
            service = service,
            permission = permission,
            deviceName = { "Test phone" },
            build = "debug",
            syncFactory = { scope ->
                SxmicSyncController(
                    session = session,
                    scope = scope,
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
                )
            },
            saved = saved,
        ).also(viewModels::add)
    }

    /** The page becomes visible; the returned scope stands for its STARTED lifecycle. */
    protected fun SxmicViewModel.show(): CoroutineScope = CoroutineScope(dispatcher).also {
        it.launch { runWhileVisible() }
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
