package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.db.SongFileRow
import com.v1per.synthx.data.sxmic.AckAnswer
import com.v1per.synthx.data.sxmic.ManifestChunkAnswer
import com.v1per.synthx.data.sxmic.ManifestChunkWire
import com.v1per.synthx.data.sxmic.SongsChunkAnswer
import com.v1per.synthx.data.sxmic.SongsChunkWire
import com.v1per.synthx.data.sxmic.SongsCoverAnswer
import com.v1per.synthx.data.sxmic.SxmicSongsSummary
import com.v1per.synthx.data.sxmic.ReconcileCompleteAnswer
import com.v1per.synthx.data.sxmic.SxmicCallControl
import com.v1per.synthx.data.sxmic.SxmicEndpoint
import com.v1per.synthx.data.sxmic.SxmicJob
import com.v1per.synthx.data.sxmic.SxmicLibrarySummary
import com.v1per.synthx.data.sxmic.SxmicNextAction
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicPairing
import com.v1per.synthx.data.sxmic.SxmicPairingResult
import com.v1per.synthx.data.sxmic.SxmicPairingStore
import com.v1per.synthx.data.sxmic.SxmicPauseReason
import com.v1per.synthx.data.sxmic.SxmicPing
import com.v1per.synthx.data.sxmic.SxmicProblem
import com.v1per.synthx.data.sxmic.SxmicRequest
import com.v1per.synthx.data.sxmic.SxmicRequestJob
import com.v1per.synthx.data.sxmic.SxmicRequestKind
import com.v1per.synthx.data.sxmic.SxmicRequestState
import com.v1per.synthx.data.sxmic.SxmicService
import com.v1per.synthx.data.sxmic.SxmicSkipReason
import com.v1per.synthx.data.sxmic.SxmicSyncApi
import com.v1per.synthx.data.sxmic.SxmicTransferMode
import com.v1per.synthx.data.sxmic.SxmicUploadBody
import com.v1per.synthx.data.sxmic.SxmicUploadSong
import com.v1per.synthx.data.sxmic.SxmicUploadState
import com.v1per.synthx.data.sxmic.SxmicVectorBatch
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream

/** Test doubles shared by the sync tests: a scripted PC, in-memory stores and files. */
internal object SxmicSyncFixtures {
    const val DEVICE_ID = "d_6yuQMIee0j9E"
    const val REQUEST_ID = "r_Tz5bK0wq9EfA"
    const val JOB_ID = "j_Hc8wT1yRe5Ua"

    /** How much of a cover ID [FakeSyncApi] records in a call: enough to tell covers apart. */
    const val COVER_ID_SHOWN = 8
    val FINGERPRINT = ByteArray(32) { it.toByte() }
    val PAIRING = SxmicPairing(
        DEVICE_ID,
        "Test phone",
        FINGERPRINT,
        SxmicEndpoint("192.168.50.20", 8713),
        10,
        "FH80gxmOjqV-XKYIOMt3DefZUd_ZveZzRFcxfZhEhNk",
    )
    val RESULT = SxmicPairingResult(
        DEVICE_ID,
        "FH80gxmOjqV-XKYIOMt3DefZUd_ZveZzRFcxfZhEhNk",
        FINGERPRINT,
        SxmicEndpoint("192.168.50.20", 8713),
        10,
    )

    fun request(
        kind: SxmicRequestKind = SxmicRequestKind.TRANSFER,
        state: SxmicRequestState = SxmicRequestState.PENDING,
        reason: String? = null,
        action: String? = null,
        id: String = REQUEST_ID,
    ) = SxmicRequest(
        id = id,
        kind = kind,
        state = state,
        reason = reason,
        mode = if (kind == SxmicRequestKind.TRANSFER) SxmicTransferMode.DOWNLOAD else null,
        songs = 2,
        bytes = 431_073,
        vectors = 3,
        chunkEntries = 100,
        maxEntries = 100_000,
        job = action?.let { SxmicRequestJob(JOB_ID, "uploading", it, false) },
    )

    fun job(
        next: SxmicNextAction,
        state: SxmicRequestState = SxmicRequestState.IN_PROGRESS,
        mode: String? = "download",
        mayDisconnect: Boolean = false,
        available: Long = 0,
        phase: String = "uploading",
    ) = SxmicJob(
        id = JOB_ID,
        requestId = REQUEST_ID,
        mode = mode,
        state = state,
        reason = null,
        phase = phase,
        queuePosition = null,
        uploadSongs = 2,
        uploadBytes = 431_073,
        uploadDoneSongs = 0,
        uploadDoneBytes = 0,
        computeSongs = 2,
        computeDone = 0,
        computeFailed = 0,
        deliverVectors = 3,
        deliverAvailable = available,
        deliverAcked = 0,
        mayDisconnect = mayDisconnect,
        outcome = null,
        reconcileRound = 1,
        next = next,
    )

    /** The song-ID test pattern of test-vectors.json. */
    fun pattern(seed: Int, size: Int): ByteArray =
        ByteArray(size) { ((seed + 31 * it + 7 * (it shr 8)) and 0xFF).toByte() }
}

