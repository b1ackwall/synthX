package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.sxmic.SxmicComputer
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The automatic choice of a computer as the page is entered. Every saved computer is checked at the same time with
 * [isHere]; the most recently used one that answers wins. Once any answers, the more recently used ones still out get
 * [graceMs] more, so the last used is not beaten by a faster one and a missing one is not waited for.
 */
internal class SxmicComputerPicker(
    private val graceMs: Long = GRACE_MS,
    private val isHere: suspend (SxmicComputer) -> Boolean,
) {
    /** One round over [byLastUse] (the last used first); null when none answers. */
    suspend fun pick(byLastUse: List<SxmicComputer>): SxmicComputer? = coroutineScope {
        val answers = Channel<Pair<Int, Boolean>>(Channel.UNLIMITED)
        val checks = launch {
            byLastUse.forEachIndexed { index, computer -> launch { answers.send(index to isHere(computer)) } }
        }
        val out = byLastUse.indices.toMutableSet()
        var best: Int? = null

        suspend fun receive() {
            val (index, here) = answers.receive()
            out -= index
            if (here && index < (best ?: Int.MAX_VALUE)) best = index
        }
        while (best == null && out.isNotEmpty()) receive()
        withTimeoutOrNull(graceMs) {
            while (out.any { it < (best ?: 0) }) receive()
        }
        checks.cancel()
        best?.let(byLastUse::get)
    }

    companion object {
        const val GRACE_MS = 1_000L
    }
}
