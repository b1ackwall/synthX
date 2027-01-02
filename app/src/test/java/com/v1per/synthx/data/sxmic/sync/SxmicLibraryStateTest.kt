package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.db.SxmicDeliveryRowsRow
import com.v1per.synthx.data.db.ServicePlaysRow
import com.v1per.synthx.data.db.SxmicSongArtistRow
import com.v1per.synthx.data.db.SxmicSongDetailRow
import com.v1per.synthx.data.db.SxmicSongDetails
import com.v1per.synthx.ui.testing.TestTimeouts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The library fingerprint (PROTOCOL.md 7.18) over synthetic songs: every change a library information fetch would
 * bring gives another value, and everything else, the order of the rows included, gives the same one.
 */
class SxmicLibraryStateTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm()

    @get:Rule
    val folder = TemporaryFolder()

    private fun id(n: Int) = "%064x".format(n)

    private fun row(n: Int) =
        SxmicSongDetailRow(id(n), "Invented $n", "Album $n", 1_000L * n, "content://$n", false, null)

    private val base = SxmicSongDetails(
        songs = listOf(row(1), row(2), row(3)),
        artists = listOf(
            SxmicSongArtistRow(id(1), 0, "Artist A"),
            SxmicSongArtistRow(id(1), 1, "Artist B"),
            SxmicSongArtistRow(id(2), 0, "Artist A"),
        ),
        importedPlays = listOf(ServicePlaysRow(id(1), "spotify", 4)),
        deliveries = listOf(SxmicDeliveryRowsRow("h_AAAAAAAAAAAA", 3), SxmicDeliveryRowsRow("h_BBBBBBBBBBBB", 1)),
    )
    private val art = mapOf(id(1) to "200:1000", id(2) to "300:1000")
    private val versions = mapOf(id(1) to "v1")

    private fun value(
        details: SxmicSongDetails = base,
        art: Map<String, String> = this.art,
        versions: Map<String, String> = this.versions,
    ) = SxmicLibraryState.of(details, SxmicLibraryRest(art, versions)).fingerprint().value

    private fun changed(change: (SxmicSongDetailRow) -> SxmicSongDetailRow) =
        base.copy(songs = base.songs.map { if (it.id == id(2)) change(it) else it })

    @Test fun everyChangeAFetchWouldBringGivesAnotherValue() {
        val changes = mapOf(
            "song added" to value(base.copy(songs = base.songs + row(4))),
            "song removed" to value(base.copy(songs = base.songs.dropLast(1))),
            "song missing" to value(changed { it.copy(isMissing = true, missingSince = 5) }),
            "missing since" to value(changed { it.copy(isMissing = true, missingSince = 6) }),
            "title" to value(changed { it.copy(title = "Edited") }),
            "album" to value(changed { it.copy(albumTitle = "Edited") }),
            "no album" to value(changed { it.copy(albumTitle = null) }),
            "empty album" to value(changed { it.copy(albumTitle = "") }),
            "length" to value(changed { it.copy(duration = 9) }),
            "file" to value(changed { it.copy(filePath = "content://renamed") }),
            "artist renamed" to value(
                base.copy(artists = base.artists.dropLast(1) + SxmicSongArtistRow(id(2), 0, "X")),
            ),
            "artist removed" to value(base.copy(artists = base.artists.dropLast(1))),
            "artists swapped" to value(
                base.copy(
                    artists = base.artists.map {
                        if (it.songId ==
                            id(1)
                        ) {
                            it.copy(position = 1 - it.position)
                        } else {
                            it
                        }
                    },
                ),
            ),
            "cover added" to value(art = art + (id(3) to "100:1000")),
            "cover removed" to value(art = art - id(2)),
            "cover size" to value(art = art + (id(2) to "301:1000")),
            "cover time" to value(art = art + (id(2) to "300:1001")),
            "vector added" to value(versions = versions + (id(2) to "v1")),
            "vector removed" to value(versions = emptyMap()),
            "vector version" to value(versions = mapOf(id(1) to "v2")),
            "plays imported" to value(base.copy(importedPlays = listOf(ServicePlaysRow(id(1), "spotify", 5)))),
            "plays of another song" to
                value(base.copy(importedPlays = base.importedPlays + ServicePlaysRow(id(3), "spotify", 1))),
            "delivery added" to
                value(base.copy(deliveries = base.deliveries + SxmicDeliveryRowsRow("h_CCCCCCCCCCCC", 1))),
            "delivery removed" to value(base.copy(deliveries = base.deliveries.drop(1))),
            "delivery rows" to value(
                base.copy(deliveries = base.deliveries.dropLast(1) + SxmicDeliveryRowsRow("h_BBBBBBBBBBBB", 2)),
            ),
        )
        val all = changes + ("unchanged" to value())
        val same = all.entries.groupBy { it.value }.values.filter { it.size > 1 }.map { group -> group.map { it.key } }
        assertEquals(emptyList(), same)
        assertTrue(Regex("[0-9a-f]{64}").matches(value()))
    }

    @Test fun theSameLibraryGivesTheSameValueInAnyOrder() {
        assertEquals(value(), value())
        val shuffled = SxmicSongDetails(
            base.songs.reversed(),
            base.artists.reversed(),
            base.importedPlays.reversed(),
            base.deliveries.reversed(),
        )
        assertEquals(value(), value(shuffled, art.toList().reversed().toMap()))
        val restored = changed { it.copy(isMissing = true, missingSince = 5) }
            .let { d -> d.copy(songs = d.songs.map { it.copy(isMissing = false, missingSince = null) }) }
        assertEquals(value(), value(restored))
    }

    /** Left-over art, vectors and history of songs no longer in the library are not what a fetch sends. */
    @Test fun whatNoSongOfTheLibraryOwnsDoesNotCount() {
        assertEquals(value(), value(art = art + (id(9) to "1:1"), versions = versions + (id(9) to "v1")))
        assertEquals(
            value(),
            value(base.copy(importedPlays = base.importedPlays + ServicePlaysRow(id(9), "spotify", 7))),
        )
    }

    /** Values next to each other cannot be read another way: text moved between two fields is another library. */
    @Test fun neighbouringFieldsDoNotRunTogether() {
        val joined = value(changed { it.copy(title = "ab", albumTitle = "c") })
        assertNotEquals(joined, value(changed { it.copy(title = "a", albumTitle = "bc") }))
        // Even text that holds the very bytes written between two values: each value's length is hashed too.
        val between = "\u0002" + "\u0000".repeat(Long.SIZE_BYTES)
        assertNotEquals(
            value(changed { it.copy(title = "a${between}b", albumTitle = "c") }),
            value(changed { it.copy(title = "a", albumTitle = "b${between}c") }),
        )
    }

    @Test fun aStateCanBeAskedForOtherVectors() {
        val state = SxmicLibraryState.of(base, SxmicLibraryRest(art, versions))
        assertEquals(value(versions = mapOf(id(3) to "v1")), state.fingerprint(mapOf(id(3) to "v1")).value)
        assertEquals(SxmicLibraryState.VERSION, state.fingerprint().version)
    }

    /** One stamp per `art_<song ID>.jpg`; the full-size art, unfinished files and other names do not count. */
    @Test fun artStampsFollowTheStoredFilesSizeAndTime() {
        val covers = SxmicStoredCovers(folder.root)
        assertEquals(emptyMap(), covers.stamps())
        val file = File(folder.root, "art_${id(1)}.jpg").apply { writeBytes(ByteArray(10)) }
        file.setLastModified(1_700_000_000_000)
        for (name in listOf("art_full_${id(1)}.jpg", "art_${id(2)}.jpg.tmp", "art_${id(2)}.png", "art_short.jpg")) {
            File(folder.root, name).writeBytes(ByteArray(5))
        }
        assertEquals(mapOf(id(1) to "10:1700000000000"), covers.stamps())
        file.setLastModified(1_700_000_001_000)
        assertEquals(mapOf(id(1) to "10:1700000001000"), covers.stamps())
        assertEquals(emptyMap(), SxmicStoredCovers(File(folder.root, "absent")).stamps())
    }

    @Test fun aReadThatFailsGivesNoState() = runBlocking {
        val source = FakeMetadataSource(base)
        val store = FakeVectorStore().apply { rows[id(1)] = "v1" to ByteArray(0) }
        val reader = SxmicLibraryReader(source::read, store, { art }, Dispatchers.Unconfined)
        assertEquals(value(), reader.state()?.fingerprint()?.value)
        source.closedForRestore = true
        assertNull(reader.state())
        assertNull(SxmicLibraryReader(source::read, store, { error("no folder") }, Dispatchers.Unconfined).rest())
        assertFailsWith<kotlin.coroutines.cancellation.CancellationException> {
            orNullOnFailure { throw kotlin.coroutines.cancellation.CancellationException("stop") }
        }
        Unit
    }
}