/** A PC that answers every call from a script; unscripted calls succeed. Records each call as "name args". */
internal class FakeSyncApi : SxmicSyncApi {
    val calls = mutableListOf<String>()
    val uploaded = mutableMapOf<String, ByteArray>()
    var onRequest: (String) -> SxmicOutcome<SxmicRequest> = {
        SxmicOutcome.Ok(SxmicSyncFixtures.request(state = SxmicRequestState.DONE))
    }
    var onPickup: (String) -> SxmicOutcome<SxmicRequest> = {
        SxmicOutcome.Ok(SxmicSyncFixtures.request(state = SxmicRequestState.PICKED_UP))
    }
    var onAccept: (String) -> SxmicOutcome<SxmicRequest> = {
        SxmicOutcome.Ok(SxmicSyncFixtures.request(state = SxmicRequestState.IN_PROGRESS, action = "upload"))
    }
    var onPause: (SxmicPauseReason) -> SxmicOutcome<SxmicRequest> = {
        SxmicOutcome.Ok(SxmicSyncFixtures.request(state = SxmicRequestState.PAUSED, reason = it.wire))
    }
    var onResume: () -> SxmicOutcome<SxmicRequest> = {
        SxmicOutcome.Ok(SxmicSyncFixtures.request(state = SxmicRequestState.IN_PROGRESS, action = "upload"))
    }
    var onReport: (SxmicProblem) -> SxmicOutcome<SxmicRequest> = {
        SxmicOutcome.Ok(SxmicSyncFixtures.request(state = SxmicRequestState.FAILED, reason = it.wire))
    }
    var onChunk: (Int, ManifestChunkWire) -> SxmicOutcome<ManifestChunkAnswer> = { _, _ ->
        SxmicOutcome.Ok(ManifestChunkAnswer())
    }
    var onComplete: () -> SxmicOutcome<SxmicLibrarySummary> = {
        SxmicOutcome.Ok(SxmicLibrarySummary(entries = 0, onPhone = 0, pcReady = 0, needsCompute = 0, cannotEmbed = 0))
    }
    var onSongsChunk: (Int, SongsChunkWire) -> SxmicOutcome<SongsChunkAnswer> = { _, _ ->
        SxmicOutcome.Ok(SongsChunkAnswer())
    }
    var onSongsComplete: (Int) -> SxmicOutcome<SxmicSongsSummary> = { SxmicOutcome.Ok(SxmicSongsSummary(it, 0)) }
    var onSongsCover: (String, ByteArray) -> SxmicOutcome<SongsCoverAnswer> = { _, _ ->
        SxmicOutcome.Ok(SongsCoverAnswer())
    }
    val jobs = ArrayDeque<SxmicOutcome<SxmicJob>>()
    var onUpload: (SxmicUploadSong) -> SxmicOutcome<SxmicUploadState> = { SxmicOutcome.Ok(SxmicUploadState.RECEIVED) }

    /** True: the body is written in full before [onUpload] answers (a PC that reads the whole song). */
    var readBody = true
    var onCompleteSong: (String, String) -> SxmicOutcome<Unit> = { _, _ -> SxmicOutcome.Ok(Unit) }
    var onSkip: (String, SxmicSkipReason) -> SxmicOutcome<Unit> = { _, _ -> SxmicOutcome.Ok(Unit) }
    val pulls = ArrayDeque<SxmicOutcome<ByteArray?>>()
    var onAck: (String, List<String>) -> SxmicOutcome<AckAnswer> = { _, ids -> SxmicOutcome.Ok(AckAnswer(ids.size)) }
    var onReconcileChunk: (Int, List<String>) -> SxmicOutcome<Unit> = { _, _ -> SxmicOutcome.Ok(Unit) }
    var onReconcileComplete: (Int) -> SxmicOutcome<ReconcileCompleteAnswer> = {
        SxmicOutcome.Ok(ReconcileCompleteAnswer(complete = true))
    }

    override suspend fun request(requestId: String) = record("request $requestId") { onRequest(requestId) }

    override suspend fun pickup(requestId: String) = record("pickup $requestId") { onPickup(requestId) }

    override suspend fun accept(requestId: String) = record("accept $requestId") { onAccept(requestId) }

    override suspend fun decline(requestId: String) = record("decline $requestId") {
        SxmicOutcome.Ok(SxmicSyncFixtures.request(state = SxmicRequestState.CANCELLED, reason = "declined"))
    }

    override suspend fun pause(requestId: String, reason: SxmicPauseReason) =
        record("pause $requestId ${reason.wire}") { onPause(reason) }

    override suspend fun resume(requestId: String) = record("resume $requestId") { onResume() }

    override suspend fun report(requestId: String, problem: SxmicProblem) =
        record("report $requestId ${problem.wire}") { onReport(problem) }

    override suspend fun manifestChunk(requestId: String, index: Int, chunk: ManifestChunkWire) =
        record("chunk $index") { onChunk(index, chunk) }

    override suspend fun manifestComplete(requestId: String) = record("complete") { onComplete() }

    override suspend fun songsChunk(requestId: String, index: Int, chunk: SongsChunkWire) =
        record("songs chunk $index") { onSongsChunk(index, chunk) }

