package com.v1per.synthx.data.sxmic

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

/** What `PUT .../songs/{id}` said (section 7.9). [UNKNOWN] is any other state a newer PC sends. */
enum class SxmicUploadState { RECEIVED, VERIFIED, NOT_NEEDED, UNKNOWN }

/** A song's bytes, written once to the upload connection. It reports progress to the [SxmicCallControl]. */
internal fun interface SxmicUploadBody {
    fun writeTo(out: OutputStream, control: SxmicCallControl)
}

/** The phone's sync calls after pairing (PROTOCOL.md 7.3 to 7.12), one per route. Faked in the runner tests. */
internal interface SxmicSyncApi {
    suspend fun request(requestId: String): SxmicOutcome<SxmicRequest>

    suspend fun pickup(requestId: String): SxmicOutcome<SxmicRequest>

    /** [by] is who accepted, when that is worth saying. */
    suspend fun accept(requestId: String, by: SxmicAcceptedBy? = null): SxmicOutcome<SxmicRequest>

    suspend fun decline(requestId: String): SxmicOutcome<SxmicRequest>

    suspend fun pause(requestId: String, reason: SxmicPauseReason): SxmicOutcome<SxmicRequest>

    suspend fun resume(requestId: String): SxmicOutcome<SxmicRequest>

    suspend fun report(requestId: String, problem: SxmicProblem): SxmicOutcome<SxmicRequest>

    suspend fun metadataChunk(
        requestId: String,
        index: Int,
        chunk: MetadataChunkWire,
    ): SxmicOutcome<MetadataChunkAnswer>

    /**
     * Completes the library information (section 7.5); [deliveries] are left out of the body when there are none, and
     * [fingerprint], of the library this request read, when it is null (section 7.18).
     */
    suspend fun metadataComplete(
        requestId: String,
        entries: Int,
        deliveries: List<DeliveryCountWire> = emptyList(),
        fingerprint: LibraryFingerprintWire? = null,
    ): SxmicOutcome<SxmicMetadataSummary>

    /** Answers a library check (section 7.18). */
    suspend fun libraryCheck(requestId: String, fingerprint: LibraryFingerprintWire): SxmicOutcome<Unit>

    /** One chunk of delivered plays as the PC sent it, at most [maxBytes] (section 7.16). */
    suspend fun historyChunk(requestId: String, index: Int, maxBytes: Int): SxmicOutcome<ByteArray>

    suspend fun historyReceipt(
        requestId: String,
        deliveryId: String,
        added: Int,
        present: Int,
        change: LibraryChangeWire? = null,
    ): SxmicOutcome<SxmicHistoryReceipt>

    /** The undo's receipt (section 7.17); the answer is the rows the PC stored as deleted. */
    suspend fun historyUndoReceipt(
        requestId: String,
        deliveryId: String,
        deleted: Int,
        change: LibraryChangeWire? = null,
    ): SxmicOutcome<Int>

    /** Sends one cover as stored, [jpeg] being exactly the bytes [coverId] hashes (section 7.5, "Covers"). */
    suspend fun cover(requestId: String, coverId: String, jpeg: ByteArray): SxmicOutcome<CoverAnswer>

    suspend fun job(jobId: String): SxmicOutcome<SxmicJob>

    suspend fun upload(jobId: String, song: SxmicUploadSong, body: SxmicUploadBody): SxmicOutcome<SxmicUploadState>

    suspend fun completeSong(jobId: String, songId: String, sha256Hex: String): SxmicOutcome<Unit>

    suspend fun skipSong(jobId: String, songId: String, reason: SxmicSkipReason): SxmicOutcome<Unit>

    /** The next vector message, or null when none is ready (204). */
    suspend fun pullVectors(jobId: String, max: Int): SxmicOutcome<ByteArray?>

    suspend fun ack(
        jobId: String,
        checksumHex: String,
        stored: List<String>,
        change: LibraryChangeWire? = null,
    ): SxmicOutcome<AckAnswer>

