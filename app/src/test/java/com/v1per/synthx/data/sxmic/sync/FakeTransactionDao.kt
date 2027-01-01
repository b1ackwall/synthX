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
