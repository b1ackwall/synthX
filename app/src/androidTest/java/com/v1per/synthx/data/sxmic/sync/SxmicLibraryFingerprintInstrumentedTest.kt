package com.v1per.synthx.data.sxmic.sync

import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.v1per.synthx.data.db.AlbumEntity
import com.v1per.synthx.data.db.ArtistEntity
import com.v1per.synthx.data.db.ListenHistoryEntity
import com.v1per.synthx.data.db.SongArtistEntity
import com.v1per.synthx.data.db.SongEntity
import com.v1per.synthx.data.db.SynthXDatabase
import com.v1per.synthx.data.sxmic.LibraryFingerprintWire
import com.v1per.synthx.data.sxmic.SxmicHistoryLimits
import com.v1per.synthx.data.sxmic.SxmicHistoryRow
import com.v1per.synthx.ui.testing.TestTimeouts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * The library fingerprint (PROTOCOL.md 7.18) over real SQLite databases and an art folder of this test's own, all
 * synthetic: library changes made through the DAOs change it, listening on the phone does not, a delivery and its
 * undo report the fingerprints around their write, and it is quick for 1,500 songs.
 */
@RunWith(AndroidJUnit4::class)
class SxmicLibraryFingerprintInstrumentedTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.device()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val folder = File(context.cacheDir, "sxmic-fingerprint-test")
    private val art = File(folder, "art")
    private lateinit var database: SynthXDatabase
    private lateinit var vectorDatabase: SxmicVectorDatabase

    @Before fun setUp() {
        folder.deleteRecursively()
        assertTrue(art.mkdirs())
        database = Room.databaseBuilder(context, SynthXDatabase::class.java, File(folder, "songs.db").path).build()
        vectorDatabase =
            Room.databaseBuilder(context, SxmicVectorDatabase::class.java, File(folder, "vectors.db").path).build()
    }

    @After fun tearDown() {
        database.close()
        vectorDatabase.close()
        folder.deleteRecursively()
    }

    private fun id(n: Int) = "%064x".format(n + 1)

    private fun reader() = SxmicLibraryReader(
        details = { database.songDao().getSxmicSongDetails(SxmicHistoryLimits.MAX_DELIVERIES) },
        vectors = RoomSxmicVectorStore(vectorDatabase.vectorDao()),
        art = SxmicStoredCovers(art),
        io = Dispatchers.IO,
    )

    private suspend fun now(): LibraryFingerprintWire = checkNotNull(reader().state()).fingerprint()

    private suspend fun fill(count: Int) = database.withTransaction {
        repeat(count / 10) { database.albumDao().upsertAlbum(AlbumEntity("al$it", "Invented Album $it", null, null)) }
        repeat(count / 5) {
            database.artistDao().upsertArtist(ArtistEntity("ar$it", "Invented Artist $it", "invented artist $it"))
        }
        repeat(count) { n ->
            database.songDao().upsertSong(
                SongEntity(
                    id = id(n),
                    title = "Invented Song $n",
                    albumId = "al${n % (count / 10)}",
                    duration = 200_000L + n,
                    filePath = "content://invented/tree/document/song-$n.flac",
                    albumArtUri = null,
                    year = null,
                    dateAdded = 1L,
                ),
            )
            repeat(1 + n % 3) { p ->
                database.songArtistDao().insertSongArtist(SongArtistEntity(id(n), "ar${(n + p) % (count / 5)}", p))
            }
            File(art, "art_${id(n)}.jpg").writeBytes(ByteArray(64) { n.toByte() })
        }
    }

    private suspend fun store(vararg songs: Int) = vectorDatabase.vectorDao().upsertAll(
        songs.map { SxmicVectorEntity(id(it), "mulan-l10-ms-v1", ByteArray(2_048)) },
    )

    private fun play(n: Int, endedAt: Long) = SxmicHistoryRow(
        id(n),
        endedAt,
        200_000,
        "trackdone",
        "trackdone",
        false,
        "spotify:track:Invented%014d".format(n),
    )

    private fun own(n: Int, endedAt: Long) = ListenHistoryEntity(
        songId = id(n),
        endedAt = endedAt,
        msPlayed = 180_000,
        reasonStart = "clickrow",
        reasonEnd = "trackdone",
        shuffle = false,
        skipped = false,
    )

    @Test fun changesThroughTheDaosChangeItAndListeningDoesNot() = runBlocking {
        fill(20)
        var last = now()
        assertEquals(last, now())
        suspend fun changes(what: String, change: suspend () -> Unit) {
            change()
            val next = now()
            assertNotEquals(what, last, next)
            last = next
        }
        repeat(30) { database.listenHistoryDao().insert(own(it % 20, 1_700_000_000_000 + it)) }
        assertEquals("ordinary listening", last, now())

        val songs = database.songDao()
        changes("missing") { songs.markMissing(id(3), 1_700_000_000_000) }
        changes("restored") { songs.markFound(id(3)) }
        changes("retagged") { songs.clearFilePathForRetag(id(4)) }
        changes("album renamed") { database.albumDao().upsertAlbum(AlbumEntity("al1", "Edited", null, null)) }
        changes("cover") { File(art, "art_${id(5)}.jpg").writeBytes(ByteArray(65)) }
        changes("cover removed") { File(art, "art_${id(5)}.jpg").delete() }
        changes("vectors") { store(1, 2) }
        changes("imported plays") {
            database.withTransaction {
                SxmicHistoryWrite.write(database.listenHistoryDao(), "h_AAAAAAAAAAAA", sequenceOf(listOf(play(1, 1))))
            }
        }
        val apple = play(1, 9).copy(spotifyTrackUri = "apple:5")
        changes("an Apple Music play") {
            database.withTransaction {
                SxmicHistoryWrite.write(database.listenHistoryDao(), "h_BBBBBBBBBBBB", sequenceOf(listOf(apple)))
            }
        }
        repeat(5) { database.listenHistoryDao().insert(own(1, 1_800_000_000_000 + it)) }
        assertEquals("listening after a delivery", last, now())
    }

    private suspend fun deliver(rest: SxmicLibraryRest?, delivery: String, vararg plays: SxmicHistoryRow) =
        database.withTransaction {
            SxmicHistoryWrite.around(database.songDao(), rest) {
                SxmicHistoryWrite.write(database.listenHistoryDao(), delivery, sequenceOf(plays.toList()))
            }
        }

    /** What a delivery and an undo report chains, and equals what a check answers next. */
    @Test fun aDeliveryAndItsUndoReportTheLibraryAroundTheirWrite() = runBlocking {
        fill(20)
        store(1)
        val before = now()
        val written = deliver(reader().rest(), "h_AAAAAAAAAAAA", play(1, 1), play(1, 2), play(2, 3))
        assertEquals(3, written.result.sumOf { it.added.values.sum() })
        val change = checkNotNull(written.change)
        assertEquals(before, change.before)
        assertEquals(now(), change.after)
        assertNotEquals(change.before, change.after)
        val rest = reader().rest()
        val undone = database.withTransaction {
            SxmicHistoryWrite.around(database.songDao(), rest) {
                database.listenHistoryDao().deleteDelivery("h_AAAAAAAAAAAA")
            }
        }
        assertEquals(3, undone.result)
        assertEquals(change.after, undone.change?.before)
        assertEquals(before, undone.change?.after)
    }

    @Test fun aDeliveryWithoutAFingerprintIsWrittenAllTheSame() = runBlocking {
        fill(20)
        val written = deliver(null, "h_AAAAAAAAAAAA", play(1, 1))
        assertNull(written.change)
        assertEquals(1, database.listenHistoryDao().countDelivery("h_AAAAAAAAAAAA"))
    }

    /** Reports the time as an instrumentation status; the target is under 2 seconds. */
    @Test fun fifteenHundredSongsAreQuick() = runBlocking {
        fill(1_500)
        for (batch in (0 until 1_500).chunked(100)) store(*batch.toIntArray())
        database.withTransaction {
            SxmicHistoryWrite.write(
                database.listenHistoryDao(),
                "h_AAAAAAAAAAAA",
                sequenceOf(List(20_000) { play(it % 1_500, 1_700_000_000_000 + it) }),
            )
        }
        val times = List(8) {
            val start = SystemClock.elapsedRealtimeNanos()
            assertNotNull(reader().state()?.fingerprint())
            (SystemClock.elapsedRealtimeNanos() - start) / 1_000_000
        }
        val start = SystemClock.elapsedRealtimeNanos()
        assertNotNull(deliver(reader().rest(), "h_BBBBBBBBBBBB", play(1, 5)).change)
        val delivery = (SystemClock.elapsedRealtimeNanos() - start) / 1_000_000
        InstrumentationRegistry.getInstrumentation().sendStatus(
            0,
            Bundle().apply { putString("fingerprint_ms", "first ${times.first()}, all $times, delivery $delivery") },
        )
        assertTrue("$times", times.max() < 2_000)
    }
}
