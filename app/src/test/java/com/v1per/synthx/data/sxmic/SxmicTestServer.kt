package com.v1per.synthx.data.sxmic

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.nio.file.Files
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

/**
 * A throwaway server certificate shaped like sXmic's (ECDSA P-256, self-signed, `CN=sXmic sync`, the only name
 * `DNS:sxmic.invalid`), made at test time with the running JDK's keytool in a temporary folder, so no private key
 * is ever committed.
 */
internal class SxmicTestCertificate private constructor(
    val serverContext: SSLContext,
    val certificate: X509Certificate,
) {
    val fingerprint: ByteArray get() = SxmicProtocol.sha256(certificate.encoded)

    companion object {
        private const val PASSWORD = "throwaway"

        fun generate(): SxmicTestCertificate {
            val directory = Files.createTempDirectory("sxmic-test-cert").toFile()
            try {
                val store = File(directory, "server.p12")
                val keytool = File(System.getProperty("java.home"), "bin/keytool")
                val process = ProcessBuilder(
                    keytool.path, "-genkeypair", "-alias", "sync", "-keyalg", "EC", "-groupname", "secp256r1",
                    "-sigalg", "SHA256withECDSA", "-dname", "CN=sXmic sync", "-ext", "SAN=dns:sxmic.invalid",
                    "-validity", "3650", "-keystore", store.path, "-storetype", "PKCS12",
                    "-storepass", PASSWORD, "-keypass", PASSWORD,
                ).redirectErrorStream(true).start()
                val output = process.inputStream.bufferedReader().readText()
                check(process.waitFor() == 0) { "keytool failed: $output" }
                val keyStore = KeyStore.getInstance("PKCS12")
                store.inputStream().use { keyStore.load(it, PASSWORD.toCharArray()) }
                val keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
                    .apply { init(keyStore, PASSWORD.toCharArray()) }
                    .keyManagers
                val context = SSLContext.getInstance("TLS").apply { init(keyManagers, null, null) }
                return SxmicTestCertificate(context, keyStore.getCertificate("sync") as X509Certificate)
            } finally {
                directory.deleteRecursively()
            }
        }
    }
}

/**
 * A minimal HTTPS/1.1 server on loopback for the client tests. Connection n presents certificates[n] (the last one
 * repeats), speaks only [protocols], records every request it fully received in [requests], answers with
 * [handler] and closes the connection.
 *
 * Bodies are streamed: only the first [KEEP_BYTES] are kept as text, while the size and SHA-256 cover all of it, so
 * multi-gigabyte uploads cost no memory. [early] may answer from the request line and headers alone, before the
 * body is read (as sXmic does for `verified` or `size_mismatch`); a response with [Response.stallAfter] reads that
 * many body bytes and then stops reading without answering, until the client gives up.
 */
