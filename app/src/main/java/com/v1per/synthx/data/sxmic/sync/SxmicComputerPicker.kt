package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.sxmic.SxmicComputer
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The automatic choice of a computer. Every saved computer is checked at the same time with [isHere]; the most recently
 * used one that answers wins. Once any answers, the more recently used ones still out get [graceMs] more, and the last
 * used one is looked for on the network meanwhile ([search]): it is neither beaten by a faster one nor lost because its
 * address changed, and a missing one is not waited for.
 */
internal class SxmicComputerPicker(
    private val graceMs: Long = GRACE_MS,
    /** Finds a computer at another address than the saved one, or returns null. */
    private val search: suspend (SxmicComputer) -> SxmicComputer? = { null },
    private val isHere: suspend (SxmicComputer) -> Boolean,
) {
    /** The computer at [index] is [here], or one attempt to reach it failed (null). */
    private class Answer(val index: Int, val here: SxmicComputer?)

    /** One round over [byLastUse] (the last used first); null when none answers. */
    suspend fun pick(byLastUse: List<SxmicComputer>): SxmicComputer? = coroutineScope {
        val answers = Channel<Answer>(Channel.UNLIMITED)
        val checks = launch {
            byLastUse.forEachIndexed { index, computer ->
                launch { answers.send(Answer(index, computer.takeIf { isHere(it) })) }
            }
        }
        // One entry per attempt that has not ended.
        val out = byLastUse.indices.toMutableList()
        var best: Answer? = null

        suspend fun receive() {
            val answer = answers.receive()
            out.remove(answer.index)
            if (answer.here != null && answer.index < (best?.index ?: Int.MAX_VALUE)) best = answer
        }
        while (best == null && out.isNotEmpty()) receive()
        val searching = if ((best?.index ?: 0) > 0) {
            out += 0
            launch { answers.send(Answer(0, search(byLastUse.first()))) }
        } else {
            null
        }
        withTimeoutOrNull(graceMs) {
            while (out.any { it < (best?.index ?: 0) }) receive()
        }
        checks.cancel()
        searching?.cancel()
        best?.here
    }

    companion object {
        const val GRACE_MS = 2_000L
    }
}
