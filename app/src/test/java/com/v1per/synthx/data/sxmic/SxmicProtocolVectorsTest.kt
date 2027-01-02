package com.v1per.synthx.data.sxmic

import com.v1per.synthx.ui.testing.TestTimeouts
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Reproduces sXmic's test vectors (test resources sxmic/test-vectors.json, see the README there) byte for byte:
 * code normalisation, the PBKDF2 key, the proof and confirm messages and MACs, the man-in-the-middle proof, the
 * bearer header, the pairing and heartbeat examples, and the announcement on the network.
 */
class SxmicProtocolVectorsTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm()

    private val vectors: JsonObject = Json.parseToJsonElement(
        checkNotNull(javaClass.getResource("/sxmic/test-vectors.json")) {
            "sxmic/test-vectors.json is missing"
        }.readText(),
    ).jsonObject
    private val pairing = vectors.obj("pairing")
    private val code = pairing.obj("code")
    private val session = pairing.str("session_id")
    private val nonce = pairing.str("nonce")
    private val fingerprint = pairing.str("fingerprint")
    private val deviceId = pairing.str("device_id")

    @Test fun everyTypedFormNormalisesToTheCode() {
        val typed = code.array("typed_forms").map { it.jsonPrimitive.content }
        assertTrue(typed.size >= 5)
        typed.forEach { form ->
            assertEquals(code.str("normalised"), SxmicProtocol.normaliseCode(form), "form \"$form\"")
        }
        assertEquals(code.str("normalised"), SxmicProtocol.normaliseCode(code.str("display")))
    }

    @Test fun everyRejectedFormIsNotACode() {
        val rejected = code.array("rejected_forms").map { it.jsonPrimitive.content }
        assertTrue(rejected.size >= 8)
        rejected.forEach { form -> assertNull(SxmicProtocol.normaliseCode(form), "form \"$form\"") }
    }

    @Test fun unicodeDashesAndSpacesAreSeparators() {
        val expected = code.str("normalised")
        for (dash in SxmicProtocol.CODE_SEPARATORS) {
            assertEquals(expected, SxmicProtocol.normaliseCode("7kqm${dash}4zpx"), "separator U+%04X".format(dash.code))
        }
        assertEquals(expected, SxmicProtocol.normaliseCode(" 7KQM \t4ZPX\n"))
        assertNull(SxmicProtocol.normaliseCode("7KQM_4ZPX"))
        assertNull(SxmicProtocol.normaliseCode("7KQM.4ZPX"))
    }

    @Test fun theStretchedCodeKeyMatches() {
        val key = SxmicProtocol.codeKey(code.str("normalised"), session)
        assertEquals(code.str("key_hex"), key.toHex())
        assertEquals(pairing.obj("routes").obj("code").str("key_hex"), key.toHex())
    }

    @Test fun theProofAndConfirmMessagesAreTheExactBytes() {
        assertEquals(
            pairing.str("proof_message_code"),
            SxmicProtocol.proofMessage(SxmicProtocol.ROUTE_CODE, session, nonce, fingerprint),
        )
        assertEquals(
            pairing.str("confirm_message_code"),
            SxmicProtocol.confirmMessage(SxmicProtocol.ROUTE_CODE, session, nonce, fingerprint, deviceId),
        )
    }

    @Test fun theCodeRouteProofAndConfirmMatch() {
        val route = pairing.obj("routes").obj("code")
        val key = route.str("key_hex").hexToBytes()
        assertEquals(route.str("proof"), SxmicProtocol.proof(key, "code", session, nonce, fingerprint))
        assertEquals(route.str("confirm"), SxmicProtocol.confirm(key, "code", session, nonce, fingerprint, deviceId))
        assertTrue(
            SxmicProtocol.verifyConfirm(key, "code", session, nonce, fingerprint, deviceId, route.str("confirm")),
        )
    }

    @Test fun theAnnouncementNamesTheComputerAndItsAddresses() {
        val announced = vectors.obj("announcement")
        val txt = announced.obj("txt").mapValues { it.value.jsonPrimitive.content }
        val addresses = announced.array("addresses").map { it.jsonPrimitive.content }
        val port = announced.str("port").toInt()
        val found = SxmicAnnouncement.read(txt, addresses, port)
        assertEquals(SxmicFoundComputer(announced.str("id"), addresses.map { SxmicEndpoint(it, port) }), found)
        assertEquals("${SxmicAnnouncement.SERVICE_TYPE}.local.", announced.str("type"))
        val certificate = checkNotNull(SxmicProtocol.decodeB64url(fingerprint, SxmicProtocol.KEY_BYTES))
        val saved = SxmicPairing(deviceId, "Test phone", certificate, SxmicEndpoint("192.168.50.20", port), 10, "key")
        assertEquals(announced.str("id"), SxmicComputer(saved).shortId)
    }

    @Test fun aManInTheMiddlesFingerprintGivesTheVectorsRefusedProof() {
        val mitm = pairing.obj("mitm")
        val key = code.str("key_hex").hexToBytes()
        val proof = SxmicProtocol.proof(key, "code", session, nonce, mitm.str("fingerprint_seen"))
        assertEquals(mitm.str("proof_code_route"), proof)
        assertNotEquals(pairing.obj("routes").obj("code").str("proof"), proof)
    }

    @Test fun aWrongOrTamperedConfirmationIsRefused() {
        val key = code.str("key_hex").hexToBytes()
        val good = pairing.obj("routes").obj("code").str("confirm")
        val flipped = (if (good[0] == 'A') "B" else "A") + good.substring(1)
        assertFalse(SxmicProtocol.verifyConfirm(key, "code", session, nonce, fingerprint, deviceId, flipped))
        assertFalse(SxmicProtocol.verifyConfirm(key, "code", session, nonce, fingerprint, "d_other", good))
        assertFalse(SxmicProtocol.verifyConfirm(key, "code", session, nonce, fingerprint, deviceId, "$good="))
        assertFalse(SxmicProtocol.verifyConfirm(key, "code", session, nonce, fingerprint, deviceId, ""))
        val mitmFingerprint = pairing.obj("mitm").str("fingerprint_seen")
        assertFalse(SxmicProtocol.verifyConfirm(key, "code", session, nonce, mitmFingerprint, deviceId, good))
    }

    @Test fun theBearerHeaderAndKeyHashMatch() {
        val deviceKey = pairing.str("device_key")
        assertEquals(vectors.obj("auth").str("header"), SxmicProtocol.bearer(deviceKey))
        val keyBytes = checkNotNull(SxmicProtocol.decodeB64url(deviceKey, SxmicProtocol.KEY_BYTES))
        assertEquals(pairing.str("device_key_sha256"), SxmicProtocol.sha256(keyBytes).toHex())
    }

    @Test fun thePairRequestEncodesToTheExampleBodyByteForByte() {
        val example = example("pair")
        val bodyText = example.obj("request").str("body_text")
        val request = SxmicJson.decodeFromString(PairRequest.serializer(), bodyText)
        assertEquals(bodyText, SxmicJson.encodeToString(PairRequest.serializer(), request))
        val built = PairRequest(
            session = session,
            route = SxmicProtocol.ROUTE_CODE,
            nonce = nonce,
            proof = SxmicProtocol.proof(code.str("key_hex").hexToBytes(), "code", session, nonce, fingerprint),
            name = "Example phone",
            build = "debug",
        )
        assertEquals(bodyText, SxmicJson.encodeToString(PairRequest.serializer(), built))
    }

    @Test fun thePairingAndHeartbeatAnswersParse() {
        val sessionBody = example("pair_session").obj("response").obj("body").toString()
        assertEquals(session, SxmicJson.decodeFromString(PairSessionResponse.serializer(), sessionBody).session)

        val pairBody = example("pair").obj("response").obj("body").toString()
        val paired = SxmicJson.decodeFromString(PairResponse.serializer(), pairBody)
        assertEquals(deviceId, paired.deviceId)
        assertEquals(pairing.str("device_key"), paired.deviceKey)
        assertEquals(10, paired.heartbeatSeconds)
        assertTrue(
            SxmicProtocol.verifyConfirm(
                code.str("key_hex").hexToBytes(),
                "code",
                session,
                nonce,
                fingerprint,
                paired.deviceId,
                paired.confirm,
            ),
        )

        val pingBody = example("ping").obj("response").obj("body").toString()
        val ping = SxmicJson.decodeFromString(PingResponse.serializer(), pingBody)
        assertEquals(deviceId, ping.deviceId)
        assertEquals(1767225600L, ping.serverTime)
        assertEquals(10, ping.heartbeatSeconds)
        assertEquals(
            vectors.obj("auth").str("header"),
            example("ping").obj("request").obj("headers").str("Authorization"),
        )
    }

    @Test fun theErrorExamplesMapToTheirCodes() {
        val wrongProof = SxmicJson.decodeFromString(
            ErrorEnvelope.serializer(),
            example("pair_wrong_proof").obj("response").obj("body").toString(),
        )
        assertEquals(SxmicErrorCode.PAIRING_INVALID, SxmicErrorCode.fromWire(wrongProof.error.code))
        assertFalse(wrongProof.error.retryable)

        val unknownKey = SxmicJson.decodeFromString(
            ErrorEnvelope.serializer(),
            example("ping_unknown_key").obj("response").obj("body").toString(),
        )
        assertEquals(SxmicErrorCode.UNAUTHENTICATED, SxmicErrorCode.fromWire(unknownKey.error.code))

        val storageFull = SxmicJson.decodeFromString(
            ErrorEnvelope.serializer(),
            example("error_storage_full").obj("response").obj("body").toString(),
        )
        assertEquals(SxmicErrorCode.STORAGE_FULL, SxmicErrorCode.fromWire(storageFull.error.code))
        assertTrue(storageFull.error.retryable)
    }

    @Test fun everySpecErrorCodeIsKnownAndAnUnknownOneIsNot() {
        // PROTOCOL.md section 9, in its order.
        val specCodes = listOf(
            "bad_request", "length_mismatch", "size_mismatch", "unauthenticated", "forbidden_source",
            "pairing_invalid", "pairing_expired", "pairing_used", "not_found", "method_not_allowed", "request_timeout",
            "too_many_devices", "request_closed", "already_accepted", "not_accepted", "not_a_job",
            "not_a_metadata_request", "not_a_history_request", "chunk_conflict", "metadata_incomplete",
            "covers_incomplete",
            "cover_not_referenced", "no_library",
            "request_paused", "paused_on_pc", "job_queued", "not_uploading", "not_requested", "song_skipped",
            "lookahead_full", "upload_in_progress", "not_received", "not_skippable", "unknown_message",
            "not_reconciling", "stale_round", "reconcile_incomplete", "length_required", "payload_too_large",
            "unsupported_media_type", "duplicate_id", "field_too_long", "metadata_invalid", "cover_invalid",
            "cover_mismatch", "id_mismatch", "content_mismatch", "ack_mismatch", "receipt_mismatch",
            "results_incomplete", "internal_error",
            "storage_full",
        )
        assertEquals(specCodes, SxmicErrorCode.entries.filter { it != SxmicErrorCode.UNKNOWN }.map { it.wire })
        specCodes.forEach { assertNotEquals(SxmicErrorCode.UNKNOWN, SxmicErrorCode.fromWire(it), it) }
        assertEquals(specCodes.size, SxmicErrorCode.entries.size - 1)
        assertEquals(SxmicErrorCode.UNKNOWN, SxmicErrorCode.fromWire("something_new"))
        assertEquals(SxmicErrorCode.UNKNOWN, SxmicErrorCode.fromWire(""))
        assertEquals(SxmicErrorCode.UNKNOWN, SxmicErrorCode.fromWire(null))
    }

    /**
     * The vector fingerprint's first 8 bytes in the PC page's format. PROTOCOL.md 2.3's own display example
     * ("3E35 AE7F 8202 1D6B") does not match this vector in its last group, so the vector's bytes decide here.
     */
    @Test fun theFingerprintPrefixReadsLikeThePcPage() {
        val bytes = checkNotNull(SxmicProtocol.decodeB64url(fingerprint, SxmicProtocol.FINGERPRINT_BYTES))
        assertEquals(
            bytes.take(8).toByteArray().toHex().uppercase(),
            SxmicProtocol.fingerprintPrefixHex(bytes).replace(" ", ""),
        )
        assertEquals("3E35 AE7F 8202 D476", SxmicProtocol.fingerprintPrefixHex(bytes))
    }

    private fun example(name: String): JsonObject =
        vectors.array("examples").map { it.jsonObject }.single { it.str("name") == name }

    private fun JsonObject.obj(key: String): JsonObject = getValue(key).jsonObject

    private fun JsonObject.array(key: String): JsonArray = getValue(key).jsonArray

    private fun JsonObject.str(key: String): String = getValue(key).jsonPrimitive.content
}

internal fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

internal fun String.hexToBytes(): ByteArray = chunked(2).map { it.toInt(16).toByte() }.toByteArray()
