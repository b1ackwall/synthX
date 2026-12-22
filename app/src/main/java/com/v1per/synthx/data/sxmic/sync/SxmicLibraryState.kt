package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.db.SxmicSongDetails
import com.v1per.synthx.data.sxmic.LibraryFingerprintWire
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import kotlin.coroutines.cancellation.CancellationException

/** What the library fingerprint needs besides the song database: each song's stored art and vector version. */
internal class SxmicLibraryRest(val art: Map<String, String>, val versions: Map<String, String>)

/** Each song ID with stored art, with a stamp that changes when the art file does. Never opens an art file. */
internal fun interface SxmicArtStamps {
    fun stamps(): Map<String, String>
}

/**
 * The library as one read of the databases and the art folder found it, reduced to what its fingerprint needs
 * (PROTOCOL.md 7.18). [versions] are the vector versions held then. The fingerprint is a SHA-256 over the song
 * database's part and the vectors' part, so another set of vectors needs no second read.
 */
internal class SxmicLibraryState private constructor(
    private val library: ByteArray,
    private val songs: Set<String>,
    val versions: Map<String, String>,
) {
    /** The fingerprint of this library holding the vectors [held]. Only vectors of the library's songs count. */
    fun fingerprint(held: Map<String, String> = versions): LibraryFingerprintWire {
        val vectors = SxmicDigest()
        for (id in held.keys.filter { it in songs }.sorted()) vectors.text(id).text(held.getValue(id))
        val whole = SxmicDigest().number(VERSION.toLong()).bytes(library).bytes(vectors.finish())
        return LibraryFingerprintWire(VERSION, SxmicStoredCovers.hex(whole.finish()))
    }

    companion object {
        /** Raise it whenever what is hashed, or how, changes: the PC then says "unknown", not "changed". */
        const val VERSION = 1

        fun of(details: SxmicSongDetails, rest: SxmicLibraryRest): SxmicLibraryState {
            val digest = SxmicDigest()
            val songs = SxmicMetadataSnapshot.digest(details, rest.art, digest)
            return SxmicLibraryState(digest.finish(), songs, rest.versions)
        }
    }
}

/** A SHA-256 over a sequence of values, each written with its length or a mark for null, so no two sequences meet. */
internal class SxmicDigest {
    private val sha256 = MessageDigest.getInstance("SHA-256")
    private val number = ByteArray(Long.SIZE_BYTES)

    fun text(value: String?): SxmicDigest = if (value == null) absent() else bytes(value.toByteArray(Charsets.UTF_8))

    fun number(value: Long?): SxmicDigest {
        if (value == null) return absent()
        sha256.update(NUMBER)
        raw(value)
        return this
    }

    fun bytes(value: ByteArray): SxmicDigest {
        sha256.update(BYTES)
        raw(value.size.toLong())
        sha256.update(value)
        return this
    }

    fun finish(): ByteArray = sha256.digest()

    private fun absent(): SxmicDigest {
        sha256.update(ABSENT)
        return this
    }

    private fun raw(value: Long) {
        for (index in number.indices) number[index] = (value shr (index * Byte.SIZE_BITS)).toByte()
        sha256.update(number)
    }

    private companion object {
        const val ABSENT: Byte = 0
        const val NUMBER: Byte = 1
        const val BYTES: Byte = 2
    }
}

/**
 * Reads the library for its fingerprint: art stamps first, then the song database in one transaction ([details]),
 * then the vector versions. It asks no content provider and opens no file. A failure is null: a fingerprint is always
 * left out rather than failing what it accompanies.
 */
internal class SxmicLibraryReader(
    private val details: suspend () -> SxmicSongDetails,
    private val vectors: SxmicVectorStore,
    private val art: SxmicArtStamps,
    private val io: CoroutineDispatcher,
) {
    suspend fun state(): SxmicLibraryState? = orNullOnFailure {
        withContext(io) {
            val stamps = art.stamps()
            val read = details()
            SxmicLibraryState.of(read, SxmicLibraryRest(stamps, vectors.versions()))
        }
    }

    /** The part a write to the song database does not touch, read before that write's transaction. */
    suspend fun rest(): SxmicLibraryRest? = orNullOnFailure {
        withContext(io) { SxmicLibraryRest(art.stamps(), vectors.versions()) }
    }
}

/** [block]'s result, or null when it fails; a cancellation passes through. */
internal suspend fun <T> orNullOnFailure(block: suspend () -> T): T? = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    null
}
