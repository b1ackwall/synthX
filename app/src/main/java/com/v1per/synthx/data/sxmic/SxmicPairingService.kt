package com.v1per.synthx.data.sxmic

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.serializer

/** A pairing the PC confirmed. Nothing is stored yet when this is returned. */
data class SxmicPairingResult(
    val deviceId: String,
    val deviceKey: String,
    val fingerprint: ByteArray,
    val endpoint: SxmicEndpoint,
    val heartbeatSeconds: Int,
    /** The computer's name (PROTOCOL.md 5.5), or null from an older one. */
    val computerName: String? = null,
) {
    override fun equals(other: Any?): Boolean = other is SxmicPairingResult &&
        deviceId == other.deviceId &&
        deviceKey == other.deviceKey &&
        fingerprint.contentEquals(other.fingerprint) &&
        endpoint == other.endpoint &&
        heartbeatSeconds == other.heartbeatSeconds &&
        computerName == other.computerName

    override fun hashCode(): Int = deviceId.hashCode()

    override fun toString(): String = "SxmicPairingResult(deviceId=${deviceId.take(LOGGABLE_ID_CHARS)}…)"
}

/**
 * One heartbeat answer. [requests] is the device's open request as the PC listed it (at most one; section 7.0),
 * unknown kinds included: the caller skips those.
 */
data class SxmicPing(
    val heartbeatSeconds: Int,
    val requests: List<SxmicRequest> = emptyList(),
    /** The computer's name (PROTOCOL.md 5.5), or null from an older one. */
    val computerName: String? = null,
    /** The computer's clock (epoch seconds) as it answered: a request's `expires_at` is told by it. */
    val serverTimeSeconds: Long = 0,
)

/**
 * The phone's calls outside a sync: which computer answers, typed-code pairing, the heartbeat and unpairing. The sync
 * routes are [SxmicSyncApi].
 */
interface SxmicService {
    /**
     * Asks [endpoint] who it is, with no key and no secret: any HTTP answer is the fingerprint of its certificate
     * (PROTOCOL.md 5.4). With [pinned], only that certificate counts.
     */
    suspend fun identify(endpoint: SxmicEndpoint, pinned: ByteArray?): SxmicOutcome<ByteArray>

    /** Whether the computer still knows this phone's key. Answered at once, unlike a ping it may hold. */
    suspend fun checkKey(pairing: SxmicPairing): SxmicOutcome<Unit>