    override suspend fun songsComplete(requestId: String, entries: Int) =
        record("songs complete $entries") { onSongsComplete(entries) }

    override suspend fun songsCover(requestId: String, coverId: String, jpeg: ByteArray) =
        record("songs cover ${coverId.take(SxmicSyncFixtures.COVER_ID_SHOWN)}") { onSongsCover(coverId, jpeg) }

    override suspend fun job(jobId: String) = record("job") {
        jobs.removeFirstOrNull() ?: SxmicOutcome.Ok(SxmicSyncFixtures.job(SxmicNextAction.Done))
    }

    override suspend fun upload(
        jobId: String,
        song: SxmicUploadSong,
        body: SxmicUploadBody,
    ): SxmicOutcome<SxmicUploadState> {
        calls += "upload ${song.id.take(8)}"
        if (readBody) {
            val out = ByteArrayOutputStream()
            body.writeTo(out, SxmicCallControl())
            uploaded[song.id] = out.toByteArray()
        }
        return onUpload(song)
    }

    override suspend fun completeSong(jobId: String, songId: String, sha256Hex: String) =
        record("done ${songId.take(8)}") { onCompleteSong(songId, sha256Hex) }

    override suspend fun skipSong(jobId: String, songId: String, reason: SxmicSkipReason) =
        record("skip ${songId.take(8)} ${reason.wire}") { onSkip(songId, reason) }

    override suspend fun pullVectors(jobId: String, max: Int) = record("pull $max") {
        pulls.removeFirstOrNull() ?: SxmicOutcome.Ok(null)
    }

    override suspend fun ack(jobId: String, checksumHex: String, stored: List<String>) =
        record("ack ${stored.size}") { onAck(checksumHex, stored) }

    override suspend fun reconcileChunk(jobId: String, index: Int, round: Int, totalChunks: Int, held: List<String>) =
        record("held $round $index/$totalChunks ${held.size}") { onReconcileChunk(index, held) }

    override suspend fun reconcileComplete(jobId: String, round: Int) =
        record("reconciled $round") { onReconcileComplete(round) }

    private inline fun <T> record(call: String, answer: () -> T): T {
        calls += call
        return answer()
    }
}

/** The vector database in memory. */
internal class FakeVectorStore : SxmicVectorStore {
    val rows = sortedMapOf<String, Pair<String, ByteArray>>()
    var batches = 0
    var failWith: Exception? = null

    override suspend fun store(batch: SxmicVectorBatch) {
        failWith?.let { throw it }
        batches++
        batch.ids.forEachIndexed { index, id -> rows[id] = batch.version to batch.rows[index] }
    }

    override suspend fun heldIds(version: String) = rows.filterValues { it.first == version }.keys.toList()

    override suspend fun versions() = rows.mapValues { it.value.first }

    override suspend fun versionOf(songId: String) = rows[songId]?.first

    override suspend fun count() = rows.size
}

/** Song files in memory, keyed by a fake URI; the lock is recorded. */
internal class FakeSongFiles : SxmicSongFiles {
    val files = mutableMapOf<String, ByteArray>()
    val uris = mutableMapOf<String, String>()
    val sizes = mutableMapOf<String, Long>()
    val held = mutableListOf<String>()
    var unreadable = mutableSetOf<String>()
    var lookupThrows = false

    fun add(id: String, bytes: ByteArray) {
        val uri = "content://test/$id"
        uris[id] = uri
        files[uri] = bytes
    }

    override suspend fun <T> withSongHold(songId: String, block: suspend () -> T): T {
        held += songId
        return block()
    }

    override suspend fun lookup(songId: String): String? {
        check(!lookupThrows) { "The database is closed for a restore" }
        return uris[songId]
    }

    override fun size(fileUri: String): Long? = sizes[fileUri] ?: files[fileUri]?.size?.toLong()

    override fun open(fileUri: String): InputStream? =
        if (fileUri in unreadable) null else files[fileUri]?.let(::ByteArrayInputStream)
}

internal class FakeLibraryFiles(
    val rows: List<SongFileRow>,
    val info: Map<String, SxmicFileInfo>,
    var closedForRestore: Boolean = false,
) : SxmicLibraryFiles {
    var reads = 0

    override suspend fun songs(): List<SongFileRow> {
        check(!closedForRestore) { "The database is closed for a restore" }
        reads++
        return rows
    }

    override fun info(fileUri: String) = info[fileUri]
}

/** The pairing store in memory. */
internal class FakePairingStore(var pairing: SxmicPairing? = null) : SxmicPairingStore {
    var clears = 0
    var updates = 0

    override fun load(): SxmicPairing? = pairing

    override fun save(pairing: SxmicPairing) {
        this.pairing = pairing
    }

    override fun clear() {
        clears++
        pairing = null
    }

    override fun updateEndpoint(deviceId: String, endpoint: SxmicEndpoint): Boolean {
        val current = pairing?.takeIf { it.deviceId == deviceId } ?: return false
        updates++
        pairing = current.withEndpoint(endpoint)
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
        return pingResult(pairing)
    }
}
