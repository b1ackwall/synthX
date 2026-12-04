package com.v1per.synthx.data.repository

import com.v1per.synthx.ui.testing.TestTimeouts
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class QueueSourceTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm()

    @Test
    fun storedValuesAreTheSixSources() {
        assertEquals(
            listOf("playlist", "album", "artist", "songs", "starred", "recently_added"),
            PlaySource.entries.map { it.storedValue },
        )
    }

    @Test
    fun onlyPlaylistAlbumAndArtistKeepASourceId() {
        assertEquals("p1", QueueSource.playlist("p1").sourceId)
        assertEquals("al", QueueSource.album("al").sourceId)
        assertEquals("ar", QueueSource.artist("ar").sourceId)
        assertNull(QueueSource.of(PlaySource.SONGS, "x").sourceId)
        assertNull(QueueSource.STARRED.sourceId)
        assertNull(QueueSource.RECENTLY_ADDED.sourceId)
        assertFailsWith<IllegalArgumentException> { QueueSource(PlaySource.SONGS, "x") }
    }

    @Test
    fun storedRowsReadBack() {
        assertEquals(QueueSource.album("al"), QueueSource.fromStored("album", "al"))
        assertEquals(QueueSource.STARRED, QueueSource.fromStored("starred", "ignored"))
        assertNull(QueueSource.fromStored(null, null))
        assertNull(QueueSource.fromStored("search", null))
    }
}
