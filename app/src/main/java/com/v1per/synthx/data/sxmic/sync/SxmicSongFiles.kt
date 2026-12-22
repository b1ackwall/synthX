package com.v1per.synthx.data.sxmic.sync

import android.content.ContentResolver
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.net.toUri
import com.v1per.synthx.data.FileOperationCoordinator
import com.v1per.synthx.data.backup.DatabaseStartupGate
import com.v1per.synthx.data.db.SxmicSongDetails
import com.v1per.synthx.data.db.SynthXDatabase
import com.v1per.synthx.data.sxmic.SxmicHistoryLimits
import com.v1per.synthx.data.repository.RepositoryDbOperation
import com.v1per.synthx.data.repository.SongRepository
import kotlinx.coroutines.Dispatchers
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream

/** A file's size and display name as its provider reports them. */
data class SxmicFileInfo(val size: Long?, val displayName: String?)

/** The song files an upload reads. Faked in the runner tests. */
interface SxmicSongFiles {
    /** Runs [block] holding the song's file lock, so graduation, delete or replace cannot move the file meanwhile. */
    suspend fun <T> withSongHold(songId: String, block: suspend () -> T): T

    /**
     * The file URI of the song's current row, looked up again through the repository: null when the row is gone,
     * marked missing, or names no file (a stale retag row). Throws [IllegalStateException] while a restore runs.
     */
    suspend fun lookup(songId: String): String?

    /** The provider's size of the file, or null when it cannot be asked (the file is gone). */
    fun size(fileUri: String): Long?

    /** The file's bytes, or null when it cannot be opened. */
    fun open(fileUri: String): InputStream?
}

/** Content-resolver access to a song file's metadata and bytes. Unit tests never reach it (toUri throws on the JVM stub). */
internal class SxmicProviderFiles(private val resolver: ContentResolver) {
    fun info(fileUri: String): SxmicFileInfo? = try {
        resolver.query(fileUri.toUri(), COLUMNS, null, null, null)?.use(::read)
    } catch (_: SecurityException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: UnsupportedOperationException) {
        null
    }

    fun open(fileUri: String): InputStream? = try {
        resolver.openInputStream(fileUri.toUri())
    } catch (_: FileNotFoundException) {
        null
    } catch (_: SecurityException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun read(cursor: Cursor): SxmicFileInfo? {
        if (!cursor.moveToFirst()) return null
        val sizeColumn = cursor.getColumnIndex(OpenableColumns.SIZE)
        val nameColumn = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
        return SxmicFileInfo(
            size = if (sizeColumn >= 0 && !cursor.isNull(sizeColumn)) cursor.getLong(sizeColumn) else null,
            displayName = if (nameColumn >= 0 && !cursor.isNull(nameColumn)) cursor.getString(nameColumn) else null,
        )
    }

    private companion object {
        val COLUMNS = arrayOf(OpenableColumns.SIZE, OpenableColumns.DISPLAY_NAME)
    }
}

/** [SxmicSongFiles] over the song repository, FileOperationCoordinator's song lock and the content resolver. */
internal class AndroidSxmicSongFiles(
    private val repository: SongRepository,
    private val provider: SxmicProviderFiles,
) : SxmicSongFiles {
    override suspend fun <T> withSongHold(songId: String, block: suspend () -> T): T =
        FileOperationCoordinator.withSongReadLock(songId, block)

    override suspend fun lookup(songId: String): String? = repository.getSongsByIds(listOf(songId))
        .firstOrNull { it.id == songId }
        ?.takeIf { !it.isMissing && !it.filePath.startsWith(STALE_PREFIX) }
        ?.filePath

    override fun size(fileUri: String): Long? = provider.info(fileUri)?.size

    override fun open(fileUri: String): InputStream? = provider.open(fileUri)
}

/** What a send reads: every song with its artists in one read, and a song file's size and name. Faked in tests. */
internal interface SxmicMetadataSource {
    suspend fun read(): SxmicSongDetails

    /** One provider query for the file's size and display name; null when the provider has no answer. */
    fun info(fileUri: String): SxmicFileInfo?
}

/** [SxmicMetadataSource] over one admitted read of the songs, albums and artists tables and the content resolver. */
internal class AndroidSxmicMetadataSource(
    private val database: () -> SynthXDatabase,
    private val provider: SxmicProviderFiles,
) : SxmicMetadataSource {
    override suspend fun read(): SxmicSongDetails {
        DatabaseStartupGate.awaitReady()
        return RepositoryDbOperation.run {
            database().songDao().getSxmicSongDetails(SxmicHistoryLimits.MAX_DELIVERIES)
        }
    }

    override fun info(fileUri: String): SxmicFileInfo? = provider.info(fileUri)
}

/** [SxmicMetadataSource] over the app's database and content resolver. */
internal fun sxmicMetadataSource(app: Context): SxmicMetadataSource = AndroidSxmicMetadataSource(
    database = { SynthXDatabase.getInstance(app) },
    provider = SxmicProviderFiles(app.contentResolver),
)

/** The stored art in the app's files. */
internal fun sxmicStoredCovers(app: Context) = SxmicStoredCovers(File(app.filesDir, SxmicStoredCovers.ART_DIR))

/** The library fingerprint's reader over the app's databases and stored art. */
internal fun sxmicLibraryReader(app: Context) = SxmicLibraryReader(
    details = sxmicMetadataSource(app)::read,
    vectors = RoomSxmicVectorStore(SxmicVectorDatabase.getInstance(app).vectorDao()),
    art = sxmicStoredCovers(app),
    io = Dispatchers.IO,
)

/** The placeholder file path a retag leaves on the old row (SongDao.clearFilePathForRetag). */
internal const val STALE_PREFIX = "stale://"
