package com.v1per.synthx.data.sxmic

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.ProviderException
import java.util.Base64

/** The wrapped key can never be read again: its wrapping key is gone, or the bytes are not what was written. */
class SxmicKeyLostException(message: String, cause: Throwable? = null) : GeneralSecurityException(message, cause)

/** Encrypts and decrypts the device keys. The real one is [KeystoreSecretWrapper]. */
interface SecretWrapper {
    fun wrap(plain: ByteArray): ByteArray

    /**
     * Throws [SxmicKeyLostException] when [wrapped] can never be decrypted (for example its key is gone after a
     * device transfer); any other exception may be temporary.
     */
    fun unwrap(wrapped: ByteArray): ByteArray

    /** Deletes the wrapping key, which every saved computer shares. */
    fun destroy()
}

/**
 * What [SxmicComputerStore.load] found. [damaged] records can never be read again and need pairing again; [locked]
 * ones could not be read now (a Keystore or disk failure that may pass).
 */
class SxmicSavedComputers(val computers: List<SxmicComputer> = emptyList(), val damaged: Int = 0, val locked: Int = 0)

/** The computers this phone is paired with, outside the database and outside every backup. */
interface SxmicComputerStore {
    /** Every saved computer. Deletes no record, whatever it finds. */
    fun load(): SxmicSavedComputers

    /**
     * Saves a computer that was just paired, in place of any record of the same certificate. Damaged records go: they
     * asked for a new pairing. Throws when it cannot be written.
     */
    fun save(computer: SxmicComputer)

    /** Changes only the address of [id]. False when no such record can be changed, like the next two. */
    fun updateEndpoint(id: String, endpoint: SxmicEndpoint): Boolean

    /** Stores "Always allow for this PC" with [id]. There is no way to turn it off but [remove]. */
    fun allowMetadataAlways(id: String): Boolean

    /** Stores the name [id] sent (or that it sent none) and when it was last connected. */
    fun noteConnected(id: String, name: String?, millis: Long): Boolean

    /** Forgets [id] with its choices, and the wrapping key once no record is left. */
    fun remove(id: String)
}

/**
 * [SxmicComputerStore] as one JSON file per computer in [DIRECTORY] under [parent] (noBackupFilesDir in the app; the
 * folder is also excluded by name in backup_rules.xml and data_extraction_rules.xml), named after its certificate's
 * fingerprint. The device key is stored only as [SecretWrapper] ciphertext; the pairing code is never stored. Writes go
 * through a temporary file and a rename.
 *
 * [LEGACY_FILE_NAME] held the one pairing of earlier versions. It is moved here as it is, its wrapped key included, and
 * deleted only once the new file reads back the same, so an interrupted move is simply done again.
 */
class FileSxmicComputerStore(private val parent: File, private val wrapper: SecretWrapper) : SxmicComputerStore {
    private val directory = File(parent, DIRECTORY)
    private val legacy = File(parent, LEGACY_FILE_NAME)
    private val lock = Any()

    private sealed interface Reading {
        class Computer(val computer: SxmicComputer) : Reading

        data object Damaged : Reading

        data object Locked : Reading
    }

    override fun load(): SxmicSavedComputers = synchronized(lock) {
        moveLegacy()
        val readings = records().map(::read)
        SxmicSavedComputers(
            computers = readings.filterIsInstance<Reading.Computer>().map { it.computer },
            damaged = readings.count { it is Reading.Damaged },
            locked = readings.count { it is Reading.Locked },
        )
    }

    override fun save(computer: SxmicComputer) = synchronized(lock) {
        val pairing = computer.pairing
        val record = Record(
            version = FORMAT_VERSION,
            deviceId = pairing.deviceId,
            deviceName = pairing.deviceName,
            fingerprint = SxmicProtocol.b64url(pairing.fingerprint),
            addresses = listOf(pairing.endpoint.host),
            port = pairing.endpoint.port,
            heartbeatSeconds = pairing.heartbeatSeconds,
            wrappedDeviceKey = SxmicProtocol.b64url(wrapper.wrap(pairing.deviceKey.toByteArray(Charsets.US_ASCII))),
            metadataAlwaysAllowed = pairing.metadataAlwaysAllowed,
            computerName = computer.name,
            lastUsedMillis = computer.lastUsedMillis,
        )
        val file = fileOf(computer.id)
        write(file, record)
        records().filter { it != file && read(it) is Reading.Damaged }.forEach { it.delete() }
    }

    override fun updateEndpoint(id: String, endpoint: SxmicEndpoint): Boolean =
        change(id) { it.copy(addresses = listOf(endpoint.host), port = endpoint.port) }

    override fun allowMetadataAlways(id: String): Boolean = change(id) { it.copy(metadataAlwaysAllowed = true) }