    /** Removes this phone on the computer (PROTOCOL.md 7.14), giving up after a few seconds. */
    suspend fun unpair(pairing: SxmicPairing): SxmicOutcome<Unit>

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
 * [SxmicService] (PROTOCOL.md 5.2 to 5.4, 7.0 and 7.14) over [SxmicHttpClient]. Network calls
 * run on [io] and are interruptible; the PBKDF2 stretch runs on [cpu].
 */
class SxmicPairingService internal constructor(
    private val client: SxmicHttpClient,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val cpu: CoroutineDispatcher = Dispatchers.Default,
    private val newNonce: () -> String = SxmicProtocol::newNonce,
    /** Longer than the PC's hold of a ping (PROTOCOL.md 7.0). */
    private val pingReadTimeoutMs: Int = SxmicHttpClient.PING_READ_TIMEOUT_MS,
) : SxmicService {

    constructor() : this(SxmicHttpClient())

    override suspend fun identify(endpoint: SxmicEndpoint, pinned: ByteArray?): SxmicOutcome<ByteArray> =
        when (val outcome = call(endpoint, "GET", PAIR_PATH, pinned)) {
            is SxmicOutcome.Failed -> outcome
            is SxmicOutcome.Ok -> SxmicOutcome.Ok(outcome.value.fingerprint)
        }

    override suspend fun checkKey(pairing: SxmicPairing): SxmicOutcome<Unit> {
        val outcome = call(pairing.endpoint, "GET", NO_REQUEST_PATH, pairing.fingerprint, bearer = pairing.deviceKey)
        if (outcome is SxmicOutcome.Failed) return outcome
        val failure = serverFailure((outcome as SxmicOutcome.Ok).value)
        // The key is checked before the request is looked up, so "no such request" means the key is known.
        return if (failure.code == SxmicErrorCode.NOT_FOUND) SxmicOutcome.Ok(Unit) else SxmicOutcome.Failed(failure)
    }

    override suspend fun unpair(pairing: SxmicPairing): SxmicOutcome<Unit> = withTimeoutOrNull(UNPAIR_TIMEOUT_MS) {
        val outcome = call(pairing.endpoint, "DELETE", CLIENT_PATH, pairing.fingerprint, bearer = pairing.deviceKey)
        when {
            outcome is SxmicOutcome.Failed -> outcome
            (outcome as SxmicOutcome.Ok).value.status == HTTP_NO_CONTENT -> SxmicOutcome.Ok(Unit)
            else -> SxmicOutcome.Failed(serverFailure(outcome.value))
        }
    } ?: SxmicOutcome.Failed(SxmicFailure.Unreachable)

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
                    if (outcome.failure is SxmicFailure.IdentityChanged) {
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
                    computerName = sxmicComputerName(paired.computerName),
                ),
            )
        } finally {
            key.fill(0)
        }
    }

    override suspend fun ping(pairing: SxmicPairing): SxmicOutcome<SxmicPing> {
        val answer = when (
            val outcome = call(
                pairing.endpoint,
                "POST",
                PING_PATH,
                pairing.fingerprint,
                PING_BODY,
                pairing.deviceKey,
                readTimeoutMs = pingReadTimeoutMs,
            )
        ) {
            is SxmicOutcome.Failed -> return outcome
            is SxmicOutcome.Ok -> outcome.value
        }
        if (answer.status != HTTP_OK) return SxmicOutcome.Failed(serverFailure(answer))
        val ping = decode<PingResponse>(answer.body)?.takeIf { it.deviceId == pairing.deviceId }
            ?: return SxmicOutcome.Failed(SxmicFailure.MalformedResponse)
        return SxmicOutcome.Ok(
            SxmicPing(
                heartbeatSeconds = sanitiseHeartbeat(ping.heartbeatSeconds),
                requests = ping.requests.map { it.toDomain() },
                computerName = sxmicComputerName(ping.computerName),
                serverTimeSeconds = ping.serverTime,
            ),
        )
    }

    private suspend fun call(
        endpoint: SxmicEndpoint,
        method: String,
        path: String,
        fingerprint: ByteArray?,
        body: ByteArray? = null,
        bearer: String? = null,
        readTimeoutMs: Int? = null,
    ): SxmicOutcome<SxmicHttpResponse> = withContext(io) {
        SxmicCallGuard.run(SxmicSyncLimits.UPLOAD_STALL_MS) { control ->
            client.execute(
                endpoint,
                method,
                path,
                fingerprint,
                body,
                bearer,
                control = control,
                readTimeoutMs = readTimeoutMs,
            )
        }
    }

    private inline fun <reified T> decode(body: ByteArray): T? = decodeJson(body, serializer<T>())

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
        const val CLIENT_PATH = "/sync/v1/client"

        /** A well-formed ID that no request has. */
        const val NO_REQUEST_PATH = "/sync/v1/requests/r_AAAAAAAAAAAA"
        const val UNPAIR_TIMEOUT_MS = 5_000L
        const val HTTP_OK = 200
        const val HTTP_NO_CONTENT = 204
        const val HTTP_CREATED = 201
        const val SESSION_ID_CHARS = 12
        const val DEVICE_ID_PREFIX = "d_"
        const val MAX_DEVICE_ID_CHARS = 32
        const val MIN_HEARTBEAT_SECONDS = 1
        const val MAX_HEARTBEAT_SECONDS = 300

        /** The ping's body: the request kinds this phone knows and whose plays it takes (PROTOCOL.md 7.0). */
        val PING_BODY: ByteArray =
            encode(PingBody.serializer(), PingBody(SxmicRequestKind.KNOWN.map { it.wire }, SxmicPlayService.WIRE))
    }
}

/** How many characters of a device ID may appear in logs and debug output (PROTOCOL.md 11). */
internal const val LOGGABLE_ID_CHARS = 8
