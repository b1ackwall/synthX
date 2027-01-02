package com.v1per.synthx.data.sxmic

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// The JSON of PROTOCOL.md sections 7.3 to 7.12, field for field. Unknown fields are ignored ([SxmicJson]); kinds,
// states, reasons, phases and actions stay strings here and are mapped (with an "unknown" case) in the domain types
// below, so a newer PC never breaks decoding.

/** A request object (section 7.3). */
@Serializable
internal data class RequestWire(
    val id: String,
    val kind: String,
    val state: String,
    val reason: String? = null,
    @SerialName("created_at") val createdAt: Long = 0,
    @SerialName("expires_at") val expiresAt: Long? = null,
    val params: RequestParamsWire = RequestParamsWire(),
    val job: RequestJobWire? = null,
)

/** Every kind's parameters in one object; a kind uses only its own. */
@Serializable
internal data class RequestParamsWire(
    @SerialName("chunk_entries") val chunkEntries: Int? = null,
    @SerialName("max_entries") val maxEntries: Int? = null,
    @SerialName("vector_version") val vectorVersion: String? = null,
    val mode: String? = null,
    val songs: Long? = null,
    val bytes: Long? = null,
    val vectors: Long? = null,
    @SerialName("max_body_bytes") val maxBodyBytes: Int? = null,
    @SerialName("fill_bytes") val fillBytes: Int? = null,
    @SerialName("max_string_bytes") val maxStringBytes: Int? = null,
    @SerialName("max_cover_bytes") val maxCoverBytes: Int? = null,
    val fields: List<String>? = null,
    @SerialName("delivery_id") val deliveryId: String? = null,
    val plays: Int? = null,
    val chunks: Int? = null,
    @SerialName("chunk_rows") val chunkRows: Int? = null,
    @SerialName("max_chunk_bytes") val maxChunkBytes: Int? = null,
    val sha256: String? = null,
    val rows: Long? = null,
    @SerialName("created_at") val createdAt: Long? = null,
    val services: Map<String, ServicePlaysWire>? = null,
    @SerialName("song_results") val songResults: Boolean? = null,
    @SerialName("result_songs") val resultSongs: Int? = null,
)

@Serializable
internal data class RequestJobWire(
    val id: String,
    val phase: String? = null,
    val action: String? = null,
    @SerialName("may_disconnect") val mayDisconnect: Boolean = false,
)

/** `GET /sync/v1/jobs/{job}` (section 7.8). */
@Serializable
internal data class JobWire(
    val id: String,
    @SerialName("request_id") val requestId: String = "",
    val mode: String? = null,
    val state: String = "",
    val reason: String? = null,
    val phase: String? = null,
    @SerialName("queue_position") val queuePosition: Int? = null,
    val upload: JobUploadWire = JobUploadWire(),
    val compute: JobComputeWire = JobComputeWire(),
    val deliver: JobDeliverWire = JobDeliverWire(),
    @SerialName("may_disconnect") val mayDisconnect: Boolean = false,
    @SerialName("compute_paused") val computePaused: Boolean = false,
    val outcome: String? = null,
    @SerialName("reconcile_round") val reconcileRound: Int = 1,
    val next: NextWire = NextWire(),
)

@Serializable
internal data class JobUploadWire(
    val songs: Long = 0,
    val bytes: Long = 0,
    @SerialName("done_songs") val doneSongs: Long = 0,
    @SerialName("done_bytes") val doneBytes: Long = 0,
)

@Serializable
internal data class JobComputeWire(val songs: Long = 0, val done: Long = 0, val failed: Long = 0)

@Serializable
internal data class JobDeliverWire(val vectors: Long = 0, val available: Long = 0, val acked: Long = 0)

@Serializable
internal data class NextWire(
    val action: String = "wait",
    val songs: List<UploadSongWire> = emptyList(),
    val vectors: Int? = null,
    val round: Int? = null,
    @SerialName("retry_s") val retrySeconds: Int? = null,
)

@Serializable
internal data class UploadSongWire(val id: String, val size: Long, val ext: String = "")

/** `PUT .../songs/{id}` answer (section 7.9): `received`, `verified` or `not_needed`. */
@Serializable
internal data class UploadAnswer(val state: String = "", val bytes: Long? = null)

@Serializable
internal data class CompleteSongBody(val sha256: String)

@Serializable
internal data class SkipSongBody(val reason: String)

@Serializable
internal data class PauseBody(val reason: String)

@Serializable
internal data class ReportBody(val problem: String)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
internal data class AckBody(
    val message: String,
    val stored: List<String>,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("library_change")
    val libraryChange: LibraryChangeWire? = null,
)

@Serializable
internal data class AckAnswer(val acked: Int = 0, val delivered: Int = 0)

@Serializable
internal data class ReconcileChunkBody(
    val round: Int,
    @SerialName("total_chunks") val totalChunks: Int,
    val held: List<String>,
)

@Serializable
internal data class ReconcileChunkAnswer(val duplicate: Boolean = false)

