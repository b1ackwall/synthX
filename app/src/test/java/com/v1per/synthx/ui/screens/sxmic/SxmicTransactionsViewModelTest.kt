package com.v1per.synthx.ui.screens.sxmic

import android.database.SQLException
import androidx.lifecycle.viewModelScope
import com.v1per.synthx.R
import com.v1per.synthx.data.sxmic.sync.FakeJobTransactionDao
import com.v1per.synthx.data.sxmic.sync.FakeTransactionDao
import com.v1per.synthx.data.sxmic.sync.SxmicJobEventEntity
import com.v1per.synthx.data.sxmic.sync.SxmicJobSongEntity
import com.v1per.synthx.data.sxmic.sync.SxmicTransactionEntity
import com.v1per.synthx.data.sxmic.sync.SxmicTransactionState
import com.v1per.synthx.ui.testing.TestTimeouts
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The list at the bottom of the sXmic page: whose transactions it shows, how many, and in which words. */
@OptIn(ExperimentalCoroutinesApi::class)
class SxmicTransactionsViewModelTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm()

    private val dispatcher = UnconfinedTestDispatcher()
    private val watching = CoroutineScope(dispatcher)
    private val dao = FakeTransactionDao()
    private val computer = MutableStateFlow<String?>("computer-a")

    init {
        Dispatchers.setMain(dispatcher)
    }

    @After fun tearDown() {
        watching.cancel()
        Dispatchers.resetMain()
    }

    private val viewModels = mutableListOf<SxmicTransactionsViewModel>()

    private fun viewModel() = SxmicTransactionsViewModel(computer, dao::newest).also { vm ->
        viewModels += vm
        watching.launch { vm.uiState.collect { } }
    }

    private fun entity(
        number: Int,
        computerId: String = "computer-a",
        state: SxmicTransactionState = SxmicTransactionState.SUCCESS,
    ) = SxmicTransactionEntity(
        id = "r_$number",
        type = "library_info",
        computerId = computerId,
        computerName = "Example PC",
        phoneName = "Example phone",
        state = state.wire,
        askedAt = number * 1_000L,
        songs = 5,
    )

    private fun SxmicTransactionsViewModel.ids() = assertNotNull(uiState.value.rows).map { it.id }

    @Test fun theNewestAreShownTenAtATimeWithTheOpenOneOnTop() {
        dao.rows.value = (1..23).map { entity(it) } + entity(0, state = SxmicTransactionState.WAITING)
        val vm = viewModel()
        assertEquals(listOf("r_0") + (23 downTo 15).map { "r_$it" }, vm.ids())
        assertTrue(vm.uiState.value.more)
        vm.showMore()
        assertEquals(20, vm.ids().size)
        vm.showMore()
        assertEquals(24, vm.ids().size)
        assertFalse(vm.uiState.value.more)
        // It updates by itself, and takes its place among the others once it is over.
        dao.rows.value = dao.rows.value.map { if (it.id == "r_0") it.copy(state = "expired") else it }
        assertEquals("r_0", vm.ids().last())
    }

    @Test fun anotherComputerShowsItsOwnFromTheStart() {
        dao.rows.value = (1..12).map { entity(it) } + (21..35).map { entity(it, computerId = "computer-b") }
        val vm = viewModel()
        vm.showMore()
        vm.toggle("r_12")
        assertEquals((12 downTo 1).map { "r_$it" }, vm.ids())
        computer.value = "computer-b"
        assertEquals((35 downTo 26).map { "r_$it" }, vm.ids())
        assertNull(vm.uiState.value.opened)
        computer.value = null
        assertNull(vm.uiState.value.rows, "none selected")
        computer.value = "computer-c"
        assertEquals(emptyList(), vm.ids())
        computer.value = "computer-a"
        assertEquals("r_12", vm.ids().first(), "the list returns with its computer")
    }

    @Test fun aTapOpensOneRowAndAnotherTapClosesIt() {
        dao.rows.value = listOf(entity(1), entity(2))
        val vm = viewModel()
        vm.toggle("r_1")
        assertEquals("r_1", vm.uiState.value.opened)
        vm.toggle("r_2")
        assertEquals("r_2", vm.uiState.value.opened)
        vm.toggle("r_2")
        assertNull(vm.uiState.value.opened)
    }

    /** The list of every song is closed at first, loads in pages and closes with the row. */
    @Test fun theSongsOfAJobAreShownAPageAtATime() {
        val jobs = FakeJobTransactionDao()
        dao.rows.value = listOf(entity(1))
        jobs.songs.value = (1..250).associate { number ->
            val step = if (number <= 2) "failed" else "on_phone"
            ("r_1" to "s$number") to SxmicJobSongEntity("r_1", "s$number", "T%03d".format(number), null, null, step)
        }
        jobs.lines.value = mapOf("r_1" to listOf(SxmicJobEventEntity("r_1", 0, 1, "accepted")))
        val vm = SxmicTransactionsViewModel(computer, dao::newest, jobs::watchEvents, jobs::watchSongs)
        viewModels += vm
        watching.launch { vm.uiState.collect { } }
        fun details() = vm.uiState.value.details
        assertEquals(SxmicJobDetails(), details())
        vm.toggle("r_1")
        assertEquals(listOf(1, 2), listOf(details().events.size, details().problems.size))
        assertNull(details().songs)
        vm.toggleSongs()
        assertEquals(100 to true, details().run { songs?.size to moreSongs })
        vm.showMoreSongs()
        vm.showMoreSongs()
        assertEquals(250 to false, details().run { songs?.size to moreSongs })
        vm.toggle("r_1")
        vm.toggle("r_1")
        assertNull(details().songs)
    }

    @Test fun anUnreadableListSaysSo() {
        val vm = SxmicTransactionsViewModel(computer, newest = { _, _ -> flow { throw SQLException("damaged") } })
        watching.launch { vm.uiState.collect { } }
        assertTrue(vm.uiState.value.unreadable)
        vm.viewModelScope.cancel()
    }

    @Test fun everyEndSaysWhy() {
        fun row(state: SxmicTransactionState, reason: String? = null, by: String? = null) =
            entity(1, state = state).copy(reason = reason, cancelledBy = by).toRow()

        val expected = listOf(
            row(SxmicTransactionState.WAITING) to R.string.sxmic_transaction_result_waiting,
            row(SxmicTransactionState.RUNNING) to R.string.sxmic_transaction_result_running,
            row(SxmicTransactionState.SUCCESS) to null,
            row(SxmicTransactionState.FAILED, "backend_restarted") to R.string.sxmic_failed_backend_restarted,
            row(SxmicTransactionState.DECLINED) to R.string.sxmic_transaction_reason_declined,
            row(SxmicTransactionState.EXPIRED, "not_answered") to R.string.sxmic_transaction_reason_not_answered,
            row(SxmicTransactionState.EXPIRED, "not_picked_up") to R.string.sxmic_transaction_reason_not_picked_up,
            row(SxmicTransactionState.CANCELLED, "pc_cancelled", "computer") to
                R.string.sxmic_transaction_reason_cancelled_there,
            row(SxmicTransactionState.CANCELLED, by = "phone") to R.string.sxmic_transaction_reason_cancelled_here,
            row(SxmicTransactionState.CANCELLED, "device_removed", "computer") to
                R.string.sxmic_transaction_reason_removed_there,
            row(SxmicTransactionState.CANCELLED, "device_removed", "phone") to
                R.string.sxmic_transaction_reason_removed_here,
            row(SxmicTransactionState.UNCONFIRMED) to R.string.sxmic_transaction_reason_unconfirmed,
        )
        for ((row, text) in expected) assertEquals(text, SxmicTransactionText.result(row), "$row")
        val noCounts = entity(1).copy(songs = null).toRow()
        assertEquals(R.string.sxmic_transaction_result_complete, SxmicTransactionText.result(noCounts))
    }

    @Test fun aRowSaysHowItWasAcceptedAndHowLongItTook() {
        val done = entity(1).copy(acceptedBy = "always", acceptedAt = 10_000, finishedAt = 15_900)
        assertEquals(SxmicAccepted.ALWAYS to 5L, done.toRow().run { accepted to seconds })
        assertEquals(SxmicAccepted.BY_HAND, done.copy(acceptedBy = "user").toRow().accepted)
        assertEquals(SxmicAccepted.SOMEHOW, done.copy(acceptedBy = null).toRow().accepted)
        assertEquals(0, done.copy(finishedAt = 9_000).toRow().seconds, "two clocks")
        val waiting = entity(1, state = SxmicTransactionState.WAITING).toRow()
        assertEquals(SxmicAccepted.NOT to null, waiting.accepted to waiting.seconds)
    }
}
