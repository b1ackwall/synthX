package com.v1per.synthx.data.db

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.v1per.synthx.data.sxmic.SxmicHistoryLimits
import com.v1per.synthx.data.sxmic.sync.SxmicMetadataSnapshot
import com.v1per.synthx.ui.testing.TestTimeouts
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * [SongDao.getSxmicSongDetails], the sXmic song information's read: every song (missing and stale rows included)
 * joined to its album's title, and every artist link with its name and position, against real SQLite.
 */
@RunWith(AndroidJUnit4::class)
class SxmicSongDetailsDaoInstrumentedTest {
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

    private fun song(
        id: String,
        title: String,
        albumId: String?,
        isMissing: Boolean = false,
        path: String = "content://$id",
    ) = SongEntity(
        id = id,
        title = title,
        albumId = albumId,
        duration = 201_000,
        filePath = path,
        albumArtUri = null,
        year = null,
        dateAdded = 1L,
        isMissing = isMissing,
        missingSince = if (isMissing) 1_704_067_200_000 else null,
    )

    @Test fun everySongIsReadWithItsAlbumAndOrderedArtists() = runBlocking {
        database.albumDao().upsertAlbum(AlbumEntity("al1", "Invented Album", null, null))
        val artistNames = listOf("Invented One", "Invented Two", "Invented Three")
        artistNames.forEachIndexed { n, name ->
            database.artistDao().upsertArtist(ArtistEntity("ar$n", name, name.lowercase()))
        }
        val songs = database.songDao()
        songs.upsertSong(song("s1", "Invented Duet", "al1"))
        songs.upsertSong(song("s2", "invented_track_07", null))
        songs.upsertSong(song("s3", "Invented Missing Song", "al1", isMissing = true))
        songs.upsertSong(song("s4", "Retagged", null, path = "stale://retag/s4"))
        // Inserted out of position order: the reader orders by position, never by row order.
        val links = database.songArtistDao()
        links.insertSongArtist(SongArtistEntity("s1", "ar2", 2))
        links.insertSongArtist(SongArtistEntity("s1", "ar0", 0))
        links.insertSongArtist(SongArtistEntity("s1", "ar1", 1))
        links.insertSongArtist(SongArtistEntity("s3", "ar0", 0))

        val details = songs.getSxmicSongDetails(maxDeliveries = 400)

        val byId = details.songs.associateBy { it.id }
        assertEquals(setOf("s1", "s2", "s3", "s4"), byId.keys)
        assertEquals("Invented Album", byId.getValue("s1").albumTitle)
        assertEquals(null, byId.getValue("s2").albumTitle)
        assertEquals(201_000L, byId.getValue("s1").duration)
        assertEquals(true, byId.getValue("s3").isMissing)
        assertEquals(1_704_067_200_000, byId.getValue("s3").missingSince)
        assertEquals("stale://retag/s4", byId.getValue("s4").filePath)
        val s1 = details.artists.filter { it.songId == "s1" }.sortedBy { it.position }
        assertEquals(artistNames, s1.map { it.name })
        assertEquals(listOf(SxmicSongArtistRow("s3", 0, "Invented One")), details.artists.filter { it.songId == "s3" })
        assertEquals(4, details.artists.size)
    }

    /**
     * The history's counts: each song's imported plays per service (rows with a key; synthX's own plays are not
     * counted), and each delivery with its rows, the most recent first (its newest row) and at most the limit.
     */
    @Test fun importedPlaysAndDeliveriesAreCountedFromTheHistory() = runBlocking {
        val history = database.listenHistoryDao()
        history.insert(row("s1", 1, null, null))
        history.insert(row("s1", 2, uri, "h_Bbbbbbbbbbbb"))
        history.insert(row("s1", 3, uri, "h_Aaaaaaaaaaaa"))
        history.insert(row("s1", 3, "apple:1", "h_Aaaaaaaaaaaa"))
        history.insert(row("s2", 4, "tidal:1", "h_Bbbbbbbbbbbb"))
        history.insert(row("s3", 5, null, null))
        history.insert(row("s3", 6, uri, "h_Cccccccccccc"))

        val details = database.songDao().getSxmicSongDetails(maxDeliveries = 2)

        assertEquals(
            setOf(
                ServicePlaysRow("s1", "spotify", 2),
                ServicePlaysRow("s1", "apple_music", 1),
                ServicePlaysRow("s2", "tidal", 1),
                ServicePlaysRow("s3", "spotify", 1),
            ),
            details.importedPlays.toSet(),
        )
        // Newest rows: C (6), B (4), A (3); the oldest is left out at a limit of 2.
        assertEquals(
            listOf(SxmicDeliveryRowsRow("h_Cccccccccccc", 1), SxmicDeliveryRowsRow("h_Bbbbbbbbbbbb", 2)),
            details.deliveries,
        )
    }

    /**
     * With more deliveries than the library information may list (PROTOCOL.md 7.5), the 400 most recent are sent:
     * written in an order unlike their IDs' order, the first one written is the one left out.
     */
    @Test fun moreThan400DeliveriesSendTheMostRecent400() = runBlocking {
        val history = database.listenHistoryDao()
        val ids = List(401) { n -> if (n == 0) "h_Zoldest00000" else "h_A" + n.toString().padStart(11, '0') }
        ids.forEachIndexed { n, id -> history.insert(row("s1", 10_000L + n, uri, id)) }
        history.insert(row("s1", 1, null, null))

        val sent = SxmicMetadataSnapshot.deliveries(
            database.songDao().getSxmicSongDetails(maxDeliveries = SxmicHistoryLimits.MAX_DELIVERIES),
        )

        assertEquals(SxmicHistoryLimits.MAX_DELIVERIES, sent.size)
        assertEquals(ids.drop(1).reversed(), sent.map { it.id })
        assertEquals(false, sent.any { it.id == "h_Zoldest00000" })
    }

    private val uri = "spotify:track:InventedTrackNumber001"

    private fun row(song: String, endedAt: Long, uri: String?, delivery: String?) = ListenHistoryEntity(
        songId = song,
        endedAt = endedAt,
        msPlayed = 1_000,
        reasonStart = "trackdone",
        reasonEnd = "trackdone",
        shuffle = false,
        skipped = false,
        spotifyTrackUri = uri,
        deliveryId = delivery,
    )
}