@Serializable
internal data class RoundBody(val round: Int)

@Serializable
internal data class ReconcileCompleteAnswer(val complete: Boolean = false, val missing: Int = 0, val round: Int? = null)

/** Request kinds (section 7.3). A phone skips [UNKNOWN] kinds: they expire on the PC. */
enum class SxmicRequestKind(val wire: String) {
    METADATA("metadata"),
    TRANSFER("transfer"),
    DELIVER("deliver"),
    HISTORY("history"),
    HISTORY_UNDO("history_undo"),

    /** Answered silently by the session (section 7.18): never the page's open request, never asked about or shown. */
    LIBRARY_CHECK("library_check"),
    UNKNOWN(""),
    ;

    /** A kind the user is asked about every time, never covered by "Always allow for this PC" (section 10.11). */
    val isHistory: Boolean get() = this == HISTORY || this == HISTORY_UNDO

    companion object {
        /** The kinds this phone knows, advertised in every ping (section 7.0). */
        val KNOWN: List<SxmicRequestKind> = entries.filter { it != UNKNOWN }

        fun fromWire(value: String?): SxmicRequestKind =
            entries.firstOrNull { it != UNKNOWN && it.wire == value } ?: UNKNOWN
    }
}

/** Request states (section 7.3); [UNKNOWN] is shown generically and treated as not open. */
enum class SxmicRequestState(val wire: String, val isOpen: Boolean) {
    PENDING("pending", true),
    PICKED_UP("picked_up", true),
    ACCEPTED("accepted", true),
    IN_PROGRESS("in_progress", true),
    PAUSED("paused", true),
    DONE("done", false),
    FAILED("failed", false),
    EXPIRED("expired", false),
    CANCELLED("cancelled", false),
    UNKNOWN("", false),
    ;

    companion object {
        fun fromWire(value: String?): SxmicRequestState =
            entries.firstOrNull { it != UNKNOWN && it.wire == value } ?: UNKNOWN
    }
}

/** A transfer's mode (section 7.3); deliver requests have none. */
enum class SxmicTransferMode(val wire: String) {
    DOWNLOAD("download"),
    STREAM("stream"),
    UNKNOWN(""),
    ;

    companion object {
        fun fromWire(value: String?): SxmicTransferMode? = when (value) {
            null -> null
            else -> entries.firstOrNull { it != UNKNOWN && it.wire == value } ?: UNKNOWN
        }
    }
}

/** The pause reasons the phone sends (section 7.4). `backend_restarted` is set by the PC only. */
enum class SxmicPauseReason(val wire: String) {
    FGS_TIMEOUT("fgs_timeout"),
    PC_UNREACHABLE("pc_unreachable"),
    USER_STOP("user_stop"),
    REBOOT("reboot"),
    ;

    companion object {
        /** The PC's own pause reason: only its page resumes such a request. */
        const val BACKEND_RESTARTED = "backend_restarted"

        fun fromWire(value: String?): SxmicPauseReason? = entries.firstOrNull { it.wire == value }
    }
}

/** The problems the phone reports with `report` (section 7.4). */
enum class SxmicProblem(val wire: String) {
    PHONE_STORAGE_FULL("phone_storage_full"),
    PHONE_PERMISSION("phone_permission"),
    PHONE_LIBRARY_UNAVAILABLE("phone_library_unavailable"),
    PHONE_ERROR("phone_error"),
    HISTORY_INVALID("history_invalid"),
    HISTORY_WRITE_FAILED("history_write_failed"),
}

/** Why a song is skipped (section 7.9). */
enum class SxmicSkipReason(val wire: String) {
    MISSING("missing"),
    CHANGED("changed"),
    UNREADABLE("unreadable"),
}

/** The phone's view of a request. Holds no song detail. */
data class SxmicRequest(
    val id: String,
    val kind: SxmicRequestKind,
    val state: SxmicRequestState,
    /** The PC's reason string as sent (null when none); mapped to text in the UI, unknown ones generically. */
    val reason: String?,
    val mode: SxmicTransferMode?,
    val songs: Long,
    val bytes: Long,
    val vectors: Long,
    val job: SxmicRequestJob?,
    /** A `metadata` request's limits (section 7.5); null for every other kind. */
    val metadataLimits: SxmicMetadataLimits? = null,
    /** A `history` request's parameters (section 7.16); null for every other kind, or when they are invalid. */
    val history: SxmicHistoryParams? = null,
    /** A `history_undo` request's parameters (section 7.17); null for every other kind, or when they are invalid. */
    val undo: SxmicUndoParams? = null,
    /** When it expires if nothing happens (epoch seconds, the computer's clock); null when it cannot. */
    val expiresAtSeconds: Long? = null,
    /** When the computer asked, by the same clock. */
    val createdAtSeconds: Long? = null,
) {
    val pauseReason: SxmicPauseReason? get() = if (state ==
        SxmicRequestState.PAUSED
    ) {
        SxmicPauseReason.fromWire(reason)
    } else {
        null
    }
}

