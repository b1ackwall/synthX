package com.v1per.synthx.data.sxmic

import android.annotation.SuppressLint
import java.net.InetAddress
import java.net.Socket
import java.net.SocketException
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509ExtendedTrustManager

/** The only TLS version the sync listener speaks (PROTOCOL.md P1, built so). */
internal const val SXMIC_TLS_PROTOCOL = "TLSv1.3"

/**
 * Trusts exactly one server certificate: the leaf whose SHA-256 (of its DER encoding) equals [expected]. The
 * system and user CA stores, the chain, dates and names play no part (PROTOCOL.md 2.4).
 *
 * With [expected] null (only the typed route's first request, `GET /sync/v1/pair`, which carries no secret) it
 * accepts the handshake and records the fingerprint in [seen]; the caller then pins that value for the pairing
 * request, so the proof is bound to it.
 */
// A pinning trust manager is the protocol's design: the PC's certificate is self-signed and is trusted only by
// its whole-certificate fingerprint, which Network Security Config cannot express.
@SuppressLint("CustomX509TrustManager")
internal class FingerprintTrustManager(private val expected: ByteArray?) : X509ExtendedTrustManager() {
    @Volatile
    var seen: ByteArray? = null
        private set

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        val leaf = chain?.firstOrNull() ?: throw CertificateException("The server sent no certificate")
        val fingerprint = SxmicProtocol.sha256(leaf.encoded)
        seen = fingerprint
        if (expected != null && !SxmicProtocol.constantTimeEquals(fingerprint, expected)) {
            throw CertificateException("The server certificate does not match the pinned fingerprint")
        }
    }

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) =
        checkServerTrusted(chain, authType)

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) =
        checkServerTrusted(chain, authType)

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?): Unit =
        throw CertificateException("The sync client never accepts client certificates")

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?): Unit =
        throw CertificateException("The sync client never accepts client certificates")

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?): Unit =
        throw CertificateException("The sync client never accepts client certificates")

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

    /** True when a certificate was seen and it is not [expected]. */
    fun sawDifferentCertificate(): Boolean {
        val fingerprint = seen ?: return false
        return expected != null && !SxmicProtocol.constantTimeEquals(fingerprint, expected)
    }
}

/**
 * Replaces hostname verification with the same pin check (the PC's certificate names only `sxmic.invalid` and
 * no IP address, and the phone connects by IP). [expected] is read at verification time, so the typed route's
 * first request can verify against the fingerprint its trust manager just recorded.
 */
internal class FingerprintHostnameVerifier(private val expected: () -> ByteArray?) : HostnameVerifier {
    override fun verify(hostname: String?, session: SSLSession?): Boolean {
        val pinned = expected() ?: return false
        val leaf = try {
            session?.peerCertificates?.firstOrNull() ?: return false
        } catch (_: SSLException) {
            return false
        }
        return SxmicProtocol.constantTimeEquals(SxmicProtocol.sha256(leaf.encoded), pinned)
    }
}

/** A fresh TLS 1.3 context for one connection, so no TLS session is resumed past [trustManager]. */
internal fun sxmicSocketFactory(
    trustManager: FingerprintTrustManager,
    onSocket: (Socket) -> Unit = {},
): SSLSocketFactory {
    val context = SSLContext.getInstance(SXMIC_TLS_PROTOCOL)
    context.init(null, arrayOf(trustManager), SecureRandom())
    return Tls13OnlySocketFactory(context.socketFactory, onSocket)
}

/**
 * Enables only TLS 1.3 on every socket it makes; a non-TLS socket is refused. Every socket it sees, the plain one
 * under TLS included, goes to [onSocket], so a stalled call can be ended by closing it.
 */
internal class Tls13OnlySocketFactory(
    private val delegate: SSLSocketFactory,
    private val onSocket: (Socket) -> Unit = {},
) : SSLSocketFactory() {
    override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites

    override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

    override fun createSocket(socket: Socket?, host: String?, port: Int, autoClose: Boolean): Socket {
        socket?.let {
            // With packet delaying a call's last small packet waits about 40 ms for the PC's acknowledgement.
            it.tcpNoDelay = true
            onSocket(it)
        }
        return restrict(delegate.createSocket(socket, host, port, autoClose))
    }

    override fun createSocket(host: String?, port: Int): Socket = restrict(delegate.createSocket(host, port))

    override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
        restrict(delegate.createSocket(host, port, localHost, localPort))

    override fun createSocket(host: InetAddress?, port: Int): Socket = restrict(delegate.createSocket(host, port))

    override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
        restrict(delegate.createSocket(address, port, localAddress, localPort))

    /**
     * Refused the way SocketFactory's default refuses it (a SocketException caused by UnsupportedOperationException),
     * so the connection connects a plain socket itself and layers TLS over it above. That plain socket can be closed
     * under a blocked write; the JVM's own unconnected TLS socket cannot.
     */
    override fun createSocket(): Socket =
        throw SocketException("Unconnected sockets are not used").apply { initCause(UnsupportedOperationException()) }

    private fun restrict(socket: Socket): Socket {
        onSocket(socket)
        val tls = socket as? SSLSocket ?: run {
            socket.close()
            throw SSLException("The sync connection must be a TLS socket")
        }
        tls.enabledProtocols = arrayOf(SXMIC_TLS_PROTOCOL)
        return tls
    }
}
