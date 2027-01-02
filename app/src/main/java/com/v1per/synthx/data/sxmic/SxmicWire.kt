package com.v1per.synthx.data.sxmic

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** JSON for the sync API: unknown response fields are ignored (section 7), requests are compact. */
internal val SxmicJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

/** `GET /sync/v1/pair` answer (section 5.2). */
@Serializable
internal data class PairSessionResponse(val session: String)

/** `POST /sync/v1/pair` body (section 5.3), fields in the spec's order. */
@Serializable
internal data class PairRequest(
    val session: String,
    val route: String,
    val nonce: String,
    val proof: String,
    val name: String,
    val build: String,
)

/** `POST /sync/v1/pair` success answer (section 5.3). */
@Serializable
internal data class PairResponse(
    @SerialName("device_id") val deviceId: String,
    @SerialName("device_key") val deviceKey: String,
    val confirm: String,
    @SerialName("heartbeat_s") val heartbeatSeconds: Int = SxmicProtocol.DEFAULT_HEARTBEAT_SECONDS,
    /** Section 5.5; an older PC sends none. */
    @SerialName("computer_name") val computerName: String? = null,
)

/** `POST /sync/v1/ping` body (section 7.0): the request kinds and the services' plays this phone takes. */
@Serializable
internal data class PingBody(
    val kinds: List<String>,
    @SerialName("history_services") val historyServices: List<String>,
)

/** `POST /sync/v1/ping` answer (section 7.0). [requests] holds the device's open request, at most one. */
@Serializable
internal data class PingResponse(
    @SerialName("device_id") val deviceId: String,
    @SerialName("server_time") val serverTime: Long = 0,
    @SerialName("heartbeat_s") val heartbeatSeconds: Int = SxmicProtocol.DEFAULT_HEARTBEAT_SECONDS,
    @SerialName("computer_name") val computerName: String? = null,
    val requests: List<RequestWire> = emptyList(),
)

/** Every error body (section 9). The server's `message` is parsed but never shown. */
@Serializable
internal data class ErrorEnvelope(val error: ErrorBody)

@Serializable
internal data class ErrorBody(
    val code: String,
    val message: String? = null,
    val retryable: Boolean = false,
    @SerialName("retry_after_s") val retryAfterSeconds: Double? = null,
    /** Only with `metadata_incomplete`, `reconcile_incomplete` and `results_incomplete` (sections 7.5, 7.12, 7.16). */
    @SerialName("missing_chunks") val missingChunks: List<Int> = emptyList(),
    /** Only with `covers_incomplete` (section 7.5): the cover IDs still missing, at most 100. */
    @SerialName("missing_covers") val missingCovers: List<String> = emptyList(),
)