/** The job summary inside a request object once it was accepted. */
data class SxmicRequestJob(val id: String, val phase: String?, val action: String?, val mayDisconnect: Boolean)

/** A job's state and next action (section 7.8). */
data class SxmicJob(
    val id: String,
    val requestId: String,
    val mode: String?,
    val state: SxmicRequestState,
    val reason: String?,
    val phase: String?,
    val queuePosition: Int?,
    val uploadSongs: Long,
    val uploadBytes: Long,
    val uploadDoneSongs: Long,
    val uploadDoneBytes: Long,
    val computeSongs: Long,
    val computeDone: Long,
    val computeFailed: Long,
    val deliverVectors: Long,
    val deliverAvailable: Long,
    val deliverAcked: Long,
    val mayDisconnect: Boolean,
    val outcome: String?,
    val reconcileRound: Int,
    val next: SxmicNextAction,
    /** The user paused computing on the PC; songs are still taken. False from an sXmic that does not say. */
    val computePaused: Boolean = false,
)

/** One song the job wants uploaded. */
data class SxmicUploadSong(val id: String, val size: Long, val ext: String)

/** `next.action` (section 7.8). An unknown action, or an action without what it needs, is a [Wait]. */
sealed interface SxmicNextAction {
    data class Upload(val songs: List<SxmicUploadSong>) : SxmicNextAction

    data class Pull(val vectors: Int) : SxmicNextAction

    data class Reconcile(val round: Int) : SxmicNextAction

    data class Wait(val retrySeconds: Int) : SxmicNextAction

    data object Done : SxmicNextAction

    companion object {
        /** `retry_s` when the PC sends none (section 7.8 names 5). */
        const val DEFAULT_RETRY_SECONDS = 5
        internal const val MAX_RETRY_SECONDS = 300
    }
}

/** Maps the wire action; the rule for unknown or incomplete actions lives here only. */
internal fun NextWire.toAction(reconcileRound: Int): SxmicNextAction = when (action) {
    "upload" -> songs.takeIf { it.isNotEmpty() }
        ?.let { list -> SxmicNextAction.Upload(list.map { SxmicUploadSong(it.id, it.size, it.ext) }) }
        ?: waitAction()

    "pull" -> SxmicNextAction.Pull(vectors ?: 0)

    "reconcile" -> SxmicNextAction.Reconcile(round ?: reconcileRound)

    "done" -> SxmicNextAction.Done

    else -> waitAction()
}

private fun NextWire.waitAction(): SxmicNextAction.Wait = SxmicNextAction.Wait(
    (retrySeconds ?: SxmicNextAction.DEFAULT_RETRY_SECONDS).coerceIn(1, SxmicNextAction.MAX_RETRY_SECONDS),
)

internal fun RequestWire.toDomain(): SxmicRequest = SxmicRequest(
    id = id,
    kind = SxmicRequestKind.fromWire(kind),
    state = SxmicRequestState.fromWire(state),
    reason = reason,
    mode = SxmicTransferMode.fromWire(params.mode),
    songs = params.songs ?: 0,
    bytes = params.bytes ?: 0,
    vectors = params.vectors ?: 0,
    job = job?.let { SxmicRequestJob(it.id, it.phase, it.action, it.mayDisconnect) },
    metadataLimits = if (kind == SxmicRequestKind.METADATA.wire) params.toMetadataLimits() else null,
    history = if (kind == SxmicRequestKind.HISTORY.wire) params.toHistoryParams() else null,
    undo = if (kind == SxmicRequestKind.HISTORY_UNDO.wire) params.toUndoParams() else null,
    expiresAtSeconds = expiresAt,
    createdAtSeconds = createdAt.takeIf { it > 0 },
)

internal fun JobWire.toDomain(): SxmicJob = SxmicJob(
    id = id,
    requestId = requestId,
    mode = mode,
    state = SxmicRequestState.fromWire(state),
    reason = reason,
    phase = phase,
    queuePosition = queuePosition,
    uploadSongs = upload.songs,
    uploadBytes = upload.bytes,
    uploadDoneSongs = upload.doneSongs,
    uploadDoneBytes = upload.doneBytes,
    computeSongs = compute.songs,
    computeDone = compute.done,
    computeFailed = compute.failed,
    deliverVectors = deliver.vectors,
    deliverAvailable = deliver.available,
    deliverAcked = deliver.acked,
    mayDisconnect = mayDisconnect,
    outcome = outcome,
    reconcileRound = reconcileRound,
    next = next.toAction(reconcileRound),
    computePaused = computePaused,
)

/** The limits of section 3.3 the phone needs. */
object SxmicSyncLimits {
    const val RECONCILE_CHUNK_IDS = 200
    const val VECTORS_PER_MESSAGE = 16

    /** 2 GiB: a larger song is never offered (section 7.9). */
    const val MAX_SONG_BYTES = 2_147_483_648L

    /** The PC aborts an upload when no byte arrives for 60 s (section 3.3). */
    const val UPLOAD_STALL_MS = 60_000L
}
