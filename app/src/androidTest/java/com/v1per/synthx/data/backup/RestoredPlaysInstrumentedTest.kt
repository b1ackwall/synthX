package com.v1per.synthx.data.backup

import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.v1per.synthx.data.db.ListenHistoryEntity
import com.v1per.synthx.data.db.SynthXDatabase
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** A real backup and restore of a listening history with imported plays of all three services. */
@RunWith(AndroidJUnit4::class)
class RestoredPlaysInstrumentedTest : PhaseBRestoreTestBase() {
    private fun play(key: String?, endedAt: Long, delivery: String?) = ListenHistoryEntity(
        songId = "song-a",
        endedAt = endedAt,
        msPlayed = 200_000,
        reasonStart = "unknown",
        reasonEnd = "trackdone",
        shuffle = false,
        skipped = false,
        spotifyTrackUri = key,
        deliveryId = delivery,
    )

    /** Every row comes back as it was, and a restored play is known again by its key. */
    @Test fun importedPlaysSurviveABackupAndARestore() = runBlocking {
        createLive("live")
        val dao = SynthXDatabase.getInstance(context).listenHistoryDao()
        dao.insert(play(null, 1_700_000_000_000, null))
        dao.insertImported(
            listOf(
                play("spotify:track:InventedTrackNumber001", 1_700_000_000_000, "h_FirstDeliv01"),
                play("apple:1699999800000", 1_700_000_000_000, "h_FirstDeliv01"),
                play("tidal:1699999800000", 1_700_000_000_000, "h_FirstDeliv01"),
            ),
        )
        val before = dao.getAll()
        val backup = ownedFile(validBackupName())
        BackupSnapshotter.createFromRoom(SynthXDatabase.getInstance(context).openHelper.writableDatabase, backup)
        // After the backup the delivery is undone; the restore brings it back.
        SynthXDatabase.getInstance(context).withTransaction { dao.deleteDelivery("h_FirstDeliv01") }

        assertTrue(execute(backup, metadata(backup)).isSuccess)

        val name = "phaseb-restored-${UUID.randomUUID()}.db"
        registeredDatabaseNames += name
        liveFile().copyTo(context.getDatabasePath(name))
        val restored = SynthXDatabase.createStandalone(context, name)
        try {
            assertEquals(before, restored.listenHistoryDao().getAll())
            val keys = listOf("apple:1699999800000", "tidal:1699999800000")
            assertEquals(keys, restored.listenHistoryDao().importedPlays("song-a", keys).map { it.key }.sorted())
        } finally {
            restored.close()
        }
    }
}
