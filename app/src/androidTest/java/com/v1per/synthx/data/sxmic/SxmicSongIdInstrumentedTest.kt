package com.v1per.synthx.data.sxmic

import android.content.Context
import androidx.documentfile.provider.DocumentFile
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.v1per.synthx.data.scanner.HashUtils
import com.v1per.synthx.ui.testing.TestTimeouts
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * The sXmic song ID (Appendix A) is the ID synthX's scanner stores: [HashUtils.computeSongId] and [SxmicSongId]
 * agree on files around every boundary, read through Android's own file access. The files are written to the
 * app's cache only.
 */
@RunWith(AndroidJUnit4::class)
class SxmicSongIdInstrumentedTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.device()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val directory = File(context.cacheDir, "sxmic-song-id-test").apply { mkdirs() }

    @After fun tearDown() {
        directory.deleteRecursively()
    }

    @Test fun theScannerAndSxmicAgree() {
        val sizes = listOf(1, 1000, 65_535, 65_536, 65_537, 131_071, 131_072, 131_073, 300_000, 1_048_577)
        for (size in sizes) {
            val bytes = ByteArray(size) { ((size + 31 * it + 7 * (it shr 8)) and 0xFF).toByte() }
            val file = File(directory, "song-$size.flac").apply { writeBytes(bytes) }
            val scanner = HashUtils.computeSongId(DocumentFile.fromFile(file), context)
            assertEquals("size $size", SxmicSongId.of(bytes), scanner)
        }
    }
}
