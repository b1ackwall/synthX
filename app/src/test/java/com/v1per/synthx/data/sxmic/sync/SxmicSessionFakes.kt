package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.sxmic.SxmicComputer
import com.v1per.synthx.data.sxmic.SxmicComputerStore
import com.v1per.synthx.data.sxmic.SxmicEndpoint
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicPairing
import com.v1per.synthx.data.sxmic.SxmicPairingResult
import com.v1per.synthx.data.sxmic.SxmicPing
import com.v1per.synthx.data.sxmic.SxmicSavedComputers
import com.v1per.synthx.data.sxmic.SxmicService
import com.v1per.synthx.data.sxmic.sxmicComputerId
import java.io.IOException

/** The saved computers in memory. [pairing] stands for a store with one computer. */
internal class FakeComputerStore(vararg computers: SxmicComputer) : SxmicComputerStore {
    val saved = linkedMapOf<String, SxmicComputer>().apply { computers.forEach { put(it.id, it) } }
    val removed = mutableListOf<String>()
    var moves = 0
    var notes = 0
    var damaged = 0
    var locked = 0
    var failing = false
    var pairing: SxmicPairing?
        get() = saved.values.firstOrNull()?.pairing
        set(value) {
            saved.clear()
            value?.let { saved[it.computerId] = SxmicComputer(it) }
        }

    override fun load() = SxmicSavedComputers(saved.values.toList(), damaged, locked)

    override fun save(computer: SxmicComputer) {
        if (failing) throw IOException("full")
        saved[computer.id] = computer
        damaged = 0
    }

    override fun updateEndpoint(id: String, endpoint: SxmicEndpoint) =
        change(id) { it.with(pairing = it.pairing.withEndpoint(endpoint)) }.also { if (it) moves++ }

    override fun allowMetadataAlways(id: String) = change(id) {
        it.with(pairing = it.pairing.withMetadataAlwaysAllowed())
    }

    override fun noteConnected(id: String, name: String?, millis: Long) =
        change(id) { it.with(name = name, lastUsedMillis = millis) }.also { if (it) notes++ }

    override fun remove(id: String) {
        removed += id
        saved.remove(id)
    }

    private fun change(id: String, edit: (SxmicComputer) -> SxmicComputer): Boolean {
        saved[id] = edit(saved[id] ?: return false)
        return true
    }
}

/** A PC for the heartbeat and pairing. */
internal class FakePairingService : SxmicService {
    var pairCalls = 0
    val codes = mutableListOf<String>()
    val endpoints = mutableListOf<SxmicEndpoint>()
    var pairResult: suspend () -> SxmicOutcome<SxmicPairingResult> = { SxmicOutcome.Ok(SxmicSyncFixtures.RESULT) }
    var pings = 0
    val pinged = mutableListOf<SxmicEndpoint>()
    var pingResult: (SxmicPairing) -> SxmicOutcome<SxmicPing> = { SxmicOutcome.Ok(SxmicPing(10)) }

    /** Runs inside every ping before it answers: a held ping on the PC. */
    var hold: suspend () -> Unit = {}

    /** Every endpoint asked who it is, with its pin; by default the asked-for computer answers. */
    val identified = mutableListOf<Pair<SxmicEndpoint, String?>>()
    var identifyResult: suspend (SxmicEndpoint, ByteArray?) -> SxmicOutcome<ByteArray> = { _, pinned ->
        SxmicOutcome.Ok(pinned ?: SxmicSyncFixtures.FINGERPRINT)
    }
    val keyChecks = mutableListOf<SxmicEndpoint>()
    var keyResult: () -> SxmicOutcome<Unit> = { SxmicOutcome.Ok(Unit) }
    val unpaired = mutableListOf<String>()
    var unpairResult: suspend () -> SxmicOutcome<Unit> = { SxmicOutcome.Ok(Unit) }

    override suspend fun identify(endpoint: SxmicEndpoint, pinned: ByteArray?): SxmicOutcome<ByteArray> {
        identified += endpoint to pinned?.let(::sxmicComputerId)
        return identifyResult(endpoint, pinned)
    }

    override suspend fun checkKey(pairing: SxmicPairing): SxmicOutcome<Unit> {
        keyChecks += pairing.endpoint
        return keyResult()
    }

    override suspend fun unpair(pairing: SxmicPairing): SxmicOutcome<Unit> {
        unpaired += pairing.computerId
        return unpairResult()
    }

    override suspend fun pair(
        endpoint: SxmicEndpoint,
        code: String,
        deviceName: String,
        build: String,
    ): SxmicOutcome<SxmicPairingResult> {
        pairCalls++
        codes += code
        endpoints += endpoint
        return pairResult()
    }

    override suspend fun ping(pairing: SxmicPairing): SxmicOutcome<SxmicPing> {
        pings++
        pinged += pairing.endpoint
        hold()
        return pingResult(pairing)
    }
}
