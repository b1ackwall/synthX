package com.v1per.synthx.data.sxmic

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpRetryException
import java.net.Proxy
import java.net.Socket
import java.net.URI
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException

/** One answer from the sync listener, with the fingerprint of the certificate it came over. */
internal class SxmicHttpResponse(val status: Int, val body: ByteArray, val fingerprint: ByteArray)

/**
 * Lets another thread end a blocking call ([HttpsURLConnection] has no write timeout): [abort] interrupts the
 * thread running the call and disconnects its connection. Android closes a socket under a blocked write on
 * disconnect; the JVM's SSL socket does not, but its socket I/O ends on an interrupt. [progress] is touched
 * whenever bytes move, so a watchdog can tell a stalled upload from a slow one.
 */
internal class SxmicCallControl(private val nanoTime: () -> Long = System::nanoTime) {
    @Volatile private var connection: HttpsURLConnection? = null
    private val lock = Any()
    private var worker: Thread? = null
    private val sockets = ArrayList<Socket>(2)

    @Volatile private var lastProgress: Long = nanoTime()

    @Volatile var aborted: Boolean = false
        private set

    /** Bytes of the request body written so far (uploads only). */
    @Volatile var bytesSent: Long = 0
        private set

    fun attach(connection: HttpsURLConnection) {
        this.connection = connection
        if (aborted) connection.disconnect()
    }

    fun progress(sent: Long = bytesSent) {
        bytesSent = sent
        lastProgress = nanoTime()
    }

    fun idleMillis(): Long = (nanoTime() - lastProgress) / NANOS_PER_MILLI

    /** Records a socket of the call (the plain one first); one made after [abort] is closed at once. */
    fun track(socket: Socket) {
        val closeNow = synchronized(lock) {
            sockets += socket
            aborted
        }
        if (closeNow) closeQuietly(socket)
    }

    fun abort() {
        val open = synchronized(lock) {
            aborted = true
            worker?.interrupt()
            sockets.toList()
        }
        // The plain socket first: closing it ends a write blocked under TLS on every platform.
        open.forEach(::closeQuietly)
        connection?.disconnect()
    }

    private fun closeQuietly(socket: Socket) {
        try {
            socket.close()
        } catch (_: IOException) {
            // Already closed.
        }
    }

    /**
     * Runs [block] on the current thread as the call's worker, so [abort] can interrupt it; an interrupt [abort]
     * caused is cleared afterwards, so the pooled thread is not left interrupted.
     */
    fun <T> runAsWorker(block: () -> T): T {
        // Already aborted: the connection is closed as soon as it is attached, so the call fails at once.
        synchronized(lock) { worker = Thread.currentThread() }
        try {
            return block()
        } finally {
            synchronized(lock) {
                worker = null
                if (aborted) Thread.interrupted()
            }
        }
    }

    private companion object {
        const val NANOS_PER_MILLI = 1_000_000L
    }
}

/**
 * HTTPS to the sync listener with [HttpsURLConnection]: TLS 1.3 only, no proxy, no redirects, no caches, one
 * connection per request (`Connection: close`, and a fresh TLS context each time, so every request repeats the
 * pin check). Blocking: callers run it off the main thread, under [SxmicCallGuard] for cancellation.
 */
