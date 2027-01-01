package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.sxmic.DeliveryCountWire
import com.v1per.synthx.data.sxmic.LibraryFingerprintWire
import com.v1per.synthx.data.sxmic.MetadataChunkWire
import com.v1per.synthx.data.sxmic.SxmicBackoff
import com.v1per.synthx.data.sxmic.SxmicErrorCode
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicMetadataLimits
import com.v1per.synthx.data.sxmic.SxmicMetadataSummary
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicProblem
import com.v1per.synthx.data.sxmic.SxmicRequest
import com.v1per.synthx.data.sxmic.SxmicSyncApi
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** A library information send as the session holds it. Counts only, never a song detail. */
sealed interface SxmicMetadataSendState {
    val requestId: String

    data class Sending(override val requestId: String) : SxmicMetadataSendState

    /** [coversHeld] are the covers named but not sent: the PC had them already. */
    data class Done(
        override val requestId: String,
        val summary: SxmicMetadataSummary,
        val coversSent: Int = 0,
        val coversHeld: Int = 0,
    ) : SxmicMetadataSendState

    /** [reported] is the problem the PC was told about, if any; [failure] the call that failed, if any. */
    data class Failed(override val requestId: String, val failure: SxmicFailure?, val reported: SxmicProblem?) :
        SxmicMetadataSendState

    /** The PC ended the request first (it timed out, or was cancelled there). */
    data class Closed(override val requestId: String) : SxmicMetadataSendState

    /** Android's time limit stopped it; the user starts it again on the PC. */
    data class TimeLimit(override val requestId: String) : SxmicMetadataSendState
}

/** Sends one accepted `metadata` request's library information (faked in the page tests). */
internal fun interface SxmicMetadataRunner {
    suspend fun run(request: SxmicRequest): SxmicMetadataSendState
}

/**
 * Answers an accepted `metadata` request (PROTOCOL.md 7.5 and 10.15), streaming: reads synthX's database and the
 * held vector versions once, cuts the chunks before any file is looked at, then for each chunk looks up its songs'
 * files and stored art (only for the fields the request lists), sends the chunk, and sends the covers no earlier
 * chunk named, but only those the PC says it needs (all of them when it does not say). Then it completes, resending only the chunks the PC names in `metadata_incomplete` and the covers it
 * names in `covers_incomplete`. The completion carries the fingerprint of exactly the library read at the start
 * (7.18). It never starts the whole set again on its own: if it stops, the PC fails the
 * request with `metadata_timeout` and the user asks again there. Transient failures are retried briefly, well inside the PC's 2-minute timeout.
 */
