package com.v1per.synthx.ui.screens.sxmic

import android.content.Context
import android.database.SQLException
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.v1per.synthx.data.sxmic.sync.SxmicJobEventEntity
import com.v1per.synthx.data.sxmic.sync.SxmicJobSongEntity
import com.v1per.synthx.data.sxmic.sync.SxmicPlaySongEntity
import com.v1per.synthx.data.sxmic.sync.SxmicServicePlays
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
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update

/** What is recorded of a delivery of plays or an undo, by the transaction's ID. */
internal class SxmicPlayDetailReads(
    val services: (id: String) -> Flow<List<SxmicServicePlays>> = { flowOf(emptyList()) },
    val link: (id: String) -> Flow<Long?> = { flowOf(null) },
    /** The rows of the first so many songs. */
    val songs: (id: String, limit: Int) -> Flow<List<SxmicPlaySongEntity>> = { _, _ -> flowOf(emptyList()) },
)

/**
 * The transactions at the bottom of the sXmic page: those of the computer in use, [PAGE] at a time, updated as they
 * change. Another computer starts again with its first page and nothing opened.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SxmicTransactionsViewModel internal constructor(
    computerId: Flow<String?>,
    private val newest: (computerId: String, limit: Int) -> Flow<List<SxmicTransactionEntity>>,
    private val events: (id: String) -> Flow<List<SxmicJobEventEntity>> = { flowOf(emptyList()) },
    /** A job's failed and skipped songs, or all of them. */
    private val songs: (id: String, all: Boolean, limit: Int) -> Flow<List<SxmicJobSongEntity>> =
        { _, _, _ -> flowOf(emptyList()) },
    private val plays: SxmicPlayDetailReads = SxmicPlayDetailReads(),
) : ViewModel() {
    private val limit = MutableStateFlow(PAGE)
    private val opened = MutableStateFlow<String?>(null)

    /** How many songs of the opened job are shown; 0 while their list is closed. */
    private val songLimit = MutableStateFlow(0)

    val uiState: StateFlow<SxmicTransactionsUiState> = computerId.distinctUntilChanged()
        .flatMapLatest { id ->
            flow {
                limit.value = PAGE
                opened.value = null
                songLimit.value = 0
                emit(SxmicTransactionsUiState())
                if (id != null) emitAll(listOf(id))
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(KEPT_MS), SxmicTransactionsUiState())

    private fun listOf(computerId: String): Flow<SxmicTransactionsUiState> =
        combine(limit.flatMapLatest { page(computerId, it) }, opened.flatMapLatest(::detailsOf)) { page, (open, job) ->
            page.copy(opened = open, details = job)
        }

    private fun detailsOf(id: String?): Flow<Pair<String?, SxmicJobDetails>> = if (id == null) {
        flowOf(null to SxmicJobDetails())
    } else {
        combine(
            events(id),
            songs(id, false, MAX_PROBLEMS),
            songLimit.flatMapLatest {
                songPage(id, it)
            },
            playsOf(id),
        ) { lines, bad, all, plays ->
            id to SxmicJobDetails(lines, bad, all?.take(all.size.coerceAtMost(songLimit.value)), moreSongs(all), plays)
        }.onStart { emit(id to SxmicJobDetails()) }
            .catch { if (it is SQLException) emit(id to SxmicJobDetails()) else throw it }
    }

    private fun playsOf(id: String): Flow<SxmicPlayDetails> =
        combine(plays.services(id), plays.link(id), songLimit.flatMapLatest { playSongs(id, it) }) { all, at, songs ->
            val shown = songs?.take(songs.size.coerceAtMost(songLimit.value))
            SxmicPlayDetails(all, at, shown, moreSongs(songs))
        }

    private fun playSongs(id: String, size: Int): Flow<List<Pair<String, List<SxmicPlaySongEntity>>>?> =
        if (size == 0) flowOf(null) else plays.songs(id, size + 1).map { rows -> rows.groupBy { it.songId }.toList() }

    private fun songPage(id: String, size: Int): Flow<List<SxmicJobSongEntity>?> =
        if (size == 0) flowOf(null) else songs(id, true, size + 1)

    private fun moreSongs(read: List<*>?): Boolean = read != null && songLimit.value in 1..<read.size

    private fun page(computerId: String, size: Int): Flow<SxmicTransactionsUiState> = newest(computerId, size + 1)
        .map { rows -> SxmicTransactionsUiState(rows.take(size).map { it.toRow() }, more = rows.size > size) }
        .catch { if (it is SQLException) emit(SxmicTransactionsUiState(unreadable = true)) else throw it }

    fun showMore() = limit.update { it + PAGE }

    /** Opens the details below a row, or closes them. */
    fun toggle(id: String) {
        songLimit.value = 0
        opened.update { if (it == id) null else id }
    }

    /** Opens the list of every song of the opened job, or closes it. */
    fun toggleSongs() = songLimit.update { if (it == 0) SONG_PAGE else 0 }

    fun showMoreSongs() = songLimit.update { if (it == 0) 0 else it + SONG_PAGE }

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
                events = { id -> flow { emitAll(SxmicTransactionDatabase.getInstance(app).jobDao().watchEvents(id)) } },
                songs = { id, all, limit ->
                    flow { emitAll(SxmicTransactionDatabase.getInstance(app).jobDao().watchSongs(id, all, limit)) }
                },
                plays = SxmicPlayDetailReads(
                    services = { id ->
                        flow { emitAll(SxmicTransactionDatabase.getInstance(app).playDao().watchServices(id)) }
                    },
                    link = { id ->
                        flow { emitAll(SxmicTransactionDatabase.getInstance(app).playDao().watchLink(id)) }
                    },
                    songs = { id, limit ->
                        flow { emitAll(SxmicTransactionDatabase.getInstance(app).playDao().watchSongs(id, limit)) }
                    },
                ),
            ) as T
        }
    }

    internal companion object {
        const val PAGE = 10

        /** Songs of a job shown at a time. */
        const val SONG_PAGE = 100
        private const val MAX_PROBLEMS = 500

        /** A rotation keeps the list. */
        private const val KEPT_MS = 5_000L
    }
}
