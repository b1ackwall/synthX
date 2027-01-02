package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.sxmic.SxmicAcceptedBy
import com.v1per.synthx.data.sxmic.SxmicRequest
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import java.io.IOException

/** No record is kept. */
internal object NoTransactionLog : SxmicTransactionLog {
    override fun accepted(request: SxmicRequest, by: SxmicAcceptedBy) = Unit

    override fun declined(requestId: String) = Unit
}

/** The transactions in memory, with the same order as the real queries. */
internal class FakeTransactionDao : SxmicTransactionDao {
    val rows = MutableStateFlow<List<SxmicTransactionEntity>>(emptyList())

    /** Every call fails, like a full or damaged storage. */
    var failing = false

    fun row(id: String): SxmicTransactionEntity? = rows.value.firstOrNull { it.id == id }

    override suspend fun insert(row: SxmicTransactionEntity) {
        check()
        if (row(row.id) == null) rows.value += row
    }

    override suspend fun update(row: SxmicTransactionEntity) {
        check()
        rows.value = rows.value.map { if (it.id == row.id) row else it }
    }

    override suspend fun read(id: String): SxmicTransactionEntity? {
        check()
        return row(id)
    }

    override suspend fun inState(state: String): List<SxmicTransactionEntity> {
        check()
        return rows.value.filter { it.state == state }
    }

    override suspend fun unsettled(computerId: String, limit: Int): List<SxmicTransactionEntity> {
        check()
        return rows.value.filter { it.computerId == computerId && !it.current.isOver }
            .sortedByDescending { it.askedAt }.take(limit)
    }

    override fun newest(computerId: String, limit: Int): Flow<List<SxmicTransactionEntity>> = rows.map { all ->
        all.filter { it.computerId == computerId }
            .sortedWith(
                compareByDescending<SxmicTransactionEntity> {
                    it.current.isOpen
                }.thenByDescending { it.askedAt },
            )
            .take(limit)
    }

    private fun check() {
        if (failing) throw IOException("full")
    }
}

/** The songs and timelines in memory. */
internal class FakeJobTransactionDao : SxmicJobTransactionDao {
    val songs = MutableStateFlow<Map<Pair<String, String>, SxmicJobSongEntity>>(emptyMap())
    val lines = MutableStateFlow<Map<String, List<SxmicJobEventEntity>>>(emptyMap())
    var failing = false

    /** How many song writes there were, however many songs each held. */
    var writes = 0

    fun song(songId: String, id: String = SxmicSyncFixtures.REQUEST_ID): SxmicJobSongEntity? = songs.value[id to songId]

    override suspend fun putSongs(songs: List<SxmicJobSongEntity>) {
        check()
        writes++
        this.songs.value += songs.associateBy { it.transactionId to it.songId }
    }

    override suspend fun songsOf(id: String, songIds: List<String>): List<SxmicJobSongEntity> {
        check()
        return songIds.mapNotNull { song(it, id) }
    }

    override suspend fun allOnPhone(id: String) {
        songs.value = songs.value.mapValues { (key, song) ->
            if (key.first == id && song.step == "received") song.copy(step = "on_phone") else song
        }
    }

    override suspend fun skipped(id: String, missing: Boolean): Int = songs.value.values.count {
        it.transactionId == id && it.step == "skipped" && (it.reason == "missing") == missing
    }

    override suspend fun skippedBytes(id: String): Long =
        songs.value.values.filter { it.transactionId == id && it.step == "skipped" }.sumOf { it.size ?: 0 }

    override suspend fun events(id: String): List<SxmicJobEventEntity> {
        check()
        return lines.value[id].orEmpty()
    }

    override suspend fun clearEvents(id: String) {
        lines.value -= id
    }

    override suspend fun addEvents(events: List<SxmicJobEventEntity>) {
        for (event in events) lines.value += event.transactionId to lines.value[event.transactionId].orEmpty() + event
    }

    override fun watchEvents(id: String): Flow<List<SxmicJobEventEntity>> = lines.map { it[id].orEmpty() }

    override fun watchSongs(id: String, all: Boolean, limit: Int): Flow<List<SxmicJobSongEntity>> = songs.map { rows ->
        rows.values.filter { it.transactionId == id && (all || it.step == "failed" || it.step == "skipped") }
            .sortedBy { it.title }.take(limit)
    }

    private fun check() {
        if (failing) throw IOException("full")
    }
}

/** The results per song of deliveries and undos in memory. */
internal class FakePlayTransactionDao : SxmicPlayTransactionDao {
    val songs = MutableStateFlow<List<SxmicPlaySongEntity>>(emptyList())
    val links = MutableStateFlow<Map<String, Long>>(emptyMap())

    override suspend fun putSongs(songs: List<SxmicPlaySongEntity>) {
        this.songs.value += songs
    }

    override fun watchServices(id: String): Flow<List<SxmicServicePlays>> = songs.map { all ->
        all.filter { it.transactionId == id }.groupBy { it.service }.map { (service, rows) ->
            SxmicServicePlays(service, rows.sumOf { it.added }, rows.sumOf { it.present }, rows.sumOf { it.removed })
        }
    }

    override fun watchSongs(id: String, limit: Int): Flow<List<SxmicPlaySongEntity>> = songs.map { all ->
        val own = all.filter { it.transactionId == id }.sortedBy { it.title }
        val shown = own.map { it.songId }.distinct().take(limit)
        own.filter { it.songId in shown }
    }

    override fun watchLink(id: String): Flow<Long?> = links.map { it[id] }
}