    override fun noteConnected(id: String, name: String?, millis: Long): Boolean =
        change(id) { it.copy(computerName = name, lastUsedMillis = millis) }

    override fun remove(id: String) = synchronized(lock) {
        fileOf(id).delete()
        // Only when the move above never succeeded.
        if (parsed(legacy)?.computerId() == id) legacy.delete()
        if (records().isEmpty()) destroyKey()
    }

    /** Every record's file; the legacy file is one while it could not be moved. */
    private fun records(): List<File> =
        directory.listFiles { file -> RECORD_NAME.matches(file.name) }.orEmpty().sortedBy { it.name } +
            listOf(legacy).filter { it.isFile }

    private fun fileOf(id: String) = File(directory, "$id$SUFFIX")

    /** Rewrites the record of [id] through [edit], keeping the wrapped key as it is. */
    private fun change(id: String, edit: (Record) -> Record): Boolean = synchronized(lock) {
        val file = fileOf(id)
        val record = parsed(file) ?: return false
        write(file, edit(record))
        true
    }

    private fun moveLegacy() {
        val old = parsed(legacy) ?: return
        val id = old.computerId() ?: return
        val file = fileOf(id)
        // A readable new file is newer: the old one's deletion was cut off.
        if (parsed(file)?.computerId() == id) {
            legacy.delete()
            return
        }
        try {
            write(file, old)
            if (parsed(file) == old) legacy.delete()
        } catch (_: IOException) {
            // The old file stays and is read in place; the next load tries again.
        }
    }

    private fun write(file: File, record: Record) {
        directory.mkdirs()
        val temporary = File(directory, "${file.name}.tmp")
        FileOutputStream(temporary).use { out ->
            out.write(SxmicJson.encodeToString(Record.serializer(), record).toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
        if (!temporary.renameTo(file)) {
            temporary.delete()
            throw IOException("Could not replace an sXmic computer file")
        }
    }

    /** The record in [file] without touching its key, or null when there is none to read. */
    private fun parsed(file: File): Record? = try {
        if (file.isFile) decode(file.readText(Charsets.UTF_8)) else null
    } catch (_: IOException) {
        null
    }

    private fun decode(text: String): Record? = try {
        SxmicJson.decodeFromString(Record.serializer(), text).takeIf { it.version == FORMAT_VERSION }
    } catch (_: SerializationException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun read(file: File): Reading = try {
        decode(file.readText(Charsets.UTF_8))
            ?.takeIf { file == legacy || "${it.computerId()}$SUFFIX" == file.name }
            ?.let(::unwrapped)
            ?.let { Reading.Computer(it) }
            ?: Reading.Damaged
    } catch (_: SxmicKeyLostException) {
        Reading.Damaged
    } catch (_: IOException) {
        Reading.Locked
    } catch (_: GeneralSecurityException) {
        Reading.Locked
    } catch (_: ProviderException) {
        Reading.Locked
    } catch (_: IllegalStateException) {
        Reading.Locked
    }

    private fun unwrapped(record: Record): SxmicComputer? {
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
        val pairing = SxmicPairing(
            deviceId = record.deviceId,
            deviceName = record.deviceName,
            fingerprint = fingerprint,
            endpoint = endpoint,
            heartbeatSeconds = record.heartbeatSeconds,
            deviceKey = deviceKey,
            metadataAlwaysAllowed = record.metadataAlwaysAllowed,
        )
        return SxmicComputer(pairing, sxmicComputerName(record.computerName), record.lastUsedMillis)
    }

    private fun destroyKey() {
        // No record is left, so a wrapping key the Keystore fails to delete protects nothing.
        try {
            wrapper.destroy()
        } catch (_: GeneralSecurityException) {
        } catch (_: IOException) {
        } catch (_: ProviderException) {
        }
    }

    /** One computer as stored. Also the legacy file's format, which lacks the last two fields. */
    @Serializable
    private data class Record(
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
        @SerialName("computer_name") val computerName: String? = null,
        @SerialName("last_used_ms") val lastUsedMillis: Long? = null,
    ) {
        fun computerId(): String? =
            SxmicProtocol.decodeB64url(fingerprint, SxmicProtocol.FINGERPRINT_BYTES)?.let(::sxmicComputerId)
    }

    companion object {
        /** At most this many computers are saved; the page's Add computer stops there. */
        const val MAX_COMPUTERS = 10

        /** Also named in res/xml/backup_rules.xml and data_extraction_rules.xml, like [LEGACY_FILE_NAME]. */
        const val DIRECTORY = "sxmic_computers"
        const val LEGACY_FILE_NAME = "sxmic_pairing.json"
        private const val FORMAT_VERSION = 1
        private const val SUFFIX = ".json"
        private val RECORD_NAME = Regex("[0-9a-f]{64}\\.json")
    }
}
