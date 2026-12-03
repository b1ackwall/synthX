package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.sxmic.SxmicJson
import com.v1per.synthx.data.sxmic.SxmicPauseReason
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import java.io.File
import java.io.IOException

/**
 * The accepted transfer or deliver job this phone works on, as persisted (PROTOCOL.md 10.4). Nothing per song:
 * the PC knows which songs arrived, and vectors live in the vector database.
 */
@Serializable
data class SxmicJobState(
    @SerialName("device_id") val deviceId: String,
    @SerialName("request_id") val requestId: String,
    @SerialName("job_id") val jobId: String,
    /** `transfer` or `deliver`, as the PC sent it. */
    val kind: String,
    /** `download` or `stream` for a transfer, null for a deliver job. */
    val mode: String? = null,
    val songs: Long = 0,
    val bytes: Long = 0,
    val vectors: Long = 0,
    /** True from the moment the service is started until it stops on its own; still true after a crash or reboot. */
    @SerialName("service_running") val serviceRunning: Boolean = false,
    /** The last pause reason this phone sent or still owes the PC (`SxmicPauseReason.wire`). */
    @SerialName("last_pause") val lastPause: String? = null,
    /** False while [lastPause] still has to be reported (the PC was not reachable when it happened). */
    @SerialName("pause_reported") val pauseReported: Boolean = true,
    /** True when the service stopped because the job kept failing; the page offers to start it again. */
    @SerialName("stopped_on_error") val stoppedOnError: Boolean = false,
) {
    /** The pause the PC has not heard about yet, if any. */
    val owedPause: SxmicPauseReason? get() = if (pauseReported) null else SxmicPauseReason.fromWire(lastPause)
}

/**
 * [SxmicJobState] as one small JSON file in [directory] (noBackupFilesDir in the app, also named in
 * backup_rules.xml and data_extraction_rules.xml, like the pairing file). Writes go through a temporary file and a
 * rename. A record of another pairing (another `device_id`), or any record once the pairing is gone, is deleted.
 * Thread-safe: the page and the service both use it.
 */
class SxmicJobStore(private val directory: File) {
    private val file: File get() = File(directory, FILE_NAME)
    private val lock = Any()

    /**
     * The job of the pairing whose device ID is [deviceId]. Null (and the file deleted) when [deviceId] is null
     * (no pairing), the record belongs to another device, or it cannot be read.
     */
    fun load(deviceId: String?): SxmicJobState? = synchronized(lock) {
        val file = file
        if (!file.isFile) return null
        val record = try {
            SxmicJson.decodeFromString(StoredJob.serializer(), file.readText(Charsets.UTF_8))
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: IOException) {
            null
        }
        val state = record?.takeIf { it.version == FORMAT_VERSION }?.job
        if (deviceId == null || state == null || state.deviceId != deviceId) {
            clearLocked()
            return null
        }
        state
    }

    /** Writes [state] atomically. Throws [IOException] when the file cannot be replaced. */
    fun save(state: SxmicJobState) = synchronized(lock) {
        directory.mkdirs()
        val temporary = File(directory, "$FILE_NAME.tmp")
        temporary.writeText(
            SxmicJson.encodeToString(StoredJob.serializer(), StoredJob(FORMAT_VERSION, state)),
            Charsets.UTF_8,
        )
        if (!temporary.renameTo(file)) {
            temporary.delete()
            throw IOException("Could not replace the sXmic job file")
        }
    }

    /** Applies [change] to the stored job of [deviceId], if there is one; returns the new state. */
    fun update(deviceId: String?, change: (SxmicJobState) -> SxmicJobState): SxmicJobState? = synchronized(lock) {
        val current = load(deviceId) ?: return null
        change(current).also(::save)
    }

    fun clear() = synchronized(lock) { clearLocked() }

    private fun clearLocked() {
        File(directory, "$FILE_NAME.tmp").delete()
        file.delete()
    }

    @Serializable
    private data class StoredJob(val version: Int, val job: SxmicJobState)

    companion object {
        /** Also named in res/xml/backup_rules.xml and data_extraction_rules.xml. */
        const val FILE_NAME = "sxmic_job.json"
        private const val FORMAT_VERSION = 1
    }
}
