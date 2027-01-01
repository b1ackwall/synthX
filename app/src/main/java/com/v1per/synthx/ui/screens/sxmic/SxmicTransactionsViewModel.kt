package com.v1per.synthx.ui.screens.sxmic

import android.content.Context
import android.database.SQLException
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.v1per.synthx.data.sxmic.sync.SxmicSession
import com.v1per.synthx.data.sxmic.sync.SxmicTransactionDatabase
import com.v1per.synthx.data.sxmic.sync.SxmicTransactionEntity
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update

/**
 * The transactions at the bottom of the sXmic page: those of the computer in use, [PAGE] at a time, updated as they
 * change. Another computer starts again with its first page and nothing opened.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SxmicTransactionsViewModel internal constructor(
    computerId: Flow<String?>,
    private val newest: (computerId: String, limit: Int) -> Flow<List<SxmicTransactionEntity>>,
) : ViewModel() {
    private val limit = MutableStateFlow(PAGE)
    private val opened = MutableStateFlow<String?>(null)

    val uiState: StateFlow<SxmicTransactionsUiState> = computerId.distinctUntilChanged()
        .flatMapLatest { id ->
            flow {
                limit.value = PAGE
                opened.value = null
                emit(SxmicTransactionsUiState())
                if (id != null) emitAll(listOf(id))
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(KEPT_MS), SxmicTransactionsUiState())

    private fun listOf(computerId: String): Flow<SxmicTransactionsUiState> =
        combine(limit.flatMapLatest { page(computerId, it) }, opened) { page, open -> page.copy(opened = open) }

    private fun page(computerId: String, size: Int): Flow<SxmicTransactionsUiState> = newest(computerId, size + 1)
        .map { rows -> SxmicTransactionsUiState(rows.take(size).map { it.toRow() }, more = rows.size > size) }
        .catch { if (it is SQLException) emit(SxmicTransactionsUiState(unreadable = true)) else throw it }

    fun showMore() = limit.update { it + PAGE }

    /** Opens the details below a row, or closes them. */
    fun toggle(id: String) = opened.update { if (it == id) null else id }

    class Factory(private val context: Context) : ViewModelProvider.Factory {
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            if (!modelClass.isAssignableFrom(SxmicTransactionsViewModel::class.java)) {
                throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
            }
            val app = context.applicationContext
            // Class<T> is erased; this factory only ever builds SxmicTransactionsViewModel.
            @Suppress("UNCHECKED_CAST")
            return SxmicTransactionsViewModel(
                computerId = SxmicSession.get(app).state.map { it.pairing?.computerId },
                newest = { computerId, limit ->
                    flow {
                        emitAll(SxmicTransactionDatabase.getInstance(app).transactionDao().newest(computerId, limit))
                    }
                },
            ) as T
        }
    }

    internal companion object {
        const val PAGE = 10

        /** A rotation keeps the list. */
        private const val KEPT_MS = 5_000L
    }
}
