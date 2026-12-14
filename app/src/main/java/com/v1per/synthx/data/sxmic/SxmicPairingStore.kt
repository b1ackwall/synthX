package com.v1per.synthx.data.sxmic

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.ProviderException
import java.util.Base64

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
    /** The same pairing at another address (the pin, the key and the choice stay). */
    fun withEndpoint(endpoint: SxmicEndpoint): SxmicPairing =
        SxmicPairing(deviceId, deviceName, fingerprint, endpoint, heartbeatSeconds, deviceKey, metadataAlwaysAllowed)

    /** The same pairing with "Always allow for this PC" chosen. */
    fun withMetadataAlwaysAllowed(): SxmicPairing =
        SxmicPairing(deviceId, deviceName, fingerprint, endpoint, heartbeatSeconds, deviceKey, true)

    override fun toString(): String = "SxmicPairing(deviceId=${deviceId.take(LOGGABLE_ID_CHARS)}…)"
}

/** Encrypts and decrypts the device key. The real one is [KeystoreSecretWrapper]. */
interface SecretWrapper {
    fun wrap(plain: ByteArray): ByteArray

    /** Throws when [wrapped] cannot be decrypted (for example its key is gone after a device transfer). */
    fun unwrap(wrapped: ByteArray): ByteArray

    /** Deletes the wrapping key. */
    fun destroy()
}

/** The one pairing this phone holds, outside the database and outside every backup. */
interface SxmicPairingStore {
    /** The pairing, or null. A missing, damaged or undecryptable record is deleted and reads as null. */
    fun load(): SxmicPairing?

    fun save(pairing: SxmicPairing)

    /**
     * Changes only the stored address of the pairing whose device ID is [deviceId], keeping the wrapped key as it
     * is. False when no such pairing is stored.
     */
    fun updateEndpoint(deviceId: String, endpoint: SxmicEndpoint): Boolean

    /**
     * Stores "Always allow for this PC" with the pairing whose device ID is [deviceId], keeping everything else as
     * it is. False when no such pairing is stored. There is no way to turn it off but [clear].
     */
    fun allowMetadataAlways(deviceId: String): Boolean

    /** Forgets the pairing, its "Always allow for this PC" choice included: deletes the file and the wrapping key. */
    fun clear()
}

/**
 * [SxmicPairingStore] as one JSON file in [directory] (noBackupFilesDir in the app, also excluded by name in
 * backup_rules.xml and data_extraction_rules.xml). The device key is stored only as [SecretWrapper] ciphertext;
 * the pairing code is never stored. Writes go through a temporary file and a rename.
 */
class FileSxmicPairingStore(private val directory: File, private val wrapper: SecretWrapper) : SxmicPairingStore {
    private val file: File get() = File(directory, FILE_NAME)

    override fun load(): SxmicPairing? {
        val file = file
        if (!file.isFile) return null
        val pairing = try {
            decode(SxmicJson.decodeFromString(PairingFile.serializer(), file.readText(Charsets.UTF_8)))
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: IOException) {
            null
        } catch (_: GeneralSecurityException) {
            null
        } catch (_: ProviderException) {
            null
        } catch (_: IllegalStateException) {
            null
        }
        if (pairing == null) clear()
        return pairing
    }

    override fun save(pairing: SxmicPairing) {
        val record = PairingFile(
            version = FORMAT_VERSION,
            deviceId = pairing.deviceId,
            deviceName = pairing.deviceName,
            fingerprint = SxmicProtocol.b64url(pairing.fingerprint),
            addresses = listOf(pairing.endpoint.host),
            port = pairing.endpoint.port,
            heartbeatSeconds = pairing.heartbeatSeconds,
            wrappedDeviceKey = SxmicProtocol.b64url(wrapper.wrap(pairing.deviceKey.toByteArray(Charsets.US_ASCII))),
            metadataAlwaysAllowed = pairing.metadataAlwaysAllowed,
        )
        write(record)
    }

    override fun updateEndpoint(deviceId: String, endpoint: SxmicEndpoint): Boolean =
        change(deviceId) { it.copy(addresses = listOf(endpoint.host), port = endpoint.port) }

    override fun allowMetadataAlways(deviceId: String): Boolean = change(deviceId) {
        it.copy(metadataAlwaysAllowed = true)
    }

    /** Rewrites the stored record of [deviceId] through [edit], keeping the wrapped key as it is. */
    private fun change(deviceId: String, edit: (PairingFile) -> PairingFile): Boolean {
        val file = file
        if (!file.isFile) return false
        val record = try {
            SxmicJson.decodeFromString(PairingFile.serializer(), file.readText(Charsets.UTF_8))
        } catch (_: SerializationException) {
            return false
        } catch (_: IllegalArgumentException) {
            return false
        }
        if (record.version != FORMAT_VERSION || record.deviceId != deviceId) return false
        write(edit(record))
        return true
    }

    private fun write(record: PairingFile) {
        directory.mkdirs()
        val temporary = File(directory, "$FILE_NAME.tmp")
        temporary.writeText(SxmicJson.encodeToString(PairingFile.serializer(), record), Charsets.UTF_8)
        if (!temporary.renameTo(file)) {
            temporary.delete()
            throw IOException("Could not replace the sXmic pairing file")
        }
    }

    override fun clear() {
        File(directory, "$FILE_NAME.tmp").delete()
        file.delete()
        // The file is already gone, so a wrapping key the Keystore fails to delete protects nothing.
        try {
            wrapper.destroy()
        } catch (_: GeneralSecurityException) {
        } catch (_: IOException) {
        } catch (_: ProviderException) {
        }
    }

    private fun decode(record: PairingFile): SxmicPairing? {
        if (record.version != FORMAT_VERSION) return null
        val fingerprint = SxmicProtocol.decodeB64url(record.fingerprint, SxmicProtocol.FINGERPRINT_BYTES) ?: return null
        val address = record.addresses.firstOrNull() ?: return null
        val endpoint = SxmicEndpoint.parse("$address:${record.port}") ?: return null
        val wrapped = try {
            Base64.getUrlDecoder().decode(record.wrappedDeviceKey)
        } catch (_: IllegalArgumentException) {
            return null
        }
        val deviceKey = wrapper.unwrap(wrapped).toString(Charsets.US_ASCII)
        if (SxmicProtocol.decodeB64url(deviceKey, SxmicProtocol.KEY_BYTES) == null) return null
        return SxmicPairing(
            deviceId = record.deviceId,
            deviceName = record.deviceName,
            fingerprint = fingerprint,
            endpoint = endpoint,
            heartbeatSeconds = record.heartbeatSeconds,
            deviceKey = deviceKey,
            metadataAlwaysAllowed = record.metadataAlwaysAllowed,
        )
    }

    @Serializable
    private data class PairingFile(
        val version: Int,
        @SerialName("device_id") val deviceId: String,
        @SerialName("device_name") val deviceName: String,
        val fingerprint: String,
        val addresses: List<String>,
        val port: Int,
        @SerialName("heartbeat_s") val heartbeatSeconds: Int,
        @SerialName("device_key_wrapped") val wrappedDeviceKey: String,
        /** Absent in a file written before the `metadata` kind: false. */
        @SerialName("metadata_always_allowed") val metadataAlwaysAllowed: Boolean = false,
    )

    companion object {
        /** Also named in res/xml/backup_rules.xml and data_extraction_rules.xml. */
        const val FILE_NAME = "sxmic_pairing.json"
        private const val FORMAT_VERSION = 1
    }
}
