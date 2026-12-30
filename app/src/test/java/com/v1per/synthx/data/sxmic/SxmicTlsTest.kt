package com.v1per.synthx.data.sxmic

import java.net.Socket
import com.v1per.synthx.ui.testing.TestTimeouts
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import java.lang.reflect.Proxy
import java.net.ServerSocket
import java.security.cert.Certificate
import java.security.cert.CertificateException
import javax.net.ssl.SSLSession
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The client against real TLS on the JVM: a loopback server with sXmic-shaped throwaway certificates
 * ([SxmicTestServer]). The client is the production [SxmicHttpClient] and [SxmicPairingService].
 */
class SxmicTlsTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm()

    private val client = SxmicHttpClient()
    private val service = SxmicPairingService(client)

    @Test fun theRightPinIsAcceptedAndTheRequestArrives() = withServer(listOf(certA)) { server ->
        val outcome = client.execute(
            server.endpoint,
            "POST",
            "/sync/v1/ping",
            certA.fingerprint,
            "{}".toByteArray(),
            "key",
        )
        val response = assertIs<SxmicOutcome.Ok<SxmicHttpResponse>>(outcome).value
        assertEquals(200, response.status)
        assertContentEquals(certA.fingerprint, response.fingerprint)
        assertEquals(1, server.requests.size)
        assertEquals("Bearer key", server.requests.single().headers["authorization"])
        assertEquals("close", server.requests.single().headers["connection"])
    }

    @Test fun aWrongPinIsRefusedBeforeAnyRequestIsSent() = withServer(listOf(certA)) { server ->
        val outcome = client.execute(
            server.endpoint,
            "POST",
            "/sync/v1/ping",
            certB.fingerprint,
            "{}".toByteArray(),
            "key",
        )
        assertEquals(
            SxmicFailure.IdentityChanged(sxmicComputerId(certA.fingerprint)),
            assertIs<SxmicOutcome.Failed>(outcome).failure,
        )
        assertTrue(server.requests.isEmpty(), "no request may reach a server with the wrong certificate")
    }

    @Test fun theFirstContactRecordsTheCertificateItSaw() = withServer(listOf(certA)) { server ->
        val outcome = client.execute(server.endpoint, "GET", "/sync/v1/pair", expectedFingerprint = null)
        assertContentEquals(certA.fingerprint, assertIs<SxmicOutcome.Ok<SxmicHttpResponse>>(outcome).value.fingerprint)
    }

    @Test fun aServerOfferingOnlyTls12IsRefusedBeforeAnyRequest() = withServer(
        listOf(certA),
        arrayOf("TLSv1.2"),
    ) { server ->
        val outcome = client.execute(
            server.endpoint,
            "POST",
            "/sync/v1/ping",
            certA.fingerprint,
            "{}".toByteArray(),
            "key",
        )
        assertEquals(SxmicFailure.TlsFailed, assertIs<SxmicOutcome.Failed>(outcome).failure)
        assertTrue(server.requests.isEmpty())
    }

    @Test fun anOversizedAnswerIsRefused() = withServer(listOf(certA), handler = { _, _ ->
        SxmicTestServer.Response(200, "x".repeat(SxmicHttpClient.MAX_BODY_BYTES + 1))
    }) { server ->
        val outcome = client.execute(server.endpoint, "GET", "/sync/v1/pair", null)
        assertEquals(SxmicFailure.MalformedResponse, assertIs<SxmicOutcome.Failed>(outcome).failure)
    }

    @Test fun aClosedPortIsUnreachable() {
        val port = ServerSocket(0).use { it.localPort }
        val outcome = client.execute(SxmicEndpoint("127.0.0.1", port), "GET", "/sync/v1/pair", null)
        assertEquals(SxmicFailure.Unreachable, assertIs<SxmicOutcome.Failed>(outcome).failure)
    }

    @Test fun typedPairingSucceedsAndBindsTheProofToTheCertificate() =
        withServer(listOf(certA), handler = fakePc()) { server ->
            val outcome = runBlocking { service.pair(server.endpoint, CODE, "Test phone", "debug") }
            val result = assertIs<SxmicOutcome.Ok<SxmicPairingResult>>(outcome).value
            assertEquals(DEVICE_ID, result.deviceId)
            assertEquals(DEVICE_KEY, result.deviceKey)
            assertContentEquals(certA.fingerprint, result.fingerprint)
            assertEquals(listOf("GET", "POST"), server.requests.map { it.method })
        }

    @Test fun aCertificateChangeBetweenTheTwoPairingRequestsStopsBeforeThePost() =
        withServer(listOf(certA, certB), handler = fakePc()) { server ->
            val outcome = runBlocking { service.pair(server.endpoint, CODE, "Test phone", "debug") }
            assertEquals(SxmicFailure.IdentityChangedDuringPairing, assertIs<SxmicOutcome.Failed>(outcome).failure)
            assertEquals(
                listOf("GET"),
                server.requests.map {
                    it.method
                },
                "the proof must never reach another certificate",
            )
        }

    @Test fun aConfirmationThatDoesNotCheckOutFailsThePairing() =
        withServer(listOf(certA), handler = fakePc(forgeConfirm = true)) { server ->
            val outcome = runBlocking { service.pair(server.endpoint, CODE, "Test phone", "debug") }
            assertEquals(SxmicFailure.ConfirmationFailed, assertIs<SxmicOutcome.Failed>(outcome).failure)
        }

    @Test fun aWrongCodeGetsThePcsRefusal() = withServer(listOf(certA), handler = fakePc()) { server ->
        val outcome = runBlocking { service.pair(server.endpoint, "22222222", "Test phone", "debug") }
        val failure = assertIs<SxmicFailure.Server>(assertIs<SxmicOutcome.Failed>(outcome).failure)
        assertEquals(SxmicErrorCode.PAIRING_INVALID, failure.code)
        assertEquals(403, failure.httpStatus)
    }

    @Test fun aRemovedKeyGets401OnThePing() = withServer(listOf(certA), handler = { _, _ ->
        SxmicTestServer.Response(401, """{"error":{"code":"unauthenticated","message":"x","retryable":false}}""")
    }) { server ->
        val pairing = SxmicPairing(DEVICE_ID, "Test phone", certA.fingerprint, server.endpoint, 10, DEVICE_KEY)
        val failure =
            assertIs<SxmicFailure.Server>(assertIs<SxmicOutcome.Failed>(runBlocking { service.ping(pairing) }).failure)
        assertEquals(SxmicErrorCode.UNAUTHENTICATED, failure.code)
    }

    private fun saved(server: SxmicTestServer, certificate: SxmicTestCertificate = certA) =
        SxmicPairing(DEVICE_ID, "Test phone", certificate.fingerprint, server.endpoint, 10, DEVICE_KEY)

    private fun refusal(status: Int, code: String) =
        SxmicTestServer.Response(status, """{"error":{"code":"$code","message":"x","retryable":false}}""")

    /** Any HTTP answer names the computer (PROTOCOL.md 5.4), here "no code is shown", and no key is sent for it. */
    @Test fun whoAnswersIsAskedWithoutAKeyAndAnyAnswerCounts() =
        withServer(listOf(certA), handler = { _, _ -> refusal(404, "pairing_expired") }) { server ->
            val anyone = runBlocking { service.identify(server.endpoint, pinned = null) }
            assertContentEquals(certA.fingerprint, assertIs<SxmicOutcome.Ok<ByteArray>>(anyone).value)
            val pinned = runBlocking { service.identify(server.endpoint, certA.fingerprint) }
            assertIs<SxmicOutcome.Ok<ByteArray>>(pinned)
            val other = runBlocking { service.identify(server.endpoint, certB.fingerprint) }
            assertEquals(
                SxmicFailure.IdentityChanged(sxmicComputerId(certA.fingerprint)),
                assertIs<SxmicOutcome.Failed>(other).failure,
            )
            assertEquals(listOf("/sync/v1/pair", "/sync/v1/pair"), server.requests.map { it.path })
            assertTrue(server.requests.none { "authorization" in it.headers })
        }

    @Test fun aKnownKeyIsToldFromARejectedOneWithoutAPing() {
        withServer(listOf(certA), handler = { _, _ -> refusal(404, "not_found") }) { server ->
            assertIs<SxmicOutcome.Ok<Unit>>(runBlocking { service.checkKey(saved(server)) })
            val asked = server.requests.single()
            assertEquals("GET", asked.method)
            assertFalse(asked.path.endsWith("/ping"), "a ping may be held for 25 s")
            assertEquals("Bearer $DEVICE_KEY", asked.headers["authorization"])
        }
        withServer(listOf(certA), handler = { _, _ -> refusal(401, "unauthenticated") }) { server ->
            val answer = runBlocking { service.checkKey(saved(server)) }
            assertTrue(assertIs<SxmicOutcome.Failed>(answer).failure.isUnauthenticated())
        }
    }

    @Test fun unpairingAsksTheComputerToRemoveThisPhone() {
        withServer(listOf(certA), handler = { _, _ -> SxmicTestServer.Response(204) }) { server ->
            assertIs<SxmicOutcome.Ok<Unit>>(runBlocking { service.unpair(saved(server)) })
            val asked = server.requests.single()
            assertEquals("DELETE /sync/v1/client", "${asked.method} ${asked.path}")
            assertEquals("Bearer $DEVICE_KEY", asked.headers["authorization"])
            assertIs<SxmicOutcome.Failed>(runBlocking { service.unpair(saved(server, certB)) })
            assertEquals(1, server.requests.size, "another certificate never gets the key")
        }
        withServer(listOf(certA), handler = { _, _ -> refusal(404, "not_found") }) { server ->
            assertIs<SxmicOutcome.Failed>(runBlocking { service.unpair(saved(server)) }, "an older sXmic")
        }
    }

    @Test fun theComputersNameComesWithThePairingAndEveryPing() = withServer(listOf(certA), handler = { _, _ ->
        SxmicTestServer.Response(
            200,
            """{"device_id":"$DEVICE_ID","server_time":1,"heartbeat_s":10,"computer_name":" Example\u0007 PC ","later":1}""",
        )
    }) { server ->
        val answer = assertIs<SxmicOutcome.Ok<SxmicPing>>(runBlocking { service.ping(saved(server)) }).value
        assertEquals("Example PC", answer.computerName)
    }

    @Test fun aNameThatCannotBeShownIsNone() {
        assertEquals(null, sxmicComputerName(null))
        assertEquals(null, sxmicComputerName(" \u200B\n "))
        assertEquals("Example", sxmicComputerName("\u202EExa\u0000mple"))
        assertEquals(40, sxmicComputerName("x".repeat(90))?.length)
    }

    @Test fun theTrustManagerAcceptsOnlyThePinnedLeaf() {
        FingerprintTrustManager(certA.fingerprint).checkServerTrusted(arrayOf(certA.certificate), "ECDHE_ECDSA")
        val pinnedToB = FingerprintTrustManager(certB.fingerprint)
        assertFailsWith<CertificateException> {
            pinnedToB.checkServerTrusted(arrayOf(certA.certificate), "ECDHE_ECDSA")
        }
        assertTrue(pinnedToB.sawDifferentCertificate())
        assertFailsWith<CertificateException> { pinnedToB.checkServerTrusted(emptyArray(), "ECDHE_ECDSA") }
        assertFailsWith<CertificateException> {
            pinnedToB.checkClientTrusted(arrayOf(certB.certificate), "ECDHE_ECDSA")
        }
        val recording = FingerprintTrustManager(null)
        recording.checkServerTrusted(arrayOf(certB.certificate), "ECDHE_ECDSA")
        assertContentEquals(certB.fingerprint, recording.seen)
        assertFalse(recording.sawDifferentCertificate())
    }

    @Test fun theHostnameVerifierChecksThePinNotTheName() {
        val sessionWithA = session(certA.certificate)
        assertTrue(FingerprintHostnameVerifier { certA.fingerprint }.verify("127.0.0.1", sessionWithA))
        assertFalse(FingerprintHostnameVerifier { certB.fingerprint }.verify("sxmic.invalid", sessionWithA))
        assertFalse(FingerprintHostnameVerifier { null }.verify("127.0.0.1", sessionWithA))
        assertFalse(FingerprintHostnameVerifier { certA.fingerprint }.verify("127.0.0.1", null))
    }

    private fun session(leaf: Certificate): SSLSession = Proxy.newProxyInstance(
        SSLSession::class.java.classLoader,
        arrayOf(SSLSession::class.java),
    ) { _, method, _ -> if (method.name == "getPeerCertificates") arrayOf(leaf) else null } as SSLSession

    /** Answers like sXmic for the code [CODE]: the session, then a pairing checked against its own fingerprint. */
    private fun fakePc(
        forgeConfirm: Boolean = false,
    ): (SxmicTestServer.Request, SxmicTestCertificate) -> SxmicTestServer.Response = { request, certificate ->
        when (request.method) {
            "GET" -> SxmicTestServer.Response(200, """{"session":"$SESSION"}""")

            else -> {
                val body = SxmicJson.decodeFromString(PairRequest.serializer(), request.body)
                val key = SxmicProtocol.codeKey(CODE, SESSION)
                val ownFingerprint = SxmicProtocol.b64url(certificate.fingerprint)
                val expected = SxmicProtocol.proof(key, "code", SESSION, body.nonce, ownFingerprint)
                if (expected != body.proof) {
                    SxmicTestServer.Response(
                        403,
                        """{"error":{"code":"pairing_invalid","message":"no","retryable":false}}""",
                    )
                } else {
                    val confirm = if (forgeConfirm) {
                        SxmicProtocol.confirm(ByteArray(32), "code", SESSION, body.nonce, ownFingerprint, DEVICE_ID)
                    } else {
                        SxmicProtocol.confirm(key, "code", SESSION, body.nonce, ownFingerprint, DEVICE_ID)
                    }
                    SxmicTestServer.Response(
                        201,
                        """{"device_id":"$DEVICE_ID","device_key":"$DEVICE_KEY","confirm":"$confirm","heartbeat_s":10}""",
                    )
                }
            }
        }
    }

    private fun withServer(
        certificates: List<SxmicTestCertificate>,
        protocols: Array<String> = arrayOf("TLSv1.3"),
        handler: (SxmicTestServer.Request, SxmicTestCertificate) -> SxmicTestServer.Response = { _, _ ->
            SxmicTestServer.Response(200, """{"device_id":"$DEVICE_ID","server_time":1,"heartbeat_s":10}""")
        },
        block: (SxmicTestServer) -> Unit,
    ) {
        SxmicTestServer(certificates, protocols, handler = handler).use(block)
    }

    private companion object {
        val certA: SxmicTestCertificate by lazy { SxmicTestCertificate.generate() }
        val certB: SxmicTestCertificate by lazy { SxmicTestCertificate.generate() }
        const val CODE = "7KQM4ZPX"
        const val SESSION = "WhfA_-4LXlUQ"
        const val DEVICE_ID = "d_6yuQMIee0j9E"
        const val DEVICE_KEY = "FH80gxmOjqV-XKYIOMt3DefZUd_ZveZzRFcxfZhEhNk"
    }

    /** Packet delaying would hold back the last small packet of a call until the PC's delayed acknowledgement. */
    @Test fun thePlainSocketUnderTlsSendsAtOnce() = withServer(listOf(certA)) { server ->
        val seen = mutableListOf<Boolean>()
        val factory = sxmicSocketFactory(FingerprintTrustManager(certA.fingerprint)) { seen += it.tcpNoDelay }
        Socket(server.endpoint.host, server.endpoint.port).use { plain ->
            assertFalse(plain.tcpNoDelay, "the platform's default")
            factory.createSocket(plain, server.endpoint.host, server.endpoint.port, true).close()
        }
        assertTrue(seen.first(), "before anything is sent")
    }
}
