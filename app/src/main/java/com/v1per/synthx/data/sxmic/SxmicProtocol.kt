package com.v1per.synthx.data.sxmic

import java.security.MessageDigest
import java.security.SecureRandom
import java.text.Normalizer
import java.util.Base64
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * The byte-exact pieces of the sXmic phone sync protocol, version 1 (sXmic's webapp/protocol/PROTOCOL.md, sections 2,
 * 4, 5 and 6) for the typed-code route and the heartbeat. Plain JVM only, so every construction is unit-tested
 * against sXmic's test vectors.
 *
 * Base64 here is always java.util.Base64: android.util.Base64 returns null in local unit tests.
 */
object SxmicProtocol {
    const val CODE_ALPHABET = "23456789ABCDEFGHJKMNPQRSTUVWXYZ"
    const val CODE_LENGTH = 8
    const val CODE_KDF_ITERATIONS = 600_000
    const val ROUTE_CODE = "code"
    const val KEY_BYTES = 32
    const val NONCE_BYTES = 16
    const val FINGERPRINT_BYTES = 32
    const val DEVICE_NAME_MAX_CHARS = 64
    const val DEFAULT_HEARTBEAT_SECONDS = 10

    private const val CODE_KDF_SALT_LABEL = "SXMIC-PAIR-CODE-1"
    private const val PROOF_LABEL = "SXMIC-PAIR-PROOF-1"
    private const val CONFIRM_LABEL = "SXMIC-PAIR-CONFIRM-1"
    private const val FINGERPRINT_PREFIX_BYTES = 8

    /**
     * Separators removed from a typed code besides whitespace: hyphen-minus and the Unicode dashes a keyboard or a
     * paste can substitute for it. Whitespace is every char for which [Character.isWhitespace] or
     * [Character.isSpaceChar] is true (so also no-break spaces).
     */
    val CODE_SEPARATORS: Set<Char> = setOf(
        '-', // U+002D hyphen-minus
        '­', // soft hyphen
        '‐', // hyphen
        '‑', // non-breaking hyphen
        '‒', // figure dash
        '–', // en dash
        '—', // em dash
        '―', // horizontal bar
        '−', // minus sign
        '﹘', // small em dash
        '﹣', // small hyphen-minus
        '－', // fullwidth hyphen-minus
    )

    private val secureRandom = SecureRandom()
    private val urlEncoder = Base64.getUrlEncoder().withoutPadding()
    private val urlDecoder = Base64.getUrlDecoder()

    /**
     * The normalised code (8 characters of [CODE_ALPHABET]), or null when [typed] cannot be a code. Removes
     * whitespace and [CODE_SEPARATORS], then upper-cases with [Locale.ROOT].
     */
    fun normaliseCode(typed: String): String? {
        val stripped = buildString {
            for (c in typed) {
                if (Character.isWhitespace(c) || Character.isSpaceChar(c) || c in CODE_SEPARATORS) continue
                append(c)
            }
        }
        val code = stripped.uppercase(Locale.ROOT)
        return code.takeIf { it.length == CODE_LENGTH && it.all { char -> char in CODE_ALPHABET } }
    }

