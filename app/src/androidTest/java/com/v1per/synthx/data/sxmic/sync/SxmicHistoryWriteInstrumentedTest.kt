package com.v1per.synthx.data.sxmic.sync

import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.v1per.synthx.data.db.ListenHistoryEntity
import com.v1per.synthx.data.db.SynthXDatabase
import com.v1per.synthx.data.sxmic.SxmicHistoryReceipt
import com.v1per.synthx.data.sxmic.SxmicHistoryRow
import com.v1per.synthx.ui.testing.TestTimeouts
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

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

    private fun write(deliveryId: String, rows: List<SxmicHistoryRow>): SxmicHistoryReceipt = runBlocking {
        database.withTransaction { SxmicHistoryWrite.write(dao, deliveryId, rows) }
    }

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
        assertEquals(SxmicHistoryReceipt(3, 0), write("h_FirstDeliv01", rows))
        assertEquals(before, ownRowsDump())
        assertEquals(3L, count("delivery_id = 'h_FirstDeliv01'"))
        assertEquals(1L, count("delivery_id = 'h_FirstDeliv01' AND skipped = 1 AND ms_played = 8000"))
        assertEquals(0L, count("delivery_id IS NOT NULL AND (play_source IS NOT NULL OR source_id IS NOT NULL)"))

        // The same plays again, under the same ID: its receipt again. Under a new ID: all already present.
        assertEquals(SxmicHistoryReceipt(3, 0), write("h_FirstDeliv01", rows))
        assertEquals(SxmicHistoryReceipt(0, 3), write("h_SecondDeliv2", rows))
        // A delivery with one new play and two held ones.
        assertEquals(
            SxmicHistoryReceipt(1, 2),
            write("h_ThirdDelive3", rows.drop(1) + play("s2", 1_700_200_000_000, 3)),
        )
        assertEquals(4L, count("spotify_track_uri IS NOT NULL"))
        assertEquals(before, ownRowsDump())
    }

    @Test fun aLargeDeliveryIsWrittenInBatchesAndCountedWhole() {
        val rows = List(1_234) { play("s${it % 7}", 1_700_000_000_000 + it * 1_000L, it % 50) }
        assertEquals(SxmicHistoryReceipt(1_234, 0), write("h_LargeDelive1", rows))
        assertEquals(SxmicHistoryReceipt(0, 1_234), write("h_LargeDelive2", rows))
        assertEquals(1_234L, count("delivery_id = 'h_LargeDelive1'"))
    }

    @Test fun anUndoRemovesItsOwnDeliveryOnly() = runBlocking {
        dao.insert(own("s1", 1_700_000_000_000))
        val before = ownRowsDump()
        write("h_KeptDeliver1", listOf(play("s1", 1_700_000_000_000, 1)))
        write("h_UndoneDeliv1", listOf(play("s1", 1_700_000_900_000, 2), play("s2", 1_700_000_900_000, 2)))

        assertEquals(2, runBlocking { database.withTransaction { dao.deleteDelivery("h_UndoneDeliv1") } })
        assertEquals(0L, count("delivery_id = 'h_UndoneDeliv1'"))
        assertEquals(1L, count("delivery_id = 'h_KeptDeliver1'"))
        assertEquals(before, ownRowsDump())
        assertEquals(0, runBlocking { database.withTransaction { dao.deleteDelivery("h_UndoneDeliv1") } })
        // After the undo the same plays can be delivered again.
        assertEquals(
            SxmicHistoryReceipt(2, 0),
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
}
