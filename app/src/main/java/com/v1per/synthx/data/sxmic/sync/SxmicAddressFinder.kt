package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.sxmic.SxmicComputer
import com.v1per.synthx.data.sxmic.SxmicDiscovery
import com.v1per.synthx.data.sxmic.SxmicEndpoint
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicPermissionCheck
import com.v1per.synthx.data.sxmic.SxmicService
import com.v1per.synthx.data.sxmic.shortId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Finds where saved computers answer now (PROTOCOL.md 4.4). An announcement with a computer's short ID only says where to
 * look: every address is checked with the computer's full pinned certificate, with nothing else sent, before it counts.
 * One that fails the check is passed over in silence.
 */
internal class SxmicAddressFinder(
    private val discovery: SxmicDiscovery,
    private val service: SxmicService,
    private val permission: SxmicPermissionCheck,
) {
    private class Proven(val computer: SxmicComputer, val endpoint: SxmicEndpoint)

    /**
     * Searches for [wanted] until each has been found once, or for [limitMs]. [onProven] gets each computer with the
     * address at which it proved its identity.
     */
    suspend fun search(
        wanted: List<SxmicComputer>,
        limitMs: Long,
        onProven: suspend (SxmicComputer, SxmicEndpoint) -> Unit,
    ) {
        if (wanted.isEmpty() || !permission.granted()) return
        withTimeoutOrNull(limitMs) {
            coroutineScope {
                val answers = Channel<Proven>(Channel.UNLIMITED)
                val looking = launch {
                    look(wanted, answers)
                    answers.close()
                }
                val missing = wanted.mapTo(mutableSetOf()) { it.id }
                while (missing.isNotEmpty()) {
                    val proven = answers.receiveCatching().getOrNull() ?: break
                    if (missing.remove(proven.computer.id)) onProven(proven.computer, proven.endpoint)
                }
                looking.cancel()
            }
        }
    }

    /** Checks every announced address of [wanted] once, all at the same time. */
    private suspend fun look(wanted: List<SxmicComputer>, answers: SendChannel<Proven>): Unit = coroutineScope {
        val checked = mutableSetOf<Pair<String, SxmicEndpoint>>()
        discovery.found().collect { found ->
            for (computer in wanted) {
                found.filter { it.shortId == computer.shortId }.flatMap { it.endpoints }
                    .filter { checked.add(computer.id to it) }
                    .forEach { check(computer, it, answers) }
            }
        }
    }

    private fun CoroutineScope.check(computer: SxmicComputer, endpoint: SxmicEndpoint, answers: SendChannel<Proven>) =
        launch {
            val answer = service.identify(endpoint, computer.pairing.fingerprint)
            if (answer is SxmicOutcome.Ok) answers.send(Proven(computer, endpoint))
        }
}
