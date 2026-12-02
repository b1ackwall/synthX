package com.v1per.synthx.data.sxmic

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException

/** A pairing the PC confirmed. Nothing is stored yet when this is returned. */
data class SxmicPairingResult(
    val deviceId: String,
    val deviceKey: String,
    val fingerprint: ByteArray,
    val endpoint: SxmicEndpoint,
    val heartbeatSeconds: Int,
) {
    override fun equals(other: Any?): Boolean = other is SxmicPairingResult &&
        deviceId == other.deviceId &&
        deviceKey == other.deviceKey &&
        fingerprint.contentEquals(other.fingerprint) &&
        endpoint == other.endpoint &&
        heartbeatSeconds == other.heartbeatSeconds

    override fun hashCode(): Int = deviceId.hashCode()

    override fun toString(): String = "SxmicPairingResult(deviceId=${deviceId.take(LOGGABLE_ID_CHARS)}…)"
}

/** One heartbeat answer. */
data class SxmicPing(val heartbeatSeconds: Int)

/** The phone's two calls in this version: typed-code pairing and the heartbeat. */
interface SxmicService {
    /** [code] is already normalised ([SxmicProtocol.normaliseCode]). */
    suspend fun pair(
        endpoint: SxmicEndpoint,
        code: String,
        deviceName: String,
        build: String,
    ): SxmicOutcome<SxmicPairingResult>

    suspend fun ping(pairing: SxmicPairing): SxmicOutcome<SxmicPing>
}

/**
 * The typed-code route (PROTOCOL.md 5.2 and 5.3) and the heartbeat (7.0) over [SxmicHttpClient]. Network calls
 * run on [io] and are interruptible; the PBKDF2 stretch runs on [cpu].
 */
