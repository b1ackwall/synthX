package com.v1per.synthx.data.sxmic

import java.io.IOException
import java.io.InputStream
import java.net.Proxy
import java.net.URI
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException

/** One answer from the sync listener, with the fingerprint of the certificate it came over. */
internal class SxmicHttpResponse(val status: Int, val body: ByteArray, val fingerprint: ByteArray)

/**
 * HTTPS to the sync listener with [HttpsURLConnection]: TLS 1.3 only, no proxy, no redirects, no caches, one
 * connection per request (`Connection: close`, and a fresh TLS context each time, so every request repeats the
 * pin check). Blocking: callers run it off the main thread (see [SxmicPairingService]).
 */
internal class SxmicHttpClient(
    private val connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Int = READ_TIMEOUT_MS,
) {
    /**
     * Sends one request. With [expectedFingerprint] the handshake must show exactly that certificate, else
     * [SxmicFailure.IdentityChanged] before anything is sent. Without it (only the typed route's first
     * `GET /sync/v1/pair`), any certificate is accepted and its fingerprint returned.
     */
    fun execute(
        endpoint: SxmicEndpoint,
        method: String,
        path: String,
        expectedFingerprint: ByteArray?,
        body: ByteArray? = null,
        bearer: String? = null,
    ): SxmicOutcome<SxmicHttpResponse> {
        if (body != null && body.size > MAX_BODY_BYTES) return SxmicOutcome.Failed(SxmicFailure.MalformedResponse)
        val trustManager = FingerprintTrustManager(expectedFingerprint)
        val url = URI("https", null, endpoint.host, endpoint.port, path, null, null).toURL()
        val connection = url.openConnection(Proxy.NO_PROXY) as HttpsURLConnection
        return try {
            connection.sslSocketFactory = sxmicSocketFactory(trustManager)
            connection.hostnameVerifier = FingerprintHostnameVerifier { expectedFingerprint ?: trustManager.seen }
            connection.connectTimeout = connectTimeoutMs
            connection.readTimeout = readTimeoutMs
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.requestMethod = method
            connection.setRequestProperty("Connection", "close")
            connection.setRequestProperty("Accept", "application/json")
            if (bearer != null) connection.setRequestProperty("Authorization", SxmicProtocol.bearer(bearer))
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                // No fixed-length streaming: the body is at most 16 KiB, and in streaming mode the JVM's
                // HttpURLConnection hides a 401 answer's body behind an HttpRetryException.
                connection.outputStream.use { it.write(body) }
            }
            val status = connection.responseCode
            val stream = if (status >= HTTP_ERROR_FROM) connection.errorStream else connection.inputStream
            val bytes = stream?.use(::readCapped) ?: ByteArray(0)
            val fingerprint = trustManager.seen
            when {
                bytes.size > MAX_BODY_BYTES || fingerprint == null -> SxmicOutcome.Failed(
                    SxmicFailure.MalformedResponse,
                )

                else -> SxmicOutcome.Ok(SxmicHttpResponse(status, bytes, fingerprint))
            }
        } catch (e: IOException) {
            SxmicOutcome.Failed(classify(e, trustManager))
        } finally {
            connection.disconnect()
        }
    }

    private fun classify(error: IOException, trustManager: FingerprintTrustManager): SxmicFailure = when {
        trustManager.sawDifferentCertificate() -> SxmicFailure.IdentityChanged
        error is SSLException -> SxmicFailure.TlsFailed
        else -> SxmicFailure.Unreachable
    }

    /** Reads at most one byte more than [MAX_BODY_BYTES], so an oversized answer is detected without reading it all. */
    private fun readCapped(stream: InputStream): ByteArray {
        val buffer = ByteArray(MAX_BODY_BYTES + 1)
        var total = 0
        while (total < buffer.size) {
            val read = stream.read(buffer, total, buffer.size - total)
            if (read < 0) break
            total += read
        }
        return buffer.copyOf(total)
    }

    companion object {
        /** PROTOCOL.md 4.2 and 4.4 use 3 s per address; the typed route uses the same. */
        const val CONNECT_TIMEOUT_MS = 3_000

        /** The PC's own body and first-request limits are 10 s. */
        const val READ_TIMEOUT_MS = 10_000

        /** Pairing and heartbeat bodies are at most 16 KiB each way (PROTOCOL.md 3.3). */
        const val MAX_BODY_BYTES = 16 * 1024
        private const val HTTP_ERROR_FROM = 400
    }
}
