package com.v1per.synthx.data.sxmic

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException

private const val HTTP_UNAUTHORIZED = 401

/** [body] as [serializer]'s type, or null when it is not valid JSON of that shape. */
internal fun <T> decodeJson(body: ByteArray, serializer: KSerializer<T>): T? = try {
    SxmicJson.decodeFromString(serializer, body.toString(Charsets.UTF_8))
} catch (_: SerializationException) {
    null
} catch (_: IllegalArgumentException) {
    null
}

/**
 * The failure an error answer stands for (section 9). Only the code, `retryable` and `missing_chunks` are kept;
 * the PC's `message` is never shown. Section 9 gives 401 exactly one meaning, so it holds even without a body.
 */
internal fun serverFailure(answer: SxmicHttpResponse): SxmicFailure.Server {
    val error = decodeJson(answer.body, ErrorEnvelope.serializer())?.error
    val code = SxmicErrorCode.fromWire(error?.code)
    return SxmicFailure.Server(
        code = if (code == SxmicErrorCode.UNKNOWN && answer.status == HTTP_UNAUTHORIZED) {
            SxmicErrorCode.UNAUTHENTICATED
        } else {
            code
        },
        httpStatus = answer.status,
        retryable = error?.retryable ?: false,
        missingChunks = error?.missingChunks.orEmpty(),
        missingCovers = error?.missingCovers.orEmpty(),
    )
}

/** True when the PC no longer knows this device's key: the pairing is gone (section 5.4). */
internal fun SxmicFailure.isUnauthenticated(): Boolean =
    this is SxmicFailure.Server && code == SxmicErrorCode.UNAUTHENTICATED
