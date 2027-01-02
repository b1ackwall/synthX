package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.sxmic.SxmicJson
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import java.io.File
import java.io.IOException

/** A job the user cancelled on this phone, whose computer, which knows this phone as [deviceId], has yet to answer. */
@Serializable
data class SxmicWaitingCancel(
    @SerialName("device_id") val deviceId: String,
    @SerialName("request_id") val requestId: String,
)

/**
 * The cancels no computer has answered yet, as one small JSON file in [directory] (noBackupFilesDir in the app, also
 * named in backup_rules.xml and data_extraction_rules.xml, like the job file). Writes go through a temporary file and a
 * rename; a file that cannot be read counts as empty. Used by [SxmicCancels] only, one call at a time.
 */
class SxmicCancelStore(private val directory: File) {
    private val file: File get() = File(directory, FILE_NAME)

    fun load(): List<SxmicWaitingCancel> {
        val stored = try {
            if (!file.isFile) return emptyList()
            SxmicJson.decodeFromString(StoredCancels.serializer(), file.readText(Charsets.UTF_8))
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: IOException) {
            null
        }
        return stored?.takeIf { it.version == FORMAT_VERSION }?.cancels.orEmpty()
    }

    /** Writes [cancels] atomically. Throws [IOException] when the file cannot be replaced. */
    fun save(cancels: List<SxmicWaitingCancel>) {
        if (cancels.isEmpty()) {
            file.delete()
            return
        }
        directory.mkdirs()
        val temporary = File(directory, "$FILE_NAME.tmp")
        temporary.writeText(
            SxmicJson.encodeToString(StoredCancels.serializer(), StoredCancels(FORMAT_VERSION, cancels)),
            Charsets.UTF_8,
        )
        if (!temporary.renameTo(file)) {
            temporary.delete()
            throw IOException("Could not replace the sXmic cancel file")
        }
    }

    @Serializable
    private data class StoredCancels(val version: Int, val cancels: List<SxmicWaitingCancel>)

    companion object {
        /** Also named in res/xml/backup_rules.xml and data_extraction_rules.xml. */
        const val FILE_NAME = "sxmic_cancels.json"
        private const val FORMAT_VERSION = 1
    }
}
