package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.db.SongFileRow
import com.v1per.synthx.data.sxmic.ManifestChunkWire
import com.v1per.synthx.data.sxmic.ManifestEntryWire
import com.v1per.synthx.data.sxmic.SxmicBackoff
import com.v1per.synthx.data.sxmic.SxmicErrorCode
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicLibrarySummary
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicProblem
import com.v1per.synthx.data.sxmic.SxmicRequest
import com.v1per.synthx.data.sxmic.SxmicRequestState
import com.v1per.synthx.data.sxmic.SxmicSongId
import com.v1per.synthx.data.sxmic.SxmicSyncApi
import com.v1per.synthx.data.sxmic.SxmicSyncLimits
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * A library check as the page shows it. Counts only, never a song detail: the manifest carries IDs, sizes,
 * extensions and vector versions. Titles, artists and albums leave the phone only in a `songs` request's song
 * information, after the user accepts it (SxmicSongsSnapshot).
 */
sealed interface SxmicLibraryCheckState {
    val requestId: String

    /** Reading the songs table and the files' sizes. */
    data class Preparing(override val requestId: String) : SxmicLibraryCheckState

    data class Sending(override val requestId: String, val sent: Int, val total: Int) : SxmicLibraryCheckState

    data class Done(override val requestId: String, val summary: SxmicLibrarySummary) : SxmicLibraryCheckState

    /** [reported] is the problem the PC was told about, if any; [failure] the call that failed, if any. */
    data class Failed(override val requestId: String, val failure: SxmicFailure?, val reported: SxmicProblem?) :
        SxmicLibraryCheckState

    /** The PC ended the request first (a newer check replaced it, or it expired). */
    data class Closed(override val requestId: String) : SxmicLibraryCheckState
}

/**
 * Building the manifest (PROTOCOL.md 7.5): pure, so it is tested with thousands of synthetic songs. It reads only
 * each song's ID, file size and extension, never its title, artists or album; those are the song information's
 * (PROTOCOL.md 7.15, SxmicSongsSnapshot), sent only for an accepted `songs` request.
 */
internal object SxmicManifest {
    private val EXTENSION = Regex("[a-z0-9]{1,8}")

    /**
     * One entry per offerable song, ascending by ID (so a manifest sent again after a crash is byte-identical):
     * songs whose size the provider cannot give, whose size is 0 or above 2 GiB, or whose name has no usable
     * extension are left out. [versions] gives the vector version the phone holds per ID.
     */
    fun entries(
        rows: List<SongFileRow>,
        info: (String) -> SxmicFileInfo?,
        versions: Map<String, String>,
    ): List<ManifestEntryWire> = rows.asSequence()
        .filter { SxmicSongId.isSongId(it.id) }
        .distinctBy { it.id }
        .mapNotNull { row ->
            val file = info(row.filePath) ?: return@mapNotNull null
            val size = file.size?.takeIf { it in 1..SxmicSyncLimits.MAX_SONG_BYTES } ?: return@mapNotNull null
            val ext = extensionOf(file.displayName) ?: return@mapNotNull null
            ManifestEntryWire(id = row.id, size = size, ext = ext, vector = versions[row.id])
        }
        .sortedBy { it.id }
        .toList()

    /** The lowercase extension of [name] without the dot, or null when it has none of the allowed form. */
    fun extensionOf(name: String?): String? {
        val dot = name?.lastIndexOf('.') ?: return null
        if (dot < 0) return null
        return name.substring(dot + 1).lowercase(Locale.ROOT).takeIf { EXTENSION.matches(it) }
    }

    /** [entries] cut into chunks of at most [chunkEntries] (and never more than 100), with the totals repeated. */
    fun chunks(entries: List<ManifestEntryWire>, chunkEntries: Int): List<ManifestChunkWire> {
        val size = chunkEntries.coerceIn(1, SxmicSyncLimits.MANIFEST_CHUNK_ENTRIES)
        val pieces = entries.chunked(size)
        return pieces.map { ManifestChunkWire(totalChunks = pieces.size, totalEntries = entries.size, entries = it) }
    }
}

/** Runs one library check (faked in the page tests). */
internal fun interface SxmicLibraryRunner {
    suspend fun run(request: SxmicRequest, publish: (SxmicLibraryCheckState) -> Unit): SxmicLibraryCheckState
}

