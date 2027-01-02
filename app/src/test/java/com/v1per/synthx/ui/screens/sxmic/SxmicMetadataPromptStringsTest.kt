package com.v1per.synthx.ui.screens.sxmic

import com.v1per.synthx.ui.testing.TestTimeouts
import org.junit.Rule
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The library information prompt (PROTOCOL.md 7.5) says what leaves the phone, in every variant (both plural forms
 * and the uncounted one): the song details, and since delivered plays the imported plays per song and the list of
 * deliveries. None of them claims that file names stay on the phone: an untagged song's title may be its file name.
 */
class SxmicMetadataPromptStringsTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm()

    private val valuesDir: File = listOf(File("src/main/res/values"), File("app/src/main/res/values"))
        .firstOrNull(File::isDirectory) ?: error("Could not locate the values resource folder")

    /** The prompt's variants by name: the plural forms as `sxmic_prompt_metadata/<quantity>`. */
    private val variants: Map<String, String> by lazy {
        val root = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File(valuesDir, "sxmic_strings.xml")).documentElement
        val strings = root.getElementsByTagName("string").let { list -> (0 until list.length).map { list.item(it) } }
            .map { it as Element }
            .filter { it.getAttribute("name") == "sxmic_prompt_metadata_uncounted" }
            .associate { it.getAttribute("name") to it.textContent }
        val plurals = root.getElementsByTagName("plurals").let { list -> (0 until list.length).map { list.item(it) } }
            .map { it as Element }
            .single { it.getAttribute("name") == "sxmic_prompt_metadata" }
        val items = plurals.getElementsByTagName("item").let { list -> (0 until list.length).map { list.item(it) } }
            .map { it as Element }
            .associate { "sxmic_prompt_metadata/${it.getAttribute("quantity")}" to it.textContent }
        strings + items
    }

    @Test fun everyVariantIsChecked() {
        assertEquals(
            setOf("sxmic_prompt_metadata/one", "sxmic_prompt_metadata/other", "sxmic_prompt_metadata_uncounted"),
            variants.keys,
        )
    }

    @Test fun everyVariantSaysThatImportedPlayCountsAndTheDeliveriesAreSent() {
        for ((name, text) in variants) {
            assertTrue(
                "Also sent: the number of imported plays from each service that each song already has on this phone, " +
                    "and the list of imported-play deliveries this phone holds (their IDs and play counts)." in text,
                "$name: $text",
            )
        }
    }

    @Test fun everyVariantNamesTheSongDetailsAndNeverClaimsFileNamesStay() {
        for ((name, text) in variants) {
            assertTrue(
                "title, artists, album, length, file size and type, album cover and vector status" in text,
                "$name: $text",
            )
            assertTrue("the title may come from the file name" in text, "$name: $text")
            val lower = text.lowercase()
            for (claim in listOf(
                "never file",
                "file names stay",
                "file name stays",
                "file names are not",
                "no file name",
            )) {
                assertFalse(claim in lower, "$name claims file names stay: $text")
            }
        }
    }
}
