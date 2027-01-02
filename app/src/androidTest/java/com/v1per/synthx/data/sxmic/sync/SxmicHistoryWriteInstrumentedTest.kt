package com.v1per.synthx.data.sxmic.sync

import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.v1per.synthx.data.db.ListenHistoryEntity
import com.v1per.synthx.data.db.SynthXDatabase
import com.v1per.synthx.data.sxmic.SxmicHistoryRow
import com.v1per.synthx.ui.testing.TestTimeouts
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException

/**
 * [SxmicHistoryWrite] against real SQLite at the current schema: a delivery adds its plays as imported rows and
 * counts those already held as present; synthX's own plays (no Spotify track URI) are never changed; the same
 * delivery again adds nothing; an undo removes its own delivery's rows only; and Replace Song's repoint succeeds when
 * both songs hold the same imported play.
 */
@RunWith(AndroidJUnit4::class)
class SxmicHistoryWriteInstrumentedTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.device()

    private lateinit var database: SynthXDatabase

    @Before fun setUp() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        database = Room.inMemoryDatabaseBuilder(context, SynthXDatabase::class.java).build()
    }

    @After fun tearDown() {
        database.close()
    }

    private val dao get() = database.listenHistoryDao()

    private fun uri(n: Int) = "spotify:track:InventedTrackNumber%03d".format(n)

    private fun play(song: String, endedAt: Long, track: Int, msPlayed: Long = 200_000) =
        SxmicHistoryRow(song, endedAt, msPlayed, "trackdone", "trackdone", false, uri(track))

    private fun own(song: String, endedAt: Long) = ListenHistoryEntity(
        songId = song,
        endedAt = endedAt,
        msPlayed = 180_000,
        reasonStart = "clickrow",
        reasonEnd = "trackdone",
        shuffle = true,
        skipped = false,
        playSource = "playlist",
        sourceId = "p1",
    )

    /** The numbers of a write: plays added, and plays already there. */
    private data class Receipt(val added: Int, val present: Int)

    private fun write(deliveryId: String, rows: List<SxmicHistoryRow>): Receipt = runBlocking {
        val songs = database.withTransaction {
            SxmicHistoryWrite.write(dao, deliveryId, rows.chunked(500).asSequence())
        }
        Receipt(songs.sumOf { it.added.values.sum() }, songs.sumOf { it.present.values.sum() })
    }

    private fun undo(deliveryId: String): Int = runBlocking {
        database.withTransaction { SxmicHistoryWrite.undo(dao, deliveryId) }.sumOf { it.removed.values.sum() }
    }

    private fun apple(song: String, start: Long, ms: Long = 200_000, end: Long = start + ms) =
        SxmicHistoryRow(song, end, ms, "unknown", "trackdone", true, "apple:$start")

    private fun tidal(song: String, start: Long, ms: Long = 200_000, end: Long = start + ms) =
        SxmicHistoryRow(song, end, ms, "unknown", "unknown", false, "tidal:$start")

    /** The whole table, every column, without the row IDs. */
    private fun table(): List<String> = runBlocking { dao.getAll().map { it.copy(id = 0).toString() }.sorted() }

    /** Every column of the rows with no Spotify track URI, each value quoted as SQLite stores it. */
    private fun ownRowsDump(): List<String> = database.openHelper.readableDatabase.query(
        "SELECT quote(id), quote(song_id), quote(ended_at), quote(ms_played), quote(reason_start), " +
            "quote(reason_end), quote(shuffle), quote(skipped), quote(spotify_track_uri), quote(play_source), " +
            "quote(source_id), quote(delivery_id) FROM listen_history WHERE spotify_track_uri IS NULL ORDER BY id",
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) add(List(cursor.columnCount) { cursor.getString(it) }.joinToString("|"))
        }
    }

    private fun count(where: String): Long =
        database.openHelper.readableDatabase.query("SELECT COUNT(*) FROM listen_history WHERE $where").use {
            it.moveToFirst()
            it.getLong(0)
        }

    @Test fun aDeliveryAddsItsPlaysAndNeverChangesSynthXsOwn() = runBlocking {
        // synthX's own plays, two of them at the very times the delivery uses: no URI, so never a conflict.
        dao.insert(own("s1", 1_700_000_000_000))
        dao.insert(own("s2", 1_700_100_000_000))
        dao.insert(own("s1", 1_700_000_000_000))
        val before = ownRowsDump()

        val rows = listOf(
            play("s1", 1_700_000_000_000, 1),
            play("s1", 1_700_000_500_000, 1, msPlayed = 8_000),
            play("s2", 1_700_100_000_000, 2),
        )
        assertEquals(Receipt(3, 0), write("h_FirstDeliv01", rows))
        assertEquals(before, ownRowsDump())
        assertEquals(3L, count("delivery_id = 'h_FirstDeliv01'"))
        assertEquals(1L, count("delivery_id = 'h_FirstDeliv01' AND skipped = 1 AND ms_played = 8000"))
        assertEquals(0L, count("delivery_id IS NOT NULL AND (play_source IS NOT NULL OR source_id IS NOT NULL)"))

        // The same plays again, under the same ID: its receipt again. Under a new ID: all already present.
        assertEquals(Receipt(3, 0), write("h_FirstDeliv01", rows))
        assertEquals(Receipt(0, 3), write("h_SecondDeliv2", rows))
        // A delivery with one new play and two held ones.
        assertEquals(
            Receipt(1, 2),
            write("h_ThirdDelive3", rows.drop(1) + play("s2", 1_700_200_000_000, 3)),
        )
        assertEquals(4L, count("spotify_track_uri IS NOT NULL"))
        assertEquals(before, ownRowsDump())
    }

    @Test fun aLargeDeliveryIsWrittenInBatchesAndCountedWhole() {
        val rows = List(1_234) { play("s${it % 7}", 1_700_000_000_000 + it * 1_000L, it % 50) }
        assertEquals(Receipt(1_234, 0), write("h_LargeDelive1", rows))
        assertEquals(Receipt(0, 1_234), write("h_LargeDelive2", rows))
        assertEquals(1_234L, count("delivery_id = 'h_LargeDelive1'"))
    }

    @Test fun anUndoRemovesItsOwnDeliveryOnly() = runBlocking {
        dao.insert(own("s1", 1_700_000_000_000))
        val before = ownRowsDump()
        write("h_KeptDeliver1", listOf(play("s1", 1_700_000_000_000, 1)))
        write("h_UndoneDeliv1", listOf(play("s1", 1_700_000_900_000, 2), play("s2", 1_700_000_900_000, 2)))

        assertEquals(2, undo("h_UndoneDeliv1"))
        assertEquals(0L, count("delivery_id = 'h_UndoneDeliv1'"))
        assertEquals(1L, count("delivery_id = 'h_KeptDeliver1'"))
        assertEquals(before, ownRowsDump())
        assertEquals(0, undo("h_UndoneDeliv1"))
        // After the undo the same plays can be delivered again.
        assertEquals(
            Receipt(2, 0),
            write("h_UndoneDeliv1", listOf(play("s1", 1_700_000_900_000, 2), play("s2", 1_700_000_900_000, 2))),
        )
    }

    /**
     * Replace Song moves the old song's history onto the new song. When both hold the same imported play the move
     * would break the unique index; the repoint skips that row instead of failing the replace, and moves the rest.
     */
    @Test fun replaceSongsRepointSucceedsWhenBothSongsHoldTheSamePlay() = runBlocking {
        dao.insert(own("old", 1_700_000_000_000))
        write("h_OldSongsPla1", listOf(play("old", 1_700_000_000_000, 1), play("old", 1_700_000_100_000, 2)))
        write("h_NewSongsPla1", listOf(play("new", 1_700_000_000_000, 1)))

        val moved = database.withTransaction { dao.repointSong("old", "new") }

        assertEquals(2, moved)
        assertEquals(1L, count("song_id = 'new' AND spotify_track_uri = '${uri(1)}'"))
        assertEquals(1L, count("song_id = 'new' AND spotify_track_uri = '${uri(2)}'"))
        assertEquals(1L, count("song_id = 'new' AND spotify_track_uri IS NULL"))
        // The skipped copy stays under the old song's ID.
        assertEquals(1L, count("song_id = 'old'"))
    }

    /** Apple Music and Tidal plays are the same by song and key, whatever the end; what is there is never changed. */
    @Test fun anotherEndTimeIsTheSameAppleOrTidalPlay() {
        val start = 1_700_000_000_000
        assertEquals(Receipt(2, 0), write("h_FirstDeliv01", listOf(apple("s1", start), tidal("s1", start))))
        val before = table()
        val longer = listOf(apple("s1", start, end = start + 900_000), tidal("s1", start, 300_000))
        assertEquals(Receipt(0, 2), write("h_SecondDeliv2", longer))
        assertEquals(before, table())
        // Another song, another start and the other service are other plays.
        val others = listOf(apple("s2", start), apple("s1", start + 1), tidal("s1", start + 1))
        assertEquals(Receipt(3, 0), write("h_ThirdDelive3", others))
        // A Spotify play with another end time is another play, as ever.
        write("h_FourthDeliv4", listOf(play("s1", start, 1)))
        assertEquals(Receipt(1, 0), write("h_FifthDelive5", listOf(play("s1", start + 1, 1))))
    }

    @Test fun twoRowsWithOneKeyInADeliveryAreOnePlay() {
        val start = 1_700_000_000_000
        // Side by side, and so far apart that they are written in different batches.
        val far = List(900) { play("s1", 1_600_000_000_000 + it * 1_000L, it % 50) }
        val rows = listOf(apple("s1", start), apple("s1", start, 240_000)) + far + apple("s1", start, 250_000)
        assertEquals(Receipt(901, 2), write("h_FirstDeliv01", rows))
        assertEquals(1L, count("spotify_track_uri = 'apple:$start' AND ended_at = ${start + 200_000}"))
        assertEquals(Receipt(0, 903), write("h_SecondDeliv2", rows))
        assertEquals(901L, count("1"))
    }

    @Test fun aMixOfNewAndExistingPlaysAndItsUndoRestoreTheTable() = runBlocking {
        dao.insert(own("s1", 1_700_000_000_000))
        val start = 1_700_000_000_000
        write("h_FirstDeliv01", listOf(play("s1", start, 1), apple("s1", start), tidal("s2", start)))
        val before = table()
        val rows = listOf(
            play("s1", start, 1),
            play("s2", start, 1),
            apple("s1", start),
            apple("s2", start),
            tidal("s2", start),
            tidal("s2", start + 5),
        )
        assertEquals(Receipt(3, 3), write("h_SecondDeliv2", rows))
        assertEquals(before.size + 3, table().size)
        assertEquals(3, undo("h_SecondDeliv2"))
        assertEquals(before, table())
        assertEquals(0, undo("h_SecondDeliv2"))
        assertEquals(before, table())
    }

    /** A row that fails at the very end takes the whole delivery back with it. */
    @Test fun aWriteThatBreaksOffLeavesNothing() {
        val before = table()
        val rows = sequence {
            yield(List(900) { play("s1", 1_600_000_000_000 + it * 1_000L, it % 50) })
            throw IOException("the kept chunk changed")
        }
        val failure = runCatching {
            runBlocking { database.withTransaction { SxmicHistoryWrite.write(dao, "h_FirstDeliv01", rows) } }
        }
        assertEquals(true, failure.isFailure)
        assertEquals(before, table())
    }

    /** The same through the store that the app uses: the transaction is its own. */
    @Test fun theAppsStoreWritesAllOrNothing() = runBlocking {
        val store = AndroidSxmicHistoryStore({ database }, { null })
        val rows = List(900) { play("s1", 1_600_000_000_000 + it * 1_000L, it % 50) }
        val broken = sequence {
            yield(rows)
            throw IOException("the kept chunk changed")
        }
        assertEquals(true, runCatching { store.write("h_FirstDeliv01", broken) }.isFailure)
        assertEquals(emptyList<String>(), table())
        store.write("h_FirstDeliv01", sequenceOf(rows))
        assertEquals(900, table().size)
        store.undo("h_FirstDeliv01")
        assertEquals(emptyList<String>(), table())
    }

    /** What the next start compares after synthX stopped in a write: done in full, or not at all. */
    @Test fun theRecountTellsWhetherADeliveryWasWritten() {
        val start = 1_700_000_000_000
        write("h_FirstDeliv01", listOf(apple("s1", start), play("s1", start, 1)))
        val rows = listOf(apple("s1", start), play("s1", start, 1), play("s2", start, 2), tidal("s2", start))
        fun recount(delivery: String, of: List<SxmicHistoryRow> = rows) = runBlocking {
            database.withTransaction { SxmicHistoryWrite.recount(dao, delivery, sequenceOf(of)) }
        }
        assertEquals(false, recount("h_SecondDeliv2").written)
        assertEquals(true, recount("h_SecondDeliv2", rows.take(2)).written)
        val songs = runBlocking {
            database.withTransaction { SxmicHistoryWrite.write(dao, "h_SecondDeliv2", sequenceOf(rows)) }
        }
        val after = recount("h_SecondDeliv2")
        assertEquals(true, after.written)
        assertEquals(songs, after.songs)
    }

    /** Replace Song with plays of all three services: one that the new song holds stays behind, by its key. */
    @Test fun replaceSongMovesAppleAndTidalPlaysOnce() = runBlocking {
        val start = 1_700_000_000_000
        write("h_OldSongsPla1", listOf(apple("old", start), apple("old", start + 1), tidal("old", start)))
        write("h_NewSongsPla1", listOf(apple("new", start, 240_000)))

        assertEquals(2, database.withTransaction { dao.repointSong("old", "new") })

        assertEquals(1L, count("song_id = 'new' AND spotify_track_uri = 'apple:$start'"))
        assertEquals(1L, count("song_id = 'old'"))
        // Delivered again for the new song: everything is there already.
        val again = listOf(apple("new", start), apple("new", start + 1), tidal("new", start))
        assertEquals(Receipt(0, 3), write("h_TheSameAgain", again))
        // The undo removes what its delivery added, wherever it is now.
        assertEquals(3, undo("h_OldSongsPla1"))
        assertEquals(1L, count("1"))
    }
}