internal class SxmicHttpClient(
    private val connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Int = READ_TIMEOUT_MS,
) {
    /**
     * Sends one request. With [expectedFingerprint] the handshake must show exactly that certificate, else
     * [SxmicFailure.IdentityChanged] before anything is sent. Without it (only the typed route's first
     * `GET /sync/v1/pair`), any certificate is accepted and its fingerprint returned. An answer longer than
     * [maxAnswerBytes] is [SxmicFailure.MalformedResponse]. A [body] is sent as [contentType] (JSON, or `image/jpeg`
     * for a cover), buffered, so `Content-Length` is always sent; one longer than [maxBodyBytes] (16 KiB, or
     * [MAX_COVER_BYTES] for a cover) is refused before anything is sent. [readTimeoutMs] replaces the client's read
     * timeout for this call (the held ping's is longer than the PC's hold).
     */
    fun execute(
        endpoint: SxmicEndpoint,
        method: String,
        path: String,
        expectedFingerprint: ByteArray?,
        body: ByteArray? = null,
        bearer: String? = null,
        maxAnswerBytes: Int = MAX_BODY_BYTES,
        accept: String = JSON,
        control: SxmicCallControl? = null,
        contentType: String = JSON,
        maxBodyBytes: Int = MAX_BODY_BYTES,
        readTimeoutMs: Int? = null,
    ): SxmicOutcome<SxmicHttpResponse> {
        if (body != null && body.size > maxBodyBytes) return SxmicOutcome.Failed(SxmicFailure.MalformedResponse)
        val trustManager = FingerprintTrustManager(expectedFingerprint)
        val connection = open(endpoint, method, path, expectedFingerprint, trustManager, bearer, accept, control)
        if (readTimeoutMs != null) connection.readTimeout = readTimeoutMs
        control?.attach(connection)
        return try {
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", contentType)
                // No fixed-length streaming: the body is at most 256 KiB, and in streaming mode the JVM's
                // HttpURLConnection hides a 401 answer's body behind an HttpRetryException.
                connection.outputStream.use { it.write(body) }
            }
            answer(connection, trustManager, maxAnswerBytes)
        } catch (e: IOException) {
            SxmicOutcome.Failed(classify(e, trustManager))
        } finally {
            connection.disconnect()
        }
    }

    /**
     * Streams a [length]-byte body (`application/octet-stream`, fixed-length mode, so `Content-Length` is sent and
     * nothing is buffered) written by [write] to the stream it is given. [write] reports its progress to [control];
     * an exception it throws that is not an [IOException] (a changed or unreadable song) passes through after the
     * connection is closed, so the PC sees a short body and deletes its partial copy.
     *
     * A 401 arrives in two shapes: Android's connection returns the status, the JVM's throws
     * [HttpRetryException] in streaming mode; both become status 401 with an empty body.
     */
    fun upload(
        endpoint: SxmicEndpoint,
        path: String,
        expectedFingerprint: ByteArray,
        bearer: String,
        length: Long,
        control: SxmicCallControl,
        write: (OutputStream) -> Unit,
    ): SxmicOutcome<SxmicHttpResponse> {
        val trustManager = FingerprintTrustManager(expectedFingerprint)
        val connection = open(endpoint, "PUT", path, expectedFingerprint, trustManager, bearer, JSON, control)
        control.attach(connection)
        return try {
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", OCTET_STREAM)
            connection.setFixedLengthStreamingMode(length)
            connection.outputStream.use(write)
            answer(connection, trustManager, MAX_BODY_BYTES)
        } catch (e: HttpRetryException) {
            val fingerprint = trustManager.seen
            if (fingerprint == null) {
                SxmicOutcome.Failed(SxmicFailure.MalformedResponse)
            } else {
                SxmicOutcome.Ok(SxmicHttpResponse(e.responseCode(), ByteArray(0), fingerprint))
            }
        } catch (e: IOException) {
            SxmicOutcome.Failed(classify(e, trustManager))
        } finally {
            connection.disconnect()
        }
    }

    private fun open(
        endpoint: SxmicEndpoint,
        method: String,
        path: String,
        expectedFingerprint: ByteArray?,
        trustManager: FingerprintTrustManager,
        bearer: String?,
        accept: String,
        control: SxmicCallControl?,
    ): HttpsURLConnection {
        val query = path.substringAfter('?', "").ifEmpty { null }
        val url = URI("https", null, endpoint.host, endpoint.port, path.substringBefore('?'), query, null).toURL()
        val connection = url.openConnection(Proxy.NO_PROXY) as HttpsURLConnection
        connection.sslSocketFactory = sxmicSocketFactory(trustManager) { socket -> control?.track(socket) }
        connection.hostnameVerifier = FingerprintHostnameVerifier { expectedFingerprint ?: trustManager.seen }
        connection.connectTimeout = connectTimeoutMs
        connection.readTimeout = readTimeoutMs
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.requestMethod = method
        connection.setRequestProperty("Connection", "close")
        connection.setRequestProperty("Accept", accept)
        if (bearer != null) connection.setRequestProperty("Authorization", SxmicProtocol.bearer(bearer))
        return connection
    }

    private fun answer(
        connection: HttpsURLConnection,
        trustManager: FingerprintTrustManager,
        maxAnswerBytes: Int,
    ): SxmicOutcome<SxmicHttpResponse> {
        val status = connection.responseCode
        val stream = if (status >= HTTP_ERROR_FROM) connection.errorStream else connection.inputStream
        val bytes = stream?.use { readCapped(it, maxAnswerBytes) } ?: ByteArray(0)
        val fingerprint = trustManager.seen
        return when {
            bytes.size > maxAnswerBytes || fingerprint == null -> SxmicOutcome.Failed(SxmicFailure.MalformedResponse)
            else -> SxmicOutcome.Ok(SxmicHttpResponse(status, bytes, fingerprint))
        }
    }

    private fun classify(error: IOException, trustManager: FingerprintTrustManager): SxmicFailure = when {
        trustManager.sawDifferentCertificate() ->
            SxmicFailure.IdentityChanged(trustManager.seen?.let(::sxmicComputerId))

        error is SSLException -> SxmicFailure.TlsFailed

        else -> SxmicFailure.Unreachable
    }

    /** Reads at most one byte more than [cap], so an oversized answer is detected without reading it all. */
    private fun readCapped(stream: InputStream, cap: Int): ByteArray {
        val buffer = ByteArray(cap + 1)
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

        /** Every JSON body is at most 16 KiB each way (PROTOCOL.md 3.3 and 10.9). */
        const val MAX_BODY_BYTES = 16 * 1024

        /** A cover is sent as stored, at most 256 KiB (PROTOCOL.md 7.5). */
        const val MAX_COVER_BYTES = 256 * 1024

        /** The PC holds a ping up to 25 s (PROTOCOL.md 7.0); the phone waits longer than that for the answer. */
        const val PING_READ_TIMEOUT_MS = 40_000
        const val JSON = "application/json"
        const val OCTET_STREAM = "application/octet-stream"
        const val JPEG = "image/jpeg"
        private const val HTTP_ERROR_FROM = 400
    }
}