internal class SxmicTestServer(
    private val certificates: List<SxmicTestCertificate>,
    private val protocols: Array<String> = arrayOf("TLSv1.3"),
    private val early: (Request) -> Response? = { null },
    private val handler: (Request, SxmicTestCertificate) -> Response,
) : AutoCloseable {
    data class Request(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: String,
        val bodyBytes: Long = 0,
        val sha256: String = "",
    )

    data class Response(
        val status: Int,
        val body: String = "",
        val binary: ByteArray? = null,
        val stallAfter: Long? = null,
    )

    private val server = ServerSocket(0, BACKLOG, InetAddress.getLoopbackAddress())
    private val connections = AtomicInteger()
    val requests: MutableList<Request> = CopyOnWriteArrayList()

    /** Connections that stalled on purpose ([Response.stallAfter]). */
    val stalled = AtomicInteger()
    val port: Int get() = server.localPort
    val endpoint: SxmicEndpoint get() = SxmicEndpoint("127.0.0.1", port)

    private val acceptor = thread(isDaemon = true, name = "sxmic-test-server") {
        while (!server.isClosed) {
            val raw = try {
                server.accept()
            } catch (_: SocketException) {
                break
            }
            val certificate = certificates[minOf(connections.getAndIncrement(), certificates.lastIndex)]
            raw.use {
                try {
                    val tls = certificate.serverContext.socketFactory
                        .createSocket(raw, raw.inetAddress.hostAddress, raw.port, true) as SSLSocket
                    tls.useClientMode = false
                    tls.enabledProtocols = protocols
                    tls.soTimeout = SOCKET_TIMEOUT_MS
                    tls.use { serve(it, certificate) }
                } catch (_: IOException) {
                    // A refused handshake or a client that went away: nothing was received.
                }
            }
        }
    }

    private fun serve(socket: SSLSocket, certificate: SxmicTestCertificate) {
        socket.startHandshake()
        val input = socket.inputStream
        val lines = (readHead(input) ?: return).split("\r\n")
        val (method, path) = lines.first().split(" ").let { it[0] to it[1] }
        val headers = lines.drop(1).filter { ':' in it }.associate { line ->
            line.substringBefore(':').trim().lowercase() to line.substringAfter(':').trim()
        }
        val length = headers["content-length"]?.toLong() ?: 0L
        val head = Request(method, path, headers, "")
        early(head)?.let { response ->
            if (response.stallAfter != null) {
                stall(input, response.stallAfter)
                return
            }
            requests += head
            answer(socket, response)
            // Reads the rest of the body, so closing does not reset a connection the client still writes to.
            drain(input, length)
            return
        }
        val digest = MessageDigest.getInstance("SHA-256")
        val kept = ByteArrayOutputStream()
        val buffer = ByteArray(BUFFER_BYTES)
        var read = 0L
        while (read < length) {
            val n = input.read(buffer, 0, minOf(buffer.size.toLong(), length - read).toInt())
            if (n < 0) return
            digest.update(buffer, 0, n)
            if (kept.size() < KEEP_BYTES) kept.write(buffer, 0, minOf(n, KEEP_BYTES - kept.size()))
            read += n
        }
        val request = head.copy(
            body = kept.toString(Charsets.UTF_8.name()),
            bodyBytes = read,
            sha256 = digest.digest().joinToString("") { "%02x".format(it) },
        )
        requests += request
        answer(socket, handler(request, certificate))
    }

    private fun drain(input: InputStream, length: Long) {
        val buffer = ByteArray(BUFFER_BYTES)
        var read = 0L
        try {
            while (read < length) {
                val n = input.read(buffer, 0, minOf(buffer.size.toLong(), length - read).toInt())
                if (n < 0) return
                read += n
            }
        } catch (_: IOException) {
            // The client closed first.
        }
    }

    /** Reads [bytes] of the body, then stops reading and sends nothing until the client closes the connection. */
    private fun stall(input: InputStream, bytes: Long) {
        val buffer = ByteArray(BUFFER_BYTES)
        var read = 0L
        while (read < bytes) {
            val n = input.read(buffer, 0, minOf(buffer.size.toLong(), bytes - read).toInt())
            if (n < 0) return
            read += n
        }
        stalled.incrementAndGet()
        val deadline = System.nanoTime() + STALL_LIMIT_NS
        while (!server.isClosed && System.nanoTime() < deadline) Thread.sleep(STALL_POLL_MS)
    }

    private fun answer(socket: SSLSocket, response: Response) {
        val bytes = response.binary ?: response.body.toByteArray(Charsets.UTF_8)
        val type = if (response.binary != null) "application/octet-stream" else "application/json"
        val headBytes = (
            "HTTP/1.1 ${response.status} X\r\nContent-Type: $type\r\n" +
                "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
            ).toByteArray(Charsets.US_ASCII)
        socket.outputStream.apply {
            write(headBytes)
            write(bytes)
            flush()
        }
    }

    private fun readHead(input: InputStream): String? {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return null
            out.write(b)
            val bytes = out.toByteArray()
            val size = bytes.size
            if (size >= 4 && bytes[size - 4] == CR && bytes[size - 3] == LF && bytes[size - 2] == CR &&
                bytes[size - 1] == LF
            ) {
                return String(bytes, 0, size - 4, Charsets.US_ASCII)
            }
        }
    }

    override fun close() {
        server.close()
        acceptor.join(JOIN_TIMEOUT_MS)
    }

    private companion object {
        const val BACKLOG = 16
        const val KEEP_BYTES = 64 * 1024
        const val BUFFER_BYTES = 64 * 1024
        const val STALL_LIMIT_NS = 30_000_000_000L
        const val STALL_POLL_MS = 50L
        const val SOCKET_TIMEOUT_MS = 10_000
        const val JOIN_TIMEOUT_MS = 5_000L
        const val CR = '\r'.code.toByte()
        const val LF = '\n'.code.toByte()
    }
}
