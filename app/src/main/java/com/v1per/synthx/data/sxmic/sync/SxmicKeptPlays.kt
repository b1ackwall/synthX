package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.sxmic.LibraryChangeWire
import com.v1per.synthx.data.sxmic.SxmicHistoryDigest
import com.v1per.synthx.data.sxmic.SxmicHistoryLimits
import com.v1per.synthx.data.sxmic.SxmicHistoryParams
import com.v1per.synthx.data.sxmic.SxmicHistoryRow
import com.v1per.synthx.data.sxmic.SxmicHistoryRows
import com.v1per.synthx.data.sxmic.SxmicJson
import com.v1per.synthx.data.sxmic.SxmicUndoParams
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * How a delivery of plays or an undo ended on this phone, for the computer and for this phone's record. Either it was
 * written, with these numbers, or [problem] says why nothing was.
 */
@Serializable
internal data class SxmicPlaysEnd(
    val added: Int = 0,
    val present: Int = 0,
    val removed: Int = 0,
    /** The same per song; null when only the numbers in all could be found out. */
    val songs: List<SxmicSongPlays>? = null,
    val change: LibraryChangeWire? = null,
    /** A `report` problem (PROTOCOL.md 7.4): nothing was written. */
    val problem: String? = null,
    /** The request had ended on the computer before anything was written: as what, and why. */
    val closedAs: String? = null,
    val closedReason: String? = null,
) {
    companion object {
        fun added(songs: List<SxmicSongPlays>, change: LibraryChangeWire?) = SxmicPlaysEnd(
            added = songs.sumOf { it.added.values.sum() },
            present = songs.sumOf { it.present.values.sum() },
            songs = songs,
            change = change,
        )

        fun removed(songs: List<SxmicSongPlays>, change: LibraryChangeWire?) =
            SxmicPlaysEnd(removed = songs.sumOf { it.removed.values.sum() }, songs = songs, change = change)
    }
}

/**
 * One delivery or undo from its accept until its computer, which knows this phone as [deviceId], has confirmed how it
 * ended (PROTOCOL.md 10.18). Exactly one of [history] and [undo] is set once it is [accepted].
 */
@Serializable
internal data class SxmicKeptPlays(
    val deviceId: String,
    val requestId: String,
    /** The computer took the accept; before, it may or may not have. */
    val accepted: Boolean = false,
    val history: SxmicHistoryParams? = null,
    val undo: SxmicUndoParams? = null,
    /** The database write may have been done: without an [end] only the listening history can tell. */
    val writing: Boolean = false,
    /** What the undo was about to remove. */
    val removing: List<SxmicSongPlays>? = null,
    val end: SxmicPlaysEnd? = null,
)

/**
 * The deliveries and undos under way, one folder per request in [directory] (under noBackupFilesDir in the app, also
 * named in backup_rules.xml and data_extraction_rules.xml): the record, and a delivery's checked chunks as they came. Files
 * appear whole or not at all.
 */
internal class SxmicKeptPlaysStore(private val directory: File) {
    /** Every record that can be read; a folder without one is deleted, since nothing was accepted or written for it. */
    fun load(): List<SxmicKeptPlays> = directory.listFiles().orEmpty().mapNotNull { folder ->
        val kept = read(File(folder, RECORD))?.takeIf { it.requestId == folder.name }
        if (kept == null) folder.deleteRecursively()
        kept
    }

    private fun read(file: File): SxmicKeptPlays? = try {
        SxmicJson.decodeFromString(SxmicKeptPlays.serializer(), file.readText(Charsets.UTF_8))
    } catch (_: SerializationException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: IOException) {
        null
    }

    /** Writes the record through to the storage. Throws [IOException] when it cannot. */
    fun save(kept: SxmicKeptPlays) {
        val folder = folderOf(kept.requestId)
        if (!folder.isDirectory && !folder.mkdirs()) throw IOException("folder unavailable")
        val text = SxmicJson.encodeToString(SxmicKeptPlays.serializer(), kept)
        val part = File(folder, RECORD + PART)
        FileOutputStream(part).use {
            it.write(text.toByteArray(Charsets.UTF_8))
            it.fd.sync()
        }
        if (!part.renameTo(File(folder, RECORD))) throw IOException("record not stored")
    }

    fun delete(requestId: String) {
        folderOf(requestId).deleteRecursively()
    }

    fun writeChunk(requestId: String, index: Int, bytes: ByteArray) {
        val part = File(folderOf(requestId), "$index$PART")
        part.writeBytes(bytes)
        if (!part.renameTo(chunkOf(requestId, index))) throw IOException("chunk not stored")
    }

    /**
     * The kept rows, one chunk in memory at a time, each chunk and at the end the whole set checked again. Throws
     * [IOException] at the first thing that is not as it was received.
     */
    fun rows(requestId: String, params: SxmicHistoryParams): Sequence<List<SxmicHistoryRow>> = sequence {
        val digest = SxmicHistoryDigest()
        for (index in 0 until params.chunks) {
            val rows = sxmicChunkRows(chunkOf(requestId, index).readBytes(), index, params)
                ?: throw IOException("chunk changed")
            rows.forEach(digest::add)
            yield(rows.map(SxmicHistoryRows::parse))
        }
        if (digest.rows != params.plays || digest.hex() != params.sha256) throw IOException("set changed")
    }

    private fun folderOf(requestId: String): File {
        require(SxmicHistoryLimits.isRequestId(requestId)) { "not a request ID" }
        return File(directory, requestId)
    }

    private fun chunkOf(requestId: String, index: Int) = File(folderOf(requestId), "$index$CHUNK")

    companion object {
        /** Also named in res/xml/backup_rules.xml and data_extraction_rules.xml. */
        const val DIRECTORY = "sxmic_plays"
        private const val RECORD = "record.json"
        private const val PART = ".part"
        private const val CHUNK = ".chunk"
    }
}

/** A chunk's rows when its body is within the limit, is JSON and passes its own checks; else null. */
internal fun sxmicChunkRows(body: ByteArray, index: Int, params: SxmicHistoryParams): List<JsonObject>? {
    if (body.size > params.maxChunkBytes) return null
    val chunk = try {
        SxmicJson.parseToJsonElement(body.toString(Charsets.UTF_8)).jsonObject
    } catch (_: SerializationException) {
        return null
    } catch (_: IllegalArgumentException) {
        return null
    }
    return SxmicHistoryRows.chunkRows(chunk, index, params.chunkRows)
}