class SxmicPairingService internal constructor(
    private val client: SxmicHttpClient,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val cpu: CoroutineDispatcher = Dispatchers.Default,
    private val newNonce: () -> String = SxmicProtocol::newNonce,
) : SxmicService {

    constructor() : this(SxmicHttpClient())

    override suspend fun pair(
        endpoint: SxmicEndpoint,
        code: String,
        deviceName: String,
        build: String,
    ): SxmicOutcome<SxmicPairingResult> {
        val sessionAnswer = when (val outcome = call(endpoint, "GET", PAIR_PATH, null)) {
            is SxmicOutcome.Failed -> return outcome
            is SxmicOutcome.Ok -> outcome.value
        }
        if (sessionAnswer.status != HTTP_OK) return SxmicOutcome.Failed(serverFailure(sessionAnswer))
        val session = decode<PairSessionResponse>(sessionAnswer.body)?.session
            ?.takeIf { it.length == SESSION_ID_CHARS && it.isBase64Url() }
            ?: return SxmicOutcome.Failed(SxmicFailure.MalformedResponse)

        val fingerprint = sessionAnswer.fingerprint
        val fingerprintText = SxmicProtocol.b64url(fingerprint)
        val key = withContext(cpu) { SxmicProtocol.codeKey(code, session) }
        try {
            val nonce = newNonce()
            val request = PairRequest(
                session = session,
                route = SxmicProtocol.ROUTE_CODE,
                nonce = nonce,
                proof = SxmicProtocol.proof(key, SxmicProtocol.ROUTE_CODE, session, nonce, fingerprintText),
                name = deviceName,
                build = build,
            )
            val body = SxmicJson.encodeToString(PairRequest.serializer(), request).toByteArray(Charsets.UTF_8)
            val answer = when (val outcome = call(endpoint, "POST", PAIR_PATH, fingerprint, body)) {
                is SxmicOutcome.Failed -> return SxmicOutcome.Failed(
                    if (outcome.failure == SxmicFailure.IdentityChanged) {
                        SxmicFailure.IdentityChangedDuringPairing
                    } else {
                        outcome.failure
                    },
                )

                is SxmicOutcome.Ok -> outcome.value
            }
            if (answer.status != HTTP_CREATED) return SxmicOutcome.Failed(serverFailure(answer))
            val paired = decode<PairResponse>(answer.body)
                ?.takeIf {
                    it.deviceId.isDeviceId() &&
                        SxmicProtocol.decodeB64url(it.deviceKey, SxmicProtocol.KEY_BYTES) != null
                }
                ?: return SxmicOutcome.Failed(SxmicFailure.MalformedResponse)
            val confirmed = SxmicProtocol.verifyConfirm(
                key = key,
                route = SxmicProtocol.ROUTE_CODE,
                sessionId = session,
                nonce = nonce,
                fingerprint = fingerprintText,
                deviceId = paired.deviceId,
                received = paired.confirm,
            )
            if (!confirmed) return SxmicOutcome.Failed(SxmicFailure.ConfirmationFailed)
            return SxmicOutcome.Ok(
                SxmicPairingResult(
                    deviceId = paired.deviceId,
                    deviceKey = paired.deviceKey,
                    fingerprint = fingerprint,
                    endpoint = endpoint,
                    heartbeatSeconds = sanitiseHeartbeat(paired.heartbeatSeconds),
                ),
            )
        } finally {
            key.fill(0)
        }
    }

    override suspend fun ping(pairing: SxmicPairing): SxmicOutcome<SxmicPing> {
        val answer = when (
            val outcome = call(pairing.endpoint, "POST", PING_PATH, pairing.fingerprint, EMPTY_JSON, pairing.deviceKey)
        ) {
            is SxmicOutcome.Failed -> return outcome
            is SxmicOutcome.Ok -> outcome.value
        }
        if (answer.status != HTTP_OK) return SxmicOutcome.Failed(serverFailure(answer))
        val ping = decode<PingResponse>(answer.body)?.takeIf { it.deviceId == pairing.deviceId }
            ?: return SxmicOutcome.Failed(SxmicFailure.MalformedResponse)
        return SxmicOutcome.Ok(SxmicPing(sanitiseHeartbeat(ping.heartbeatSeconds)))
    }

    private suspend fun call(
        endpoint: SxmicEndpoint,
        method: String,
        path: String,
        fingerprint: ByteArray?,
        body: ByteArray? = null,
        bearer: String? = null,
    ): SxmicOutcome<SxmicHttpResponse> = withContext(io) {
        runInterruptible { client.execute(endpoint, method, path, fingerprint, body, bearer) }
    }

    private fun serverFailure(answer: SxmicHttpResponse): SxmicFailure {
        val error = decode<ErrorEnvelope>(answer.body)?.error
        val code = SxmicErrorCode.fromWire(error?.code)
        return SxmicFailure.Server(
            // Section 9 gives 401 exactly one meaning, so it holds even when the body is lost.
            code = if (code == SxmicErrorCode.UNKNOWN &&
                answer.status == HTTP_UNAUTHORIZED
            ) {
                SxmicErrorCode.UNAUTHENTICATED
            } else {
                code
            },
            httpStatus = answer.status,
            retryable = error?.retryable ?: false,
        )
    }

    private inline fun <reified T> decode(body: ByteArray): T? = try {
        SxmicJson.decodeFromString<T>(body.toString(Charsets.UTF_8))
    } catch (_: SerializationException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun sanitiseHeartbeat(seconds: Int): Int = if (seconds in
        MIN_HEARTBEAT_SECONDS..MAX_HEARTBEAT_SECONDS
    ) {
        seconds
    } else {
        SxmicProtocol.DEFAULT_HEARTBEAT_SECONDS
    }

    private fun String.isBase64Url(): Boolean = all {
        it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '-' ||
            it == '_'
    }

    private fun String.isDeviceId(): Boolean =
        startsWith(DEVICE_ID_PREFIX) && length in DEVICE_ID_PREFIX.length + 1..MAX_DEVICE_ID_CHARS &&
            removePrefix(DEVICE_ID_PREFIX).isBase64Url()

    internal companion object {
        const val PAIR_PATH = "/sync/v1/pair"
        const val PING_PATH = "/sync/v1/ping"
        const val HTTP_OK = 200
        const val HTTP_CREATED = 201
        const val HTTP_UNAUTHORIZED = 401
        const val SESSION_ID_CHARS = 12
        const val DEVICE_ID_PREFIX = "d_"
        const val MAX_DEVICE_ID_CHARS = 32
        const val MIN_HEARTBEAT_SECONDS = 1
        const val MAX_HEARTBEAT_SECONDS = 300
        val EMPTY_JSON = "{}".toByteArray(Charsets.US_ASCII)
    }
}

/** How many characters of a device ID may appear in logs and debug output (PROTOCOL.md 11). */
internal const val LOGGABLE_ID_CHARS = 8