/**
 * Answers a `library` request with no prompt: picks it up, sends the manifest in chunks, completes it and resends
 * any chunk the PC reports missing. An empty library is reported as `phone_library_unavailable`.
 */
internal class SxmicLibraryCheck(
    private val api: SxmicSyncApi,
    private val files: SxmicLibraryFiles,
    private val vectors: SxmicVectorStore,
    private val io: CoroutineDispatcher,
    private val backoff: SxmicBackoff = SxmicBackoff(),
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) : SxmicLibraryRunner {
    override suspend fun run(request: SxmicRequest, publish: (SxmicLibraryCheckState) -> Unit): SxmicLibraryCheckState {
        val id = request.id
        if (request.state == SxmicRequestState.PENDING) {
            when (val picked = retrying { api.pickup(id) }) {
                is SxmicOutcome.Failed -> return failed(id, picked.failure)
                is SxmicOutcome.Ok -> Unit
            }
        }
        publish(SxmicLibraryCheckState.Preparing(id))
        val entries = try {
            withContext(io) {
                SxmicManifest.entries(
                    files.songs(),
                    files::info,
                    vectors.versions(),
                ).take(request.maxEntries.coerceAtLeast(1))
            }
        } catch (_: IllegalStateException) {
            // The database is closed for a restore, which ends in a restart; the PC's manifest timeout ends this.
            return SxmicLibraryCheckState.Failed(id, null, null)
        }
        if (entries.isEmpty()) return report(id, SxmicProblem.PHONE_LIBRARY_UNAVAILABLE)
        val chunks = SxmicManifest.chunks(entries, request.chunkEntries)
        var sent = 0
        for ((index, chunk) in chunks.withIndex()) {
            send(id, index, chunk)?.let { return it }
            sent += chunk.entries.size
            publish(SxmicLibraryCheckState.Sending(id, sent, entries.size))
        }
        repeat(MAX_COMPLETIONS) {
            when (val done = retrying { api.manifestComplete(id) }) {
                is SxmicOutcome.Ok -> return SxmicLibraryCheckState.Done(id, done.value)

                is SxmicOutcome.Failed -> {
                    val failure = done.failure
                    if (failure !is SxmicFailure.Server || failure.code != SxmicErrorCode.MANIFEST_INCOMPLETE) {
                        return failed(id, failure)
                    }
                    for (index in failure.missingChunks.filter { it in chunks.indices }) {
                        send(id, index, chunks[index])?.let { return it }
                    }
                }
            }
        }
        return SxmicLibraryCheckState.Failed(id, null, null)
    }

    /** Sends one chunk; null when it was taken, else the state the check ends in. */
    private suspend fun send(id: String, index: Int, chunk: ManifestChunkWire): SxmicLibraryCheckState? =
        when (val answer = retrying { api.manifestChunk(id, index, chunk) }) {
            is SxmicOutcome.Ok -> null

            is SxmicOutcome.Failed -> {
                val failure = answer.failure
                if (failure is SxmicFailure.Server && failure.code == SxmicErrorCode.CHUNK_CONFLICT) {
                    // The library changed since a manifest sent before a crash: end the request now instead of
                    // leaving the PC waiting for its manifest timeout.
                    report(id, SxmicProblem.PHONE_ERROR)
                } else {
                    failed(id, failure)
                }
            }
        }

    private suspend fun report(id: String, problem: SxmicProblem): SxmicLibraryCheckState =
        when (val reported = retrying { api.report(id, problem) }) {
            is SxmicOutcome.Ok -> SxmicLibraryCheckState.Failed(id, null, problem)
            is SxmicOutcome.Failed -> failed(id, reported.failure)
        }

    private fun failed(id: String, failure: SxmicFailure): SxmicLibraryCheckState =
        if (failure is SxmicFailure.Server && failure.code == SxmicErrorCode.REQUEST_CLOSED) {
            SxmicLibraryCheckState.Closed(id)
        } else {
            SxmicLibraryCheckState.Failed(id, failure, null)
        }

    private suspend fun <T> retrying(call: suspend () -> SxmicOutcome<T>): SxmicOutcome<T> =
        backoff.run(sleep, transient = SxmicBackoff::isNetworkOrServer, call = call)

    private companion object {
        /** Completion attempts, each after resending the chunks the PC reported missing. */
        const val MAX_COMPLETIONS = 3
    }
}
