package com.v1per.synthx.data.sxmic.sync

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.core.graphics.createBitmap
import androidx.core.graphics.set
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.v1per.synthx.data.sxmic.SxmicSongsLimits
import com.v1per.synthx.ui.testing.TestTimeouts
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * The covers made with Android's own BitmapFactory (PROTOCOL.md 7.15, "Covers"): art like synthX's stored art (up to
 * 1000 px, JPEG quality 90) becomes a JPEG of at most `cover_px` on its longest edge and at most `max_cover_bytes`,
 * that passes the PC's check and has no EXIF. The art is written to the app's cache only.
 */
@RunWith(AndroidJUnit4::class)
class SxmicCoverThumbnailsInstrumentedTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.device()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val directory = File(context.cacheDir, "sxmic-cover-test").apply { mkdirs() }
    private val limits = SxmicSongsLimits.of(null, null, null, null, null, maxCoverBytes = 16_384, coverPx = 160)

    @After fun tearDown() {
        directory.deleteRecursively()
    }

    private fun id(n: Int) = "%064x".format(n)

    /** A [width] by [height] JPEG at quality 90 with a gradient and noise, so it does not compress to nothing. */
    private fun writeArt(n: Int, width: Int, height: Int) {
        val bitmap = createBitmap(width, height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val noise = (x * 7919 + y * 104_729) % 64
                bitmap[x, y] = Color.rgb((x * 255 / width + noise) % 256, (y * 255 / height) % 256, noise * 4)
            }
        }
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)
        bitmap.recycle()
        File(directory, "art_${id(n)}.jpg").writeBytes(out.toByteArray())
    }

    @Test fun storedArtBecomesASmallJpegThatThePcAccepts() {
        writeArt(1, 1000, 1000)
        writeArt(2, 1000, 600)
        writeArt(3, 120, 90)
        val set = SxmicCoverThumbnails(directory).covers(listOf(id(1), id(2), id(3), id(4)), limits)
        assertEquals(setOf(id(1), id(2), id(3)), set.coverIds.keys)
        val expected = mapOf(id(1) to (160 to 160), id(2) to (160 to 96), id(3) to (120 to 90))
        for ((songId, size) in expected) {
            val jpeg = checkNotNull(set.covers[set.coverIds.getValue(songId)])
            assertTrue("${jpeg.size} bytes", jpeg.size <= 16_384)
            assertTrue(SxmicCoverThumbnails.isJpeg(jpeg))
            assertEquals(set.coverIds.getValue(songId), SxmicCoverThumbnails.sha256Hex(jpeg))
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
            assertEquals(songId, size, bounds.outWidth to bounds.outHeight)
            assertTrue("no EXIF segment", !containsExif(jpeg))
        }
    }

    @Test fun theSameArtGivesTheSameCoverAndBrokenArtGivesNone() {
        writeArt(1, 800, 800)
        File(directory, "art_${id(1)}.jpg").copyTo(File(directory, "art_${id(2)}.jpg"))
        File(directory, "art_${id(3)}.jpg").writeBytes(ByteArray(4_000) { it.toByte() })
        val set = SxmicCoverThumbnails(directory).covers(listOf(id(1), id(2), id(3)), limits)
        assertEquals(set.coverIds[id(1)], set.coverIds[id(2)])
        assertEquals(1, set.covers.size)
        assertEquals(setOf(id(1), id(2)), set.coverIds.keys)
        val again = SxmicCoverThumbnails(directory).covers(listOf(id(1)), limits)
        assertEquals("the same art encodes to the same bytes", set.coverIds[id(1)], again.coverIds[id(1)])
    }

    /** An APP1 marker (FF E1) holding "Exif". */
    private fun containsExif(jpeg: ByteArray): Boolean = (0 until jpeg.size - 8).any { i ->
        jpeg[i] == 0xFF.toByte() && jpeg[i + 1] == 0xE1.toByte() &&
            String(jpeg, i + 4, 4, Charsets.US_ASCII) == "Exif"
    }
}
