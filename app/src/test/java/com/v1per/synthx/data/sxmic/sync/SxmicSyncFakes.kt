package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.db.SxmicSongDetails
import com.v1per.synthx.data.sxmic.AckAnswer
import com.v1per.synthx.data.sxmic.CoverAnswer
import com.v1per.synthx.data.sxmic.DeliveryCountWire
import com.v1per.synthx.data.sxmic.LibraryChangeWire
import com.v1per.synthx.data.sxmic.LibraryFingerprintWire
import com.v1per.synthx.data.sxmic.MetadataChunkAnswer
import com.v1per.synthx.data.sxmic.MetadataChunkWire
import com.v1per.synthx.data.sxmic.SxmicMetadataLimits
import com.v1per.synthx.data.sxmic.SxmicMetadataSummary
import com.v1per.synthx.data.sxmic.ReconcileCompleteAnswer
import com.v1per.synthx.data.sxmic.SxmicCallControl
import com.v1per.synthx.data.sxmic.SxmicComputer
import com.v1per.synthx.data.sxmic.SxmicComputerStore
import com.v1per.synthx.data.sxmic.SxmicEndpoint
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicHistoryReceipt
import com.v1per.synthx.data.sxmic.SxmicJob
import com.v1per.synthx.data.sxmic.SxmicNextAction
import com.v1per.synthx.data.sxmic.SxmicOutcome
import com.v1per.synthx.data.sxmic.SxmicPairing
import com.v1per.synthx.data.sxmic.SxmicPairingResult
import com.v1per.synthx.data.sxmic.SxmicSavedComputers
import com.v1per.synthx.data.sxmic.sxmicComputerId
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
import java.io.IOException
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

    /** A second computer: another certificate, address and device ID. */
    val LAPTOP = SxmicPairing(
        "d_LaptopLapt0",
        "Test phone",
        ByteArray(32) { (it + 100).toByte() },
        SxmicEndpoint("192.168.50.21", 8713),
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
        job = action?.let { SxmicRequestJob(JOB_ID, "uploading", it, false) },
        metadataLimits = if (kind == SxmicRequestKind.METADATA) SxmicMetadataLimits.DEFAULT else null,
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

/** A phone without stored art. */
internal val NO_ART = SxmicArtStamps { emptyMap() }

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
    var onMetadataChunk: (Int, MetadataChunkWire) -> SxmicOutcome<MetadataChunkAnswer> = { _, _ ->
        SxmicOutcome.Ok(MetadataChunkAnswer())
    }
    var onMetadataComplete: (Int) -> SxmicOutcome<SxmicMetadataSummary> = {
        SxmicOutcome.Ok(SxmicMetadataSummary(it, 0, 0, 0))
    }
    var onCover: (String, ByteArray) -> SxmicOutcome<CoverAnswer> = { _, _ -> SxmicOutcome.Ok(CoverAnswer()) }

    /** The deliveries each completion listed. */
    val completedDeliveries = mutableListOf<List<DeliveryCountWire>>()
    var onHistoryChunk: (Int) -> SxmicOutcome<ByteArray> = { SxmicOutcome.Failed(SxmicFailure.MalformedResponse) }
    var onHistoryReceipt: (Int, Int) -> SxmicOutcome<SxmicHistoryReceipt> = { added, present ->
        SxmicOutcome.Ok(SxmicHistoryReceipt(added, present))
    }
    var onUndoReceipt: (Int) -> SxmicOutcome<Int> = { SxmicOutcome.Ok(it) }
    val jobs = ArrayDeque<SxmicOutcome<SxmicJob>>()
    var onUpload: (SxmicUploadSong) -> SxmicOutcome<SxmicUploadState> = { SxmicOutcome.Ok(SxmicUploadState.RECEIVED) }

    /** Runs inside every upload before it answers: a song that takes long to send. */
    var whileUploading: suspend () -> Unit = {}

    /** Runs inside every accept before it answers. */
    var whileAccepting: suspend () -> Unit = {}

    /** Runs inside every pause report before it answers. */
    var whilePausing: suspend () -> Unit = {}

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

    override suspend fun accept(requestId: String) = record("accept $requestId") {
        whileAccepting()
        onAccept(requestId)
    }

    override suspend fun decline(requestId: String) = record("decline $requestId") {
        SxmicOutcome.Ok(SxmicSyncFixtures.request(state = SxmicRequestState.CANCELLED, reason = "declined"))
    }

    override suspend fun pause(requestId: String, reason: SxmicPauseReason) =
        record("pause $requestId ${reason.wire}") {
            whilePausing()
            onPause(reason)
        }

    override suspend fun resume(requestId: String) = record("resume $requestId") { onResume() }

    override suspend fun report(requestId: String, problem: SxmicProblem) =
        record("report $requestId ${problem.wire}") { onReport(problem) }

    override suspend fun metadataChunk(requestId: String, index: Int, chunk: MetadataChunkWire) =
        record("metadata chunk $index") { onMetadataChunk(index, chunk) }

    /** The fingerprint each completion carried, and the change each receipt and acknowledgement carried. */
    val completedFingerprints = mutableListOf<LibraryFingerprintWire?>()
    val changes = mutableListOf<LibraryChangeWire?>()

    /** Each answered library check: its request and the fingerprint. */
    val checks = mutableListOf<Pair<String, LibraryFingerprintWire>>()

    override suspend fun metadataComplete(
        requestId: String,
        entries: Int,
        deliveries: List<DeliveryCountWire>,
        fingerprint: LibraryFingerprintWire?,
    ) = record("metadata complete $entries") {
        completedDeliveries += deliveries
        completedFingerprints += fingerprint
        onMetadataComplete(entries)
    }

    override suspend fun libraryCheck(requestId: String, fingerprint: LibraryFingerprintWire): SxmicOutcome<Unit> =
        record("library check $requestId") {
            checks += requestId to fingerprint
            SxmicOutcome.Ok(Unit)
        }

    override suspend fun historyChunk(requestId: String, index: Int, maxBytes: Int) =
        record("history chunk $index") { onHistoryChunk(index) }

    override suspend fun historyReceipt(
        requestId: String,
        deliveryId: String,
        added: Int,
        present: Int,
        change: LibraryChangeWire?,
    ) = record("history receipt $added $present") {
        changes += change
        onHistoryReceipt(added, present)
    }

    override suspend fun historyUndoReceipt(
        requestId: String,
        deliveryId: String,
        deleted: Int,
        change: LibraryChangeWire?,
    ) = record("history undo receipt $deleted") {
        changes += change
        onUndoReceipt(deleted)
    }

    override suspend fun cover(requestId: String, coverId: String, jpeg: ByteArray) =
        record("cover ${coverId.take(SxmicSyncFixtures.COVER_ID_SHOWN)}") { onCover(coverId, jpeg) }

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
        whileUploading()
        return onUpload(song)
    }

    override suspend fun completeSong(jobId: String, songId: String, sha256Hex: String) =
        record("done ${songId.take(8)}") { onCompleteSong(songId, sha256Hex) }

    override suspend fun skipSong(jobId: String, songId: String, reason: SxmicSkipReason) =
        record("skip ${songId.take(8)} ${reason.wire}") { onSkip(songId, reason) }

    override suspend fun pullVectors(jobId: String, max: Int) = record("pull $max") {
        pulls.removeFirstOrNull() ?: SxmicOutcome.Ok(null)
    }

    override suspend fun ack(jobId: String, checksumHex: String, stored: List<String>, change: LibraryChangeWire?) =
        record("ack ${stored.size}") {
            changes += change
            onAck(checksumHex, stored)
        }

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

/** synthX's database and the content provider in memory; [info] is keyed by file URI. */
internal class FakeMetadataSource(
    var details: SxmicSongDetails,
    val info: Map<String, SxmicFileInfo> = emptyMap(),
    var closedForRestore: Boolean = false,
) : SxmicMetadataSource {
    var reads = 0
    val asked = mutableListOf<String>()

    override suspend fun read(): SxmicSongDetails {
        check(!closedForRestore) { "The database is closed for a restore" }
        reads++
        return details
    }

    override fun info(fileUri: String): SxmicFileInfo? {
        asked += fileUri
        return info[fileUri]
    }
}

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