    /** The typed route's HMAC key: PBKDF2-HMAC-SHA256(code, "SXMIC-PAIR-CODE-1\n" + session), 600,000 rounds. */
    fun codeKey(normalisedCode: String, sessionId: String): ByteArray {
        val salt = "$CODE_KDF_SALT_LABEL\n$sessionId".toByteArray(Charsets.US_ASCII)
        val spec = PBEKeySpec(normalisedCode.toCharArray(), salt, CODE_KDF_ITERATIONS, KEY_BYTES * Byte.SIZE_BITS)
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    /** The five LF-joined ASCII lines the phone's proof covers, without a trailing newline. */
    fun proofMessage(route: String, sessionId: String, nonce: String, fingerprint: String): String =
        listOf(PROOF_LABEL, route, sessionId, nonce, fingerprint).joinToString("\n")

    /** The six LF-joined ASCII lines the PC's confirmation covers, without a trailing newline. */
    fun confirmMessage(route: String, sessionId: String, nonce: String, fingerprint: String, deviceId: String): String =
        listOf(CONFIRM_LABEL, route, sessionId, nonce, fingerprint, deviceId).joinToString("\n")

    /** base64url(HMAC-SHA256(key, [proofMessage])). [fingerprint] is the base64url fingerprint seen in the handshake. */
    fun proof(key: ByteArray, route: String, sessionId: String, nonce: String, fingerprint: String): String =
        b64url(hmac(key, proofMessage(route, sessionId, nonce, fingerprint)))

    /** base64url(HMAC-SHA256(key, [confirmMessage])): what the PC must answer with. */
    fun confirm(
        key: ByteArray,
        route: String,
        sessionId: String,
        nonce: String,
        fingerprint: String,
        deviceId: String,
    ): String = b64url(hmac(key, confirmMessage(route, sessionId, nonce, fingerprint, deviceId)))

    /**
     * True only when [received] is the canonical base64url of the expected confirmation. The comparison is
     * [constantTimeEquals] over the decoded bytes.
     */
    fun verifyConfirm(
        key: ByteArray,
        route: String,
        sessionId: String,
        nonce: String,
        fingerprint: String,
        deviceId: String,
        received: String,
    ): Boolean {
        val receivedBytes = decodeB64url(received, KEY_BYTES) ?: return false
        val expected = hmac(key, confirmMessage(route, sessionId, nonce, fingerprint, deviceId))
        return constantTimeEquals(expected, receivedBytes)
    }

    /** Constant-time equality (MessageDigest.isEqual examines every byte whatever the first difference). */
    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)

    fun newNonce(): String = b64url(ByteArray(NONCE_BYTES).also(secureRandom::nextBytes))

    fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    fun b64url(bytes: ByteArray): String = urlEncoder.encodeToString(bytes)

    /** The bytes of canonical unpadded base64url [text] of exactly [length] bytes, else null. */
    fun decodeB64url(text: String, length: Int): ByteArray? {
        if (text.any { it == '=' }) return null
        val bytes = try {
            urlDecoder.decode(text)
        } catch (_: IllegalArgumentException) {
            return null
        }
        return bytes.takeIf { it.size == length && b64url(it) == text }
    }

    /** The Authorization header value for a device key (section 6). */
    fun bearer(deviceKey: String): String = "Bearer $deviceKey"

    /** The first 8 bytes of a fingerprint as upper-case hex in groups of four, as the PC page shows it. */
    fun fingerprintPrefixHex(fingerprint: ByteArray): String = fingerprint.take(FINGERPRINT_PREFIX_BYTES)
        .joinToString("") { "%02X".format(Locale.ROOT, it) }
        .chunked(4)
        .joinToString(" ")

    /**
     * A device name as the PC stores it (section 5.3): NFC, control and format characters removed, white space
     * collapsed to single spaces, trimmed, then cut to [DEVICE_NAME_MAX_CHARS] code points. Null when nothing is left.
     */
    fun cleanDeviceName(raw: String?): String? {
        if (raw == null) return null
        val normalised = Normalizer.normalize(raw, Normalizer.Form.NFC)
        val builder = StringBuilder()
        var pendingSpace = false
        var index = 0
        while (index < normalised.length) {
            val codePoint = normalised.codePointAt(index)
            index += Character.charCount(codePoint)
            val type = Character.getType(codePoint)
            when {
                Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint) -> pendingSpace = true

                type == Character.CONTROL.toInt() || type == Character.FORMAT.toInt() -> Unit

                else -> {
                    if (pendingSpace && builder.isNotEmpty()) builder.append(' ')
                    pendingSpace = false
                    builder.appendCodePoint(codePoint)
                }
            }
        }
        val cleaned = builder.toString()
        if (cleaned.isEmpty()) return null
        val count = cleaned.codePointCount(0, cleaned.length)
        return if (count <= DEVICE_NAME_MAX_CHARS) {
            cleaned
        } else {
            cleaned.substring(0, cleaned.offsetByCodePoints(0, DEVICE_NAME_MAX_CHARS)).trimEnd()
        }
    }

    private fun hmac(key: ByteArray, message: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(message.toByteArray(Charsets.US_ASCII))
    }
}
