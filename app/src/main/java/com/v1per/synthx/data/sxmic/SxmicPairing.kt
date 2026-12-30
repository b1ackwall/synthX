package com.v1per.synthx.data.sxmic

/**
 * A stored pairing with its device key decrypted. Never put in UI state or logs. The typed route knows one
 * address, so [endpoint] is the only stored address.
 */
class SxmicPairing(
    val deviceId: String,
    val deviceName: String,
    val fingerprint: ByteArray,
    val endpoint: SxmicEndpoint,
    val heartbeatSeconds: Int,
    val deviceKey: String,
    /** "Always allow for this PC" was chosen on a metadata prompt (PROTOCOL.md 10.11); it goes with the pairing. */
    val metadataAlwaysAllowed: Boolean = false,
) {
    /** What identifies the computer: its certificate's fingerprint as [sxmicComputerId]. */
    val computerId: String = sxmicComputerId(fingerprint)

    /** The same pairing at another address (the pin, the key and the choice stay). */
    fun withEndpoint(endpoint: SxmicEndpoint): SxmicPairing =
        SxmicPairing(deviceId, deviceName, fingerprint, endpoint, heartbeatSeconds, deviceKey, metadataAlwaysAllowed)

    /** The same pairing with "Always allow for this PC" chosen. */
    fun withMetadataAlwaysAllowed(): SxmicPairing =
        SxmicPairing(deviceId, deviceName, fingerprint, endpoint, heartbeatSeconds, deviceKey, true)

    override fun toString(): String = "SxmicPairing(deviceId=${deviceId.take(LOGGABLE_ID_CHARS)}…)"
}

/** One saved computer: its pairing, the name it last sent, and when an authenticated call to it last succeeded. */
class SxmicComputer(val pairing: SxmicPairing, val name: String? = null, val lastUsedMillis: Long? = null) {
    val id: String get() = pairing.computerId

    /** What it is called on screen: its name, or its address when it sent none. */
    val label: String get() = name ?: pairing.endpoint.display

    fun with(
        pairing: SxmicPairing = this.pairing,
        name: String? = this.name,
        lastUsedMillis: Long? = this.lastUsedMillis,
    ): SxmicComputer = SxmicComputer(pairing, name, lastUsedMillis)

    override fun toString(): String = "SxmicComputer($pairing)"
}

private const val HEX = "0123456789abcdef"
private const val HIGH_NIBBLE = 4
private const val LOW_NIBBLE = 0xF

/** A certificate fingerprint as 64 lowercase hex characters: a saved computer's ID and its file's name. */
internal fun sxmicComputerId(fingerprint: ByteArray): String = buildString(fingerprint.size * 2) {
    for (byte in fingerprint) {
        append(HEX[(byte.toInt() shr HIGH_NIBBLE) and LOW_NIBBLE])
        append(HEX[byte.toInt() and LOW_NIBBLE])
    }
}

private const val MAX_COMPUTER_NAME_CHARS = 40

/**
 * The name a computer sent (PROTOCOL.md 5.5), or null when it sent none or nothing that can be shown. The computer
 * checks the name itself; what arrives is still cut down to one short line of visible characters.
 */
internal fun sxmicComputerName(sent: String?): String? = sent
    ?.filterNot { it.isISOControl() || it.category in HIDDEN_CHARACTERS }
    ?.trim()
    ?.take(MAX_COMPUTER_NAME_CHARS)
    ?.trim()
    ?.ifEmpty { null }

private val HIDDEN_CHARACTERS =
    setOf(CharCategory.FORMAT, CharCategory.LINE_SEPARATOR, CharCategory.PARAGRAPH_SEPARATOR)
