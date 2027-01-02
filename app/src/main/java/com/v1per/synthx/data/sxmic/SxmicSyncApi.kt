package com.v1per.synthx.data.sxmic

import java.io.OutputStream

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

    /**
     * Ends the phone's own job (section 7.3), in whatever state it is. The answer is the request as it ended, also when
     * that was earlier and another way; `not_found` from an older computer as well.
     */
    suspend fun cancel(requestId: String): SxmicOutcome<SxmicRequest>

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

    /** One message of a delivery's counts per song, before its receipt; again for the same [index] replaces it. */
    suspend fun addedSongs(requestId: String, index: Int, body: AddedSongsBody): SxmicOutcome<Unit>

    /** The same for an undo (section 7.17). */
    suspend fun removedSongs(requestId: String, index: Int, body: RemovedSongsBody): SxmicOutcome<Unit>

    /** [songMessages] is how many messages with the counts per song went before, null when there were none. */
    suspend fun historyReceipt(
        requestId: String,
        deliveryId: String,
        added: Int,
        present: Int,
        change: LibraryChangeWire? = null,
        songMessages: Int? = null,
    ): SxmicOutcome<SxmicHistoryReceipt>

    /** The undo's receipt (section 7.17); the answer is the rows the PC stored as deleted. */
    suspend fun historyUndoReceipt(
        requestId: String,
        deliveryId: String,
        deleted: Int,
        change: LibraryChangeWire? = null,
        songMessages: Int? = null,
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