internal class SxmicMetadataSender(
    private val api: SxmicSyncApi,
    private val source: SxmicMetadataSource,
    private val vectors: SxmicVectorStore,
    private val covers: SxmicCoverReader,
    private val art: SxmicArtStamps,
    private val io: CoroutineDispatcher,
    private val backoff: SxmicBackoff = SxmicBackoff(maxAttempts = MAX_ATTEMPTS),
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) : SxmicMetadataRunner {
    override suspend fun run(request: SxmicRequest): SxmicMetadataSendState {
        val id = request.id
        val limits = request.metadataLimits ?: SxmicMetadataLimits.DEFAULT
        var deliveries = emptyList<DeliveryCountWire>()
        var fingerprint: LibraryFingerprintWire? = null
        val plan = try {
            withContext(io) {
                // The stamps are read before any art is, so art changed during the send shows at the next check.
                val stamps = art.stamps()
                val details = source.read()
                val versions = vectors.versions()
                deliveries = SxmicMetadataSnapshot.deliveries(details)
                fingerprint = orNullOnFailure {
                    SxmicLibraryState.of(details, SxmicLibraryRest(stamps, versions)).fingerprint()
                }
                val songs = SxmicMetadataSnapshot.songs(details, versions, limits)
                SxmicMetadataSnapshot.plan(songs, limits)
            }
        } catch (_: IllegalStateException) {
            // The database is closed for a restore, which ends in a restart; the PC's timeout ends this.
            return SxmicMetadataSendState.Failed(id, null, null)
        } ?: return report(id, SxmicProblem.PHONE_ERROR)
        val total = plan.sumOf { it.size }
        val sent = Sent()
        for ((index, part) in plan.withIndex()) {
            val (chunk, newCovers) = withContext(io) { fill(part, plan.size, total, limits, sent) }
            sent.chunks += chunk
            val needed = when (val answer = retrying { api.metadataChunk(id, index, chunk) }) {
                is SxmicOutcome.Ok -> answer.value.neededCovers
                is SxmicOutcome.Failed -> return failed(id, answer.failure)
            }
            for (cover in newCovers) {
                if (needed == null || cover.id in needed) sendCover(id, cover, sent)?.let { return it }
            }
        }
        repeat(MAX_COMPLETIONS) {
            when (val done = retrying { api.metadataComplete(id, total, deliveries, fingerprint) }) {
                is SxmicOutcome.Ok -> return sent.done(id, done.value)
                is SxmicOutcome.Failed -> resendMissing(id, done.failure, sent, limits)?.let { return it }
            }
        }
        return SxmicMetadataSendState.Failed(id, null, null)
    }

    /** What has been sent: each chunk, and each cover's ID with the song whose art it is (to read it again). */
    private class Sent {
        val chunks = ArrayList<MetadataChunkWire>()
        val coverSongs = HashMap<String, String>()
        val covers = HashSet<String>()

        fun done(id: String, summary: SxmicMetadataSummary) =
            SxmicMetadataSendState.Done(id, summary, covers.size, coverSongs.size - covers.size)
    }

    /** One chunk with its songs' files and covers looked up, and the covers no earlier chunk named, in order. */
    private fun fill(
        part: List<SxmicMetadataSong>,
        totalChunks: Int,
        totalEntries: Int,
        limits: SxmicMetadataLimits,
        sent: Sent,
    ): Pair<MetadataChunkWire, List<SxmicCover>> {
        val newCovers = ArrayList<SxmicCover>()
        val withCovers = SxmicMetadataSnapshot.COVER_ID in limits.fields
        val entries = part.map { song ->
            val songId = song.entry.id
            val cover = if (withCovers) covers.read(songId, limits.maxCoverBytes) else null
            if (cover != null && cover.id !in sent.coverSongs) {
                sent.coverSongs[cover.id] = songId
                newCovers += cover
            }
            SxmicMetadataSnapshot.wire(
                SxmicMetadataSnapshot.filled(song, source::info, cover?.id, limits.fields),
                limits.fields,
            )
        }
        return MetadataChunkWire(totalChunks, totalEntries, entries) to newCovers
    }

    /** After a refused completion: sends what the PC names as missing; null to complete again, else the end state. */
    private suspend fun resendMissing(
        id: String,
        failure: SxmicFailure,
        sent: Sent,
        limits: SxmicMetadataLimits,
    ): SxmicMetadataSendState? {
        when ((failure as? SxmicFailure.Server)?.code) {
            SxmicErrorCode.METADATA_INCOMPLETE ->
                for (index in failure.missingChunks.filter { it in sent.chunks.indices }) {
                    send(id, index, sent.chunks[index])?.let { return it }
                }

            SxmicErrorCode.COVERS_INCOMPLETE -> for (coverId in failure.missingCovers) {
                val songId = sent.coverSongs[coverId] ?: continue
                // Read again rather than kept: a changed art file cannot be sent under its old ID.
                val cover = withContext(io) { covers.read(songId, limits.maxCoverBytes) }
                    ?.takeIf { it.id == coverId }
                    ?: return report(id, SxmicProblem.PHONE_ERROR)
                sendCover(id, cover, sent)?.let { return it }
            }

            else -> return failed(id, failure)
        }
        return null
    }

    /** Sends one chunk again; null when it was taken, else the state the send ends in. */
    private suspend fun send(id: String, index: Int, chunk: MetadataChunkWire): SxmicMetadataSendState? =
        when (val answer = retrying { api.metadataChunk(id, index, chunk) }) {
            is SxmicOutcome.Ok -> null
            is SxmicOutcome.Failed -> failed(id, answer.failure)
        }

    /** Sends one cover; null when it was taken, else the state the send ends in. */
    private suspend fun sendCover(id: String, cover: SxmicCover, sent: Sent): SxmicMetadataSendState? =
        when (val answer = retrying { api.cover(id, cover.id, cover.jpeg) }) {
            is SxmicOutcome.Ok -> {
                sent.covers += cover.id
                null
            }

            is SxmicOutcome.Failed -> failed(id, answer.failure)
        }

    private suspend fun report(id: String, problem: SxmicProblem): SxmicMetadataSendState =
        when (val reported = retrying { api.report(id, problem) }) {
            is SxmicOutcome.Ok -> SxmicMetadataSendState.Failed(id, null, problem)
            is SxmicOutcome.Failed -> failed(id, reported.failure)
        }

    private fun failed(id: String, failure: SxmicFailure): SxmicMetadataSendState =
        if (failure is SxmicFailure.Server && failure.code == SxmicErrorCode.REQUEST_CLOSED) {
            SxmicMetadataSendState.Closed(id)
        } else {
            SxmicMetadataSendState.Failed(id, failure, null)
        }

    private suspend fun <T> retrying(call: suspend () -> SxmicOutcome<T>): SxmicOutcome<T> =
        backoff.run(sleep, transient = SxmicBackoff::isNetworkOrServer, call = call)

    companion object {
        /** Attempts per call: waits of about 2, 4, 8 and 16 s, so a chunk is retried for well under 2 minutes. */
        const val MAX_ATTEMPTS = 5

        /** Completion attempts, each after resending the chunks or covers the PC reported missing. */
        const val MAX_COMPLETIONS = 3
    }
}

/** The number of songs a send would hold now, for the prompt; null when the database cannot be read. */
internal suspend fun SxmicMetadataSource.countOrNull(limits: SxmicMetadataLimits): Int? = try {
    SxmicMetadataSnapshot.count(read(), limits)
} catch (_: IllegalStateException) {
    null
}
