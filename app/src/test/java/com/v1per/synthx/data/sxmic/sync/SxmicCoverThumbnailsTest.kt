package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.sxmic.SxmicSongsLimits
import com.v1per.synthx.ui.testing.TestTimeouts
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Making the covers of a send (PROTOCOL.md 7.15, "Covers") with a scripted codec: no Android bitmaps. */
class SxmicCoverThumbnailsTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm()

    @get:Rule val folder = TemporaryFolder()

    private val limits = SxmicSongsLimits.of(null, null, null, null, null, maxCoverBytes = 1_000, coverPx = 160)

    /** A codec whose JPEG at each quality is [sizes] bytes (absent: encoding fails); it records what it does. */
    private class ScriptedCodec(private val sizes: Map<Int, Int>) : SxmicThumbnailCodec {
        val decoded = mutableListOf<Pair<String, Int>>()
        val encoded = mutableListOf<Int>()
        var closed = 0

        override fun decode(source: ByteArray, maxEdge: Int): SxmicScaledImage? {
            val text = source.decodeToString()
            decoded += text to maxEdge
            if (text.startsWith("broken")) return null
            return object : SxmicScaledImage {
                override fun jpeg(quality: Int): ByteArray? {
                    encoded += quality
                    return sizes[quality]?.let { jpeg(it, text) }
                }

                override fun close() {
                    closed++
                }
            }
        }

        /** A JPEG-shaped body of [size] bytes that differs per [art]. */
        fun jpeg(size: Int, art: String): ByteArray = ByteArray(size).also { bytes ->
            val start = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
            start.copyInto(bytes)
            art.encodeToByteArray().copyInto(bytes, 3, 0, minOf(art.length, size - 5))
            bytes[size - 2] = 0xFF.toByte()
            bytes[size - 1] = 0xD9.toByte()
        }
    }

    private fun id(n: Int) = "%064x".format(n)

    private fun art(n: Int, content: String) = File(folder.root, "art_${id(n)}.jpg").writeText(content)

    private fun covers(codec: SxmicThumbnailCodec, ids: List<String>, limits: SxmicSongsLimits = this.limits) =
        SxmicCoverThumbnails(folder.root, codec).covers(ids, limits)

    @Test fun eachSongGetsTheSha256OfItsThumbnailAndIdenticalArtIsDecodedOnce() {
        art(1, "album A")
        art(2, "album A")
        art(3, "album B")
        val codec = ScriptedCodec(mapOf(80 to 400))
        val set = covers(codec, listOf(id(1), id(2), id(3)))
        val a = codec.jpeg(400, "album A")
        val b = codec.jpeg(400, "album B")
        val idA = SxmicCoverThumbnails.sha256Hex(a)
        val idB = SxmicCoverThumbnails.sha256Hex(b)
        assertEquals(mapOf(id(1) to idA, id(2) to idA, id(3) to idB), set.coverIds)
        assertEquals(listOf(idA, idB), set.covers.keys.toList(), "each distinct cover once, in first-use order")
        assertContentEquals(a, set.covers.getValue(idA))
        assertEquals(listOf("album A" to 160, "album B" to 160), codec.decoded, "identical art is decoded once")
        assertEquals(2, codec.closed, "every decoded image is released")
    }

    @Test fun quality60IsTriedWhenQuality80IsTooLargeThenNoCover() {
        art(1, "big at 80")
        val fits60 = ScriptedCodec(mapOf(80 to 1_001, 60 to 900))
        val set = covers(fits60, listOf(id(1)))
        assertEquals(listOf(80, 60), fits60.encoded)
        assertEquals(900, set.covers.values.single().size)
        val neither = ScriptedCodec(mapOf(80 to 2_000, 60 to 1_001))
        val none = covers(neither, listOf(id(1)))
        assertEquals(emptyMap(), none.coverIds)
        assertEquals(emptyMap(), none.covers)
        assertEquals(1, neither.closed)
    }

    @Test fun aSongWithoutReadableArtHasNoCoverAndThatIsNoError() {
        art(2, "broken art")
        art(3, "good")
        File(folder.root, "art_${id(4)}.png").writeText("legacy png art")
        File(folder.root, "art_full_${id(5)}.jpg").writeText("full-size art")
        val codec = ScriptedCodec(mapOf(80 to 300))
        val set = covers(codec, listOf(id(1), id(2), id(3), id(4), id(5)))
        assertEquals(setOf(id(3)), set.coverIds.keys)
        assertEquals(listOf("broken art", "good"), codec.decoded.map { it.first }, "only art_<id>.jpg is read")
    }

    @Test fun aPcThatTakesNoCoversGetsNoneAndNothingIsRead() {
        art(1, "album A")
        val codec = ScriptedCodec(mapOf(80 to 300))
        val set = covers(codec, listOf(id(1)), SxmicSongsLimits.DEFAULT)
        assertSame(SxmicCoverSet.NONE, set)
        assertEquals(emptyList(), codec.decoded)
    }

    @Test fun onlySongIdsBecomeFileNames() {
        File(folder.root, "art_..").mkdirs()
        art(0xabc, "album A")
        val codec = ScriptedCodec(mapOf(80 to 300))
        val set = covers(codec, listOf("..", "../art_x", id(0xabc).uppercase(), ""))
        assertEquals(emptyMap(), set.coverIds)
        assertEquals(emptyList(), codec.decoded)
    }

    @Test fun aThumbnailThatFailsThePcsCheckIsNotSent() {
        art(1, "tiny")
        val set = covers(ScriptedCodec(mapOf(80 to 100, 60 to 90)), listOf(id(1)))
        assertEquals(emptyMap(), set.coverIds, "under 125 bytes the PC answers cover_invalid")
    }

    @Test fun theSampleSizeKeepsTheLongestEdgeAtLeastTheCoverSize() {
        assertEquals(1, SxmicCoverThumbnails.sampleSize(300, 200, 160))
        assertEquals(2, SxmicCoverThumbnails.sampleSize(320, 200, 160))
        assertEquals(4, SxmicCoverThumbnails.sampleSize(1000, 1000, 160))
        assertEquals(4, SxmicCoverThumbnails.sampleSize(700, 1000, 160))
        assertEquals(1, SxmicCoverThumbnails.sampleSize(100, 50, 160))
        for ((w, h) in listOf(1000 to 1000, 999 to 333, 161 to 161, 5000 to 40)) {
            val sample = SxmicCoverThumbnails.sampleSize(w, h, 160)
            assertTrue(maxOf(w, h) / sample >= 160, "$w x $h by $sample")
        }
    }

    @Test fun theScaledSizeFitsTheLongestEdgeAndKeepsTheAspect() {
        assertEquals(160 to 160, SxmicCoverThumbnails.scaledSize(250, 250, 160))
        assertEquals(160 to 90, SxmicCoverThumbnails.scaledSize(320, 180, 160))
        assertEquals(53 to 160, SxmicCoverThumbnails.scaledSize(333, 999, 160))
        assertEquals(120 to 80, SxmicCoverThumbnails.scaledSize(120, 80, 160), "smaller art is never enlarged")
        assertEquals(160 to 1, SxmicCoverThumbnails.scaledSize(5000, 10, 160), "an edge is never 0")
    }

    @Test fun theLimitsClampTheCoverSettings() {
        val big = SxmicSongsLimits.of(null, null, null, null, null, maxCoverBytes = 1 shl 20, coverPx = 50_000)
        assertEquals(16_384, big.maxCoverBytes, "the HTTP client sends at most 16 KiB")
        assertEquals(SxmicSongsLimits.MAX_COVER_PX, big.coverPx)
        val unnamed = SxmicSongsLimits.of(null, null, null, null, null, maxCoverBytes = 9_000, coverPx = null)
        assertEquals(SxmicSongsLimits.COVER_PX, unnamed.coverPx)
        assertEquals(null, SxmicSongsLimits.DEFAULT.maxCoverBytes)
    }
}