    suspend fun reconcileChunk(
        jobId: String,
        index: Int,
        round: Int,
        totalChunks: Int,
        held: List<String>,
    ): SxmicOutcome<Unit>

    suspend fun reconcileComplete(jobId: String, round: Int): SxmicOutcome<ReconcileCompleteAnswer>

    /**
     * What the computer recorded of a request (section 7.19); `not_found` from an older one. [after] is the last song ID
     * of the page of reasons before.
     */
    suspend fun transaction(requestId: String, after: String? = null): SxmicOutcome<TransactionWire>
}

/**
 * [SxmicSyncApi] over [SxmicHttpClient] for one pairing: every call pins its fingerprint and carries its device
 * key. [pairing] is read for every call, so one client follows its computer to a new address. Calls run on [io] under
 * [SxmicCallGuard], so cancelling the caller closes the connection at once. IDs from the PC are checked before they
 * become part of a path.
 */
internal class SxmicSyncClient(
    private val pairing: () -> SxmicPairing,
    private val http: SxmicHttpClient = SxmicHttpClient(),
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val stallMs: Long = SxmicSyncLimits.UPLOAD_STALL_MS,
) : SxmicSyncApi {
    constructor(
        pairing: SxmicPairing,
        http: SxmicHttpClient = SxmicHttpClient(),
        io: CoroutineDispatcher = Dispatchers.IO,
        stallMs: Long = SxmicSyncLimits.UPLOAD_STALL_MS,
    ) : this({ pairing }, http, io, stallMs)

    override suspend fun request(requestId: String) = requestCall(requestId, "GET", "", null)

    override suspend fun pickup(requestId: String) = requestCall(requestId, "POST", "/pickup", EMPTY_JSON)

    override suspend fun accept(requestId: String, by: SxmicAcceptedBy?) =
        requestCall(requestId, "POST", "/accept", encode(AcceptBody.serializer(), AcceptBody(by?.wire)))

    override suspend fun transaction(requestId: String, after: String?) =
        if (!isRequestId(requestId) || (after != null && !SxmicSongId.isSongId(after))) {
            malformed()
        } else {
            val page = after?.let { "?after=$it" }.orEmpty()
            json("GET", "/sync/v1/transactions/$requestId$page", null, TransactionWire.serializer())
        }

    override suspend fun decline(requestId: String) = requestCall(requestId, "POST", "/decline", EMPTY_JSON)

    override suspend fun pause(requestId: String, reason: SxmicPauseReason) =
        requestCall(requestId, "POST", "/pause", encode(PauseBody.serializer(), PauseBody(reason.wire)))

    override suspend fun resume(requestId: String) = requestCall(requestId, "POST", "/resume", EMPTY_JSON)

    override suspend fun report(requestId: String, problem: SxmicProblem) =
        requestCall(requestId, "POST", "/report", encode(ReportBody.serializer(), ReportBody(problem.wire)))

    override suspend fun metadataChunk(requestId: String, index: Int, chunk: MetadataChunkWire) =
        if (!isRequestId(requestId)) {
            malformed()
        } else {
            json(
                "PUT",
                "$REQUESTS/$requestId/metadata/$index",
                encode(MetadataChunkWire.serializer(), chunk),
                MetadataChunkAnswer.serializer(),
            )
        }

    override suspend fun metadataComplete(
        requestId: String,
        entries: Int,
        deliveries: List<DeliveryCountWire>,
        fingerprint: LibraryFingerprintWire?,
    ): SxmicOutcome<SxmicMetadataSummary> {
        if (!isRequestId(requestId)) return malformed()
        val body = encode(
            MetadataCompleteBody.serializer(),
            MetadataCompleteBody(entries, deliveries.ifEmpty { null }, fingerprint),
        )
        return json("POST", "$REQUESTS/$requestId/metadata/complete", body, MetadataCompleteAnswer.serializer()).map {
            SxmicMetadataSummary(it.entries, it.missing, it.covers, it.files)
        }
    }

    override suspend fun libraryCheck(requestId: String, fingerprint: LibraryFingerprintWire): SxmicOutcome<Unit> {
        if (!isRequestId(requestId)) return malformed()
        val body = encode(LibraryCheckBody.serializer(), LibraryCheckBody(fingerprint))
        return json("POST", "$REQUESTS/$requestId/library_check", body, LibraryCheckAnswer.serializer()).map { }
    }

    override suspend fun cover(requestId: String, coverId: String, jpeg: ByteArray) =
        if (!isRequestId(requestId) || !isCoverId(coverId)) {
            malformed()
        } else {
            call(
                "PUT",
                "$REQUESTS/$requestId/covers/$coverId",
                jpeg,
                contentType = SxmicHttpClient.JPEG,
                maxBodyBytes = SxmicHttpClient.MAX_COVER_BYTES,
            ).decoded(CoverAnswer.serializer())
        }

    override suspend fun historyChunk(requestId: String, index: Int, maxBytes: Int): SxmicOutcome<ByteArray> {
        if (!isRequestId(requestId) || index < 0) return malformed()
        val limit = maxBytes.coerceIn(1, SxmicHistoryLimits.MAX_CHUNK_BYTES)
        return when (val answer = call("GET", "$REQUESTS/$requestId/history/$index", null, maxAnswerBytes = limit)) {
            is SxmicOutcome.Failed -> answer

            is SxmicOutcome.Ok -> if (answer.value.status == HTTP_OK) {
                SxmicOutcome.Ok(answer.value.body)
            } else {
                SxmicOutcome.Failed(serverFailure(answer.value))
            }
        }
    }

    override suspend fun historyReceipt(
        requestId: String,
        deliveryId: String,
        added: Int,
        present: Int,
        change: LibraryChangeWire?,
    ): SxmicOutcome<SxmicHistoryReceipt> {
        if (!isRequestId(requestId) || !SxmicHistoryLimits.isDeliveryId(deliveryId)) return malformed()
        val body = encode(HistoryReceiptBody.serializer(), HistoryReceiptBody(deliveryId, added, present, change))
        return json("POST", "$REQUESTS/$requestId/history/receipt", body, HistoryReceiptAnswer.serializer()).map {
            SxmicHistoryReceipt(it.added, it.present)
        }
    }

    override suspend fun historyUndoReceipt(
        requestId: String,
        deliveryId: String,
        deleted: Int,
        change: LibraryChangeWire?,
    ): SxmicOutcome<Int> {
        if (!isRequestId(requestId) || !SxmicHistoryLimits.isDeliveryId(deliveryId)) return malformed()
        val body = encode(UndoReceiptBody.serializer(), UndoReceiptBody(deliveryId, deleted, change))
        return json("POST", "$REQUESTS/$requestId/history_undo/receipt", body, UndoReceiptAnswer.serializer())
            .map { it.deleted }
    }

    override suspend fun job(jobId: String): SxmicOutcome<SxmicJob> = if (!isJobId(jobId)) {
        malformed()
    } else {
        json("GET", "$JOBS/$jobId", null, JobWire.serializer()).map {
            it.toDomain()
        }
    }

    override suspend fun upload(
        jobId: String,
        song: SxmicUploadSong,
        body: SxmicUploadBody,
    ): SxmicOutcome<SxmicUploadState> {
        if (!isJobId(jobId) || !SxmicSongId.isSongId(song.id)) return malformed()
        val pairing = pairing()
        val answer = guarded { control ->
            http.upload(
                endpoint = pairing.endpoint,
                path = "$JOBS/$jobId/songs/${song.id}",
                expectedFingerprint = pairing.fingerprint,
                bearer = pairing.deviceKey,
                length = song.size,
                control = control,
            ) { out -> body.writeTo(out, control) }
        }
        return answer.decoded(UploadAnswer.serializer()).map {
            when (it.state) {
                "received" -> SxmicUploadState.RECEIVED
                "verified" -> SxmicUploadState.VERIFIED
                "not_needed" -> SxmicUploadState.NOT_NEEDED
                else -> SxmicUploadState.UNKNOWN
            }
        }
    }

    override suspend fun completeSong(jobId: String, songId: String, sha256Hex: String): SxmicOutcome<Unit> {
        if (!isJobId(jobId) || !SxmicSongId.isSongId(songId)) return malformed()
        val body = encode(CompleteSongBody.serializer(), CompleteSongBody(sha256Hex))
        return json("POST", "$JOBS/$jobId/songs/$songId/complete", body, UploadAnswer.serializer()).map { }
    }

    override suspend fun skipSong(jobId: String, songId: String, reason: SxmicSkipReason): SxmicOutcome<Unit> {
        if (!isJobId(jobId) || !SxmicSongId.isSongId(songId)) return malformed()
        val body = encode(SkipSongBody.serializer(), SkipSongBody(reason.wire))
        return json("POST", "$JOBS/$jobId/songs/$songId/skip", body, UploadAnswer.serializer()).map { }
    }

    override suspend fun pullVectors(jobId: String, max: Int): SxmicOutcome<ByteArray?> {
        if (!isJobId(jobId)) return malformed()
        val count = max.coerceIn(1, SxmicSyncLimits.VECTORS_PER_MESSAGE)
        val answer = call(
            "GET",
            "$JOBS/$jobId/vectors?max=$count",
            null,
            maxAnswerBytes = SxmicVectorMessage.MAX_MESSAGE_BYTES,
            accept = SxmicHttpClient.OCTET_STREAM,
        )
        return when (answer) {
            is SxmicOutcome.Failed -> answer

            is SxmicOutcome.Ok -> when (answer.value.status) {
                HTTP_NO_CONTENT -> SxmicOutcome.Ok(null)
                HTTP_OK -> SxmicOutcome.Ok(answer.value.body)
                else -> SxmicOutcome.Failed(serverFailure(answer.value))
            }
        }
    }

    override suspend fun ack(
        jobId: String,
        checksumHex: String,
        stored: List<String>,
        change: LibraryChangeWire?,
    ): SxmicOutcome<AckAnswer> {
        if (!isJobId(jobId)) return malformed()
        val body = encode(AckBody.serializer(), AckBody(checksumHex, stored, change))
        return json("POST", "$JOBS/$jobId/vectors/ack", body, AckAnswer.serializer())
    }

    override suspend fun reconcileChunk(
        jobId: String,
        index: Int,
        round: Int,
        totalChunks: Int,
        held: List<String>,
    ): SxmicOutcome<Unit> {
        if (!isJobId(jobId)) return malformed()
        val body = encode(ReconcileChunkBody.serializer(), ReconcileChunkBody(round, totalChunks, held))
        return json("PUT", "$JOBS/$jobId/reconcile/$index", body, ReconcileChunkAnswer.serializer()).map { }
    }

    override suspend fun reconcileComplete(jobId: String, round: Int): SxmicOutcome<ReconcileCompleteAnswer> {
        if (!isJobId(jobId)) return malformed()
        val body = encode(RoundBody.serializer(), RoundBody(round))
        return json("POST", "$JOBS/$jobId/reconcile/complete", body, ReconcileCompleteAnswer.serializer())
    }

    private suspend fun requestCall(
        requestId: String,
        method: String,
        suffix: String,
        body: ByteArray?,
    ): SxmicOutcome<SxmicRequest> = if (!isRequestId(requestId)) {
        malformed()
    } else {
        json(method, "$REQUESTS/$requestId$suffix", body, RequestWire.serializer()).map { it.toDomain() }
    }

    private suspend fun <T> json(
        method: String,
        path: String,
        body: ByteArray?,
        serializer: KSerializer<T>,
    ): SxmicOutcome<T> = call(method, path, body).decoded(serializer)

    private suspend fun call(
        method: String,
        path: String,
        body: ByteArray?,
        maxAnswerBytes: Int = SxmicHttpClient.MAX_BODY_BYTES,
        accept: String = SxmicHttpClient.JSON,
        contentType: String = SxmicHttpClient.JSON,
        maxBodyBytes: Int = SxmicHttpClient.MAX_BODY_BYTES,
    ): SxmicOutcome<SxmicHttpResponse> = guarded { control ->
        val pairing = pairing()
        http.execute(
            endpoint = pairing.endpoint,
            method = method,
            path = path,
            expectedFingerprint = pairing.fingerprint,
            body = body,
            bearer = pairing.deviceKey,
            maxAnswerBytes = maxAnswerBytes,
            accept = accept,
            control = control,
            contentType = contentType,
            maxBodyBytes = maxBodyBytes,
        )
    }

    private suspend fun <T> guarded(block: (SxmicCallControl) -> T): T =
        withContext(io) { SxmicCallGuard.run(stallMs, block) }

    private fun <T> SxmicOutcome<SxmicHttpResponse>.decoded(serializer: KSerializer<T>): SxmicOutcome<T> = when (this) {
        is SxmicOutcome.Failed -> this

        is SxmicOutcome.Ok -> if (value.status == HTTP_OK) {
            decodeJson(value.body, serializer)?.let { SxmicOutcome.Ok(it) }
                ?: SxmicOutcome.Failed(SxmicFailure.MalformedResponse)
        } else {
            SxmicOutcome.Failed(serverFailure(value))
        }
    }

    private fun <T> malformed(): SxmicOutcome<T> = SxmicOutcome.Failed(SxmicFailure.MalformedResponse)

    private companion object {
        const val REQUESTS = "/sync/v1/requests"
        const val JOBS = "/sync/v1/jobs"
        const val HTTP_OK = 200
        const val HTTP_NO_CONTENT = 204
        val EMPTY_JSON = "{}".toByteArray(Charsets.US_ASCII)
        private const val ID_CHARS = 12
        private const val COVER_ID_CHARS = 64

        fun isRequestId(id: String): Boolean = isPrefixedId(id, "r_")

        fun isJobId(id: String): Boolean = isPrefixedId(id, "j_")

        /** A cover ID is 64 lowercase hex characters (a SHA-256): nothing else ever reaches a path. */
        fun isCoverId(id: String): Boolean = id.length == COVER_ID_CHARS && id.all { it in '0'..'9' || it in 'a'..'f' }

        /** `r_` or `j_` plus 12 base64url characters (section 7): nothing else ever reaches a path. */
        fun isPrefixedId(id: String, prefix: String): Boolean = id.length == prefix.length + ID_CHARS &&
            id.startsWith(prefix) &&
            id.substring(prefix.length).all {
                it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '-' ||
                    it == '_'
            }
    }
}

