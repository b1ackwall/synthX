package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.sxmic.SxmicComputer
import com.v1per.synthx.data.sxmic.SxmicComputerStore
import com.v1per.synthx.data.sxmic.SxmicEndpoint
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.ProviderException

/** The saved computers as last read or changed. Holds device keys: never put it in UI state. */
data class SxmicComputerList(
    val computers: List<SxmicComputer> = emptyList(),
    /** Records that can never be read again and need pairing again. */
    val damaged: Int = 0,
    /** Records that could not be read this time. */
    val locked: Int = 0,
) {
    /** The last used first; computers never used keep their order after them. */
    val byLastUse: List<SxmicComputer> get() = computers.sortedByDescending { it.lastUsedMillis ?: Long.MIN_VALUE }

    fun byId(id: String?): SxmicComputer? = computers.firstOrNull { it.id == id }

    fun byDevice(deviceId: String?): SxmicComputer? = computers.firstOrNull { it.pairing.deviceId == deviceId }
}

/** The saved computers of the process: [store] with its contents in memory, one change at a time. */
class SxmicComputers(
    private val store: SxmicComputerStore,
    private val io: CoroutineDispatcher,
    private val clock: () -> Long,
) {
    private val _list = MutableStateFlow(SxmicComputerList())
    val list: StateFlow<SxmicComputerList> = _list.asStateFlow()
    private val mutex = Mutex()
    private var loaded = false

    /** Reads the records once per process, and again while some could not be read. */
    suspend fun load(): SxmicComputerList = mutex.withLock {
        if (!loaded || _list.value.locked > 0) {
            val saved = withContext(io) { store.load() }
            _list.value = SxmicComputerList(saved.computers, saved.damaged, saved.locked)
            loaded = true
        }
        _list.value
    }

    /**
     * Saves a computer that was just paired as the last used one, in place of [replacing] (its record goes once the
     * new one is written). Null when it could not be written; then nothing has changed.
     */
    suspend fun add(computer: SxmicComputer, replacing: String?): SxmicComputer? = mutex.withLock {
        val added = computer.with(lastUsedMillis = clock())
        val known = _list.value.byId(added.id) != null
        val written = write {
            store.save(added)
            true
        }
        if (!written) return null
        // The certificate of another saved computer replaces only that computer's record.
        val gone = replacing.takeIf { it != added.id && !known }
        gone?.let { withContext(io) { store.remove(it) } }
        _list.update { list ->
            SxmicComputerList(list.computers.filter { it.id != added.id && it.id != gone } + added, 0, list.locked)
        }
        added
    }

    suspend fun remove(id: String) = mutex.withLock {
        withContext(io) { store.remove(id) }
        _list.update { list -> list.copy(computers = list.computers.filter { it.id != id }) }
    }

    suspend fun move(id: String, endpoint: SxmicEndpoint): SxmicComputer? = mutex.withLock {
        if (!write { store.updateEndpoint(id, endpoint) }) return null
        change(id) { it.with(pairing = it.pairing.withEndpoint(endpoint)) }
    }

    suspend fun allowMetadataAlways(id: String): SxmicComputer? = mutex.withLock {
        if (!write { store.allowMetadataAlways(id) }) return null
        change(id) { it.with(pairing = it.pairing.withMetadataAlwaysAllowed()) }
    }

    /**
     * An authenticated call to [id] succeeded, and it sent [name] (or none). Written when that changes the name or the
     * order, and otherwise about once a minute: every heartbeat passes here.
     */
    suspend fun noteConnected(id: String, name: String?): Unit = mutex.withLock {
        val list = _list.value
        val computer = list.byId(id) ?: return
        val now = clock()
        val last = computer.lastUsedMillis
        val fresh = last != null && now - last in 0 until NOTE_EVERY_MS && list.byLastUse.first().id == id
        if (fresh && computer.name == name) return
        // Kept in memory even when it cannot be written: the page shows it, and the next heartbeat writes again.
        write { store.noteConnected(id, name, now) }
        change(id) { it.with(name = name, lastUsedMillis = now) }
    }

    private fun change(id: String, edit: (SxmicComputer) -> SxmicComputer): SxmicComputer? {
        _list.update { list -> list.copy(computers = list.computers.map { if (it.id == id) edit(it) else it }) }
        return _list.value.byId(id)
    }

    private suspend fun write(block: () -> Boolean): Boolean = withContext(io) {
        try {
            block()
        } catch (_: IOException) {
            false
        } catch (_: GeneralSecurityException) {
            false
        } catch (_: ProviderException) {
            false
        }
    }

    private companion object {
        const val NOTE_EVERY_MS = 60_000L
    }
}