/** The error codes of section 9, in its order; [UNKNOWN] covers any code a newer PC adds. */
enum class SxmicErrorCode(val wire: String) {
    BAD_REQUEST("bad_request"),
    LENGTH_MISMATCH("length_mismatch"),
    SIZE_MISMATCH("size_mismatch"),
    UNAUTHENTICATED("unauthenticated"),
    FORBIDDEN_SOURCE("forbidden_source"),
    PAIRING_INVALID("pairing_invalid"),
    PAIRING_EXPIRED("pairing_expired"),
    PAIRING_USED("pairing_used"),
    NOT_FOUND("not_found"),
    METHOD_NOT_ALLOWED("method_not_allowed"),
    REQUEST_TIMEOUT("request_timeout"),
    TOO_MANY_DEVICES("too_many_devices"),
    REQUEST_CLOSED("request_closed"),
    ALREADY_ACCEPTED("already_accepted"),
    NOT_ACCEPTED("not_accepted"),
    NOT_A_JOB("not_a_job"),
    NOT_A_METADATA_REQUEST("not_a_metadata_request"),
    NOT_A_HISTORY_REQUEST("not_a_history_request"),
    CHUNK_CONFLICT("chunk_conflict"),
    METADATA_INCOMPLETE("metadata_incomplete"),
    COVERS_INCOMPLETE("covers_incomplete"),
    COVER_NOT_REFERENCED("cover_not_referenced"),
    NO_LIBRARY("no_library"),
    REQUEST_PAUSED("request_paused"),
    PAUSED_ON_PC("paused_on_pc"),
    JOB_QUEUED("job_queued"),
    NOT_UPLOADING("not_uploading"),
    NOT_REQUESTED("not_requested"),
    SONG_SKIPPED("song_skipped"),
    LOOKAHEAD_FULL("lookahead_full"),
    UPLOAD_IN_PROGRESS("upload_in_progress"),
    NOT_RECEIVED("not_received"),
    NOT_SKIPPABLE("not_skippable"),
    UNKNOWN_MESSAGE("unknown_message"),
    NOT_RECONCILING("not_reconciling"),
    STALE_ROUND("stale_round"),
    RECONCILE_INCOMPLETE("reconcile_incomplete"),
    LENGTH_REQUIRED("length_required"),
    PAYLOAD_TOO_LARGE("payload_too_large"),
    UNSUPPORTED_MEDIA_TYPE("unsupported_media_type"),
    DUPLICATE_ID("duplicate_id"),
    FIELD_TOO_LONG("field_too_long"),
    METADATA_INVALID("metadata_invalid"),
    COVER_INVALID("cover_invalid"),
    COVER_MISMATCH("cover_mismatch"),
    ID_MISMATCH("id_mismatch"),
    CONTENT_MISMATCH("content_mismatch"),
    ACK_MISMATCH("ack_mismatch"),
    RECEIPT_MISMATCH("receipt_mismatch"),
    RESULTS_INCOMPLETE("results_incomplete"),
    INTERNAL_ERROR("internal_error"),
    STORAGE_FULL("storage_full"),
    UNKNOWN(""),
    ;

    companion object {
        fun fromWire(code: String?): SxmicErrorCode =
            entries.firstOrNull { it != UNKNOWN && it.wire == code } ?: UNKNOWN
    }
}

/** Why a sync call did not succeed. Shown to the user only through fixed messages. */
sealed interface SxmicFailure {
    /**
     * The PC answered with an error body (or an error status without one: [SxmicErrorCode.UNKNOWN]).
     * [missingChunks] is filled only for `metadata_incomplete` and `reconcile_incomplete`,
     * [missingCovers] only for `covers_incomplete`.
     */
    data class Server(
        val code: SxmicErrorCode,
        val httpStatus: Int,
        val retryable: Boolean,
        val missingChunks: List<Int> = emptyList(),
        val missingCovers: List<String> = emptyList(),
    ) : SxmicFailure

    /** No answer: refused, timed out or no route. Also what a denied local-network permission looks like. */
    data object Unreachable : SxmicFailure

    /**
     * The server's certificate is not the pinned one; nothing was sent. [seenComputerId] is the certificate that
     * answered ([sxmicComputerId]), which may be another saved computer's.
     */
    data class IdentityChanged(val seenComputerId: String? = null) : SxmicFailure {
        override fun toString(): String = "IdentityChanged"
    }

    /** The certificate changed between the two pairing requests; the second was not sent. */
    data object IdentityChangedDuringPairing : SxmicFailure

    /** The PC's `confirm` did not check out; nothing was stored. */
    data object ConfirmationFailed : SxmicFailure

    /** The TLS handshake failed for a reason other than the pin (for example no TLS 1.3). */
    data object TlsFailed : SxmicFailure

    /** An answer that is not what the protocol allows. */
    data object MalformedResponse : SxmicFailure
}

sealed interface SxmicOutcome<out T> {
    data class Ok<T>(val value: T) : SxmicOutcome<T>

    data class Failed(val failure: SxmicFailure) : SxmicOutcome<Nothing>
}