/**
 * Runs one blocking call so that it ends promptly however it is stopped: cancelling the coroutine, or no progress
 * for [stallMs] (a stalled upload), disconnects the call's connection from a watchdog coroutine. Non-upload calls
 * are bounded by their own connect and read timeouts long before the stall limit.
 */
internal object SxmicCallGuard {
    private const val CHECK_EVERY_MS = 1_000L

    suspend fun <T> run(stallMs: Long, block: (SxmicCallControl) -> T): T = coroutineScope {
        val control = SxmicCallControl()
        val finished = AtomicBoolean(false)
        val watchdog = launch {
            try {
                while (true) {
                    delay(CHECK_EVERY_MS)
                    if (control.idleMillis() > stallMs) {
                        control.abort()
                        break
                    }
                }
            } finally {
                // Cancelled before the call ended: close its connection so a blocked write or read returns.
                if (!finished.get()) control.abort()
            }
        }
        try {
            runInterruptible { control.runAsWorker { block(control) } }
        } finally {
            finished.set(true)
            watchdog.cancel()
        }
    }
}

internal inline fun <T, R> SxmicOutcome<T>.map(transform: (T) -> R): SxmicOutcome<R> = when (this) {
    is SxmicOutcome.Failed -> this
    is SxmicOutcome.Ok -> SxmicOutcome.Ok(transform(value))
}

internal fun <T> encode(serializer: KSerializer<T>, value: T): ByteArray =
    SxmicJson.encodeToString(serializer, value).toByteArray(Charsets.UTF_8)
