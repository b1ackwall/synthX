package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.sxmic.SxmicComputer
import com.v1per.synthx.data.sxmic.SxmicDiscovery
import com.v1per.synthx.data.sxmic.SxmicEndpoint
import com.v1per.synthx.data.sxmic.SxmicFoundComputer
import com.v1per.synthx.data.sxmic.SxmicPairing
import com.v1per.synthx.data.sxmic.shortId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

/** The network as a search sees it. */
internal class FakeDiscovery : SxmicDiscovery {
    private val computers = MutableStateFlow<List<SxmicFoundComputer>>(emptyList())

    /** How many searches were started, and how many run now. */
    var searches = 0
    var running = 0

    override fun found(): Flow<List<SxmicFoundComputer>> = flow {
        searches++
        running++
        try {
            emitAll(computers)
        } finally {
            running--
        }
    }

    /** The only announcements from now on: each computer's short ID and its addresses. */
    fun announce(vararg found: Pair<SxmicPairing, List<SxmicEndpoint>>) {
        computers.value = found.map { (pairing, endpoints) ->
            SxmicFoundComputer(SxmicComputer(pairing).shortId, endpoints)
        }
    }
}
