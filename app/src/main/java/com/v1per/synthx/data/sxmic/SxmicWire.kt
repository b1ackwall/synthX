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
)

/** `POST /sync/v1/ping` answer (section 7.0). */
@Serializable
internal data class PingResponse(
    @SerialName("device_id") val deviceId: String,
    @SerialName("server_time") val serverTime: Long = 0,
    @SerialName("heartbeat_s") val heartbeatSeconds: Int = SxmicProtocol.DEFAULT_HEARTBEAT_SECONDS,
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
)

/** The error codes of section 9; [UNKNOWN] covers any code a newer PC adds. */
enum class SxmicErrorCode(val wire: String) {
    BAD_REQUEST("bad_request"),
    LENGTH_MISMATCH("length_mismatch"),
    UNSUPPORTED_ELEMENT_TYPE("unsupported_element_type"),
    UNAUTHENTICATED("unauthenticated"),
    FORBIDDEN_SOURCE("forbidden_source"),
    PAIRING_INVALID("pairing_invalid"),
    PAIRING_EXPIRED("pairing_expired"),
    PAIRING_USED("pairing_used"),
    NOT_FOUND("not_found"),
    METHOD_NOT_ALLOWED("method_not_allowed"),
    REQUEST_TIMEOUT("request_timeout"),
    TOO_MANY_DEVICES("too_many_devices"),
    UPLOAD_IN_PROGRESS("upload_in_progress"),
    LENGTH_REQUIRED("length_required"),
    PAYLOAD_TOO_LARGE("payload_too_large"),
    UNSUPPORTED_FORMAT("unsupported_format"),
    CONTENT_MISMATCH("content_mismatch"),
    ID_MISMATCH("id_mismatch"),
    RATE_LIMITED("rate_limited"),
    INTERNAL_ERROR("internal_error"),
    BUSY("busy"),
    SHUTTING_DOWN("shutting_down"),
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
    /** The PC answered with an error body (or an error status without one: [SxmicErrorCode.UNKNOWN]). */
    data class Server(val code: SxmicErrorCode, val httpStatus: Int, val retryable: Boolean) : SxmicFailure

    /** No answer: refused, timed out or no route. Also what a denied local-network permission looks like. */
    data object Unreachable : SxmicFailure

    /** The server's certificate is not the pinned one; nothing was sent. */
    data object IdentityChanged : SxmicFailure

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
