package com.v1per.synthx.data.sxmic

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.v1per.synthx.ui.testing.TestTimeouts
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.InputStream
import java.net.InetAddress
import java.net.SocketException
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.security.auth.x500.X500Principal
import kotlin.concurrent.thread

/**
 * The sXmic transport on Android's own HttpsURLConnection and TLS stack: TLS 1.3 with the pinned certificate
 * (pairing heartbeat and an upload), and the stall watchdog cutting a blocked upload write. The server runs on
 * loopback inside the device with a self-signed key made in the Android Keystore under a test-only alias, so no
 * private key is committed and the app's own keys are never touched.
 */
@RunWith(AndroidJUnit4::class)
class SxmicTransportInstrumentedTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.device()

    private lateinit var server: SSLServerSocket
    private lateinit var certificate: X509Certificate
    private val requests = AtomicInteger()
    private val stalled = AtomicInteger()

    @Volatile private var stallUploads = false

    @Before fun setUp() {
        val keyStore = KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }
        keyStore.deleteEntry(ALIAS)
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEY_STORE).apply {
            initialize(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                    // The TLS stack signs a digest it computed itself, so the key must also allow DIGEST_NONE.
                    .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256)
                    .setCertificateSubject(X500Principal("CN=sXmic sync"))
                    .build(),
            )
        }.generateKeyPair()
        certificate = keyStore.getCertificate(ALIAS) as X509Certificate
        val keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            .apply { init(keyStore, null) }
            .keyManagers
        val context = SSLContext.getInstance("TLSv1.3").apply { init(keyManagers, null, null) }
        server =
            (
                context.serverSocketFactory.createServerSocket(
                    0,
                    BACKLOG,
                    // The address the client dials; Android's loopback default is ::1.
                    InetAddress.getByName(LOOPBACK),
                ) as SSLServerSocket
                )
                .apply { enabledProtocols = arrayOf("TLSv1.3") }
        thread(isDaemon = true, name = "sxmic-test-server") { serveAll() }
    }

    @After fun tearDown() {
        server.close()
        KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }.deleteEntry(ALIAS)
    }

    private val pairing get() = SxmicPairing(
        DEVICE_ID,
        "Test phone",
        MessageDigest.getInstance("SHA-256").digest(certificate.encoded),
        SxmicEndpoint(LOOPBACK, server.localPort),
        10,
        "FH80gxmOjqV-XKYIOMt3DefZUd_ZveZzRFcxfZhEhNk",
    )

    @Test fun theHeartbeatReachesThePinnedPcOverTls13() {
        val outcome = runBlocking { SxmicPairingService().ping(pairing) }
        assertEquals(10, (outcome as SxmicOutcome.Ok).value.heartbeatSeconds)
    }

    @Test fun aWrongPinIsRefusedBeforeAnyRequest() {
        val wrong = pairing.let {
            SxmicPairing(it.deviceId, it.deviceName, ByteArray(32), it.endpoint, 10, it.deviceKey)
        }
        val outcome = runBlocking { SxmicPairingService().ping(wrong) }
        assertEquals(SxmicFailure.IdentityChanged, (outcome as SxmicOutcome.Failed).failure)
        assertEquals(0, requests.get())
    }

    @Test fun anUploadStreamsItsBodyAndIsReceived() {
        val bytes = ByteArray(300_000) { (it * 31 + 7).toByte() }
        val song = SxmicUploadSong(checkNotNull(SxmicSongId.of(bytes)), bytes.size.toLong(), "flac")
        val outcome =
            runBlocking { SxmicSyncClient(pairing).upload(JOB_ID, song, SxmicUploadReader(song, bytes.inputStream())) }
        assertEquals(SxmicUploadState.RECEIVED, (outcome as SxmicOutcome.Ok).value)
    }

    /** The PC stops reading: the write blocks once the socket buffers fill, and the watchdog ends the call. */
    @Test fun aStalledUploadIsCutByTheWatchdog() {
        stallUploads = true
        val size = 64L * 1024 * 1024
        val song = SxmicUploadSong("ab".repeat(32), size, "flac")
        val started = System.nanoTime()
        val outcome = runBlocking {
            SxmicSyncClient(pairing, stallMs = 1_500).upload(JOB_ID, song, SxmicUploadReader(song, Zeros(size)))
        }
        val seconds = (System.nanoTime() - started) / 1e9
        assertEquals(SxmicFailure.Unreachable, (outcome as SxmicOutcome.Failed).failure)
        assertEquals(1, stalled.get())
        assertTrue("cut after the stall limit ($seconds s)", seconds < 15)
    }

    private fun serveAll() {
        while (!server.isClosed) {
            val socket = try {
                server.accept() as SSLSocket
            } catch (_: SocketException) {
                return
            }
            thread(isDaemon = true) {
                try {
                    socket.use { serve(it) }
                } catch (_: Exception) {
                    // The client went away (a refused pin or an aborted upload).
                }
            }
        }
    }

    private fun serve(socket: SSLSocket) {
        val input = socket.inputStream
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) {
            val b = input.read()
            if (b < 0) return
            head.append(b.toChar())
        }
        requests.incrementAndGet()
        val path = head.lineSequence().first().split(' ')[1]
        val length = Regex("(?i)content-length: *(\\d+)").find(head)?.groupValues?.get(1)?.toLong() ?: 0L
        if ("/songs/" in path && stallUploads) {
            stalled.incrementAndGet()
            input.skipFully(1L shl 20)
            Thread.sleep(STALL_MS)
            return
        }
        input.skipFully(length)
        val body = if ("/songs/" in
            path
        ) {
            """{"state":"received"}"""
        } else {
            """{"device_id":"$DEVICE_ID","server_time":1,"heartbeat_s":10}"""
        }
        val bytes = body.toByteArray()
        socket.outputStream.apply {
            val head = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
            write(head.toByteArray())
            write(bytes)
            flush()
        }
    }

    private fun InputStream.skipFully(count: Long) {
        val buffer = ByteArray(1 shl 16)
        var left = count
        while (left > 0) {
            val n = read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
            if (n < 0) return
            left -= n
        }
    }

    private class Zeros(private val size: Long) : InputStream() {
        private var position = 0L

        override fun read(): Int = if (position < size) 0.also { position++ } else -1

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (position >= size) return -1
            val n = minOf(len.toLong(), size - position).toInt()
            b.fill(0, off, off + n)
            position += n
            return n
        }
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val ANDROID_KEY_STORE = "AndroidKeyStore"
        const val ALIAS = "sxmic_transport_test_server"
        const val DEVICE_ID = "d_6yuQMIee0j9E"
        const val JOB_ID = "j_Hc8wT1yRe5Ua"
        const val BACKLOG = 8
        const val STALL_MS = 60_000L
    }
}
