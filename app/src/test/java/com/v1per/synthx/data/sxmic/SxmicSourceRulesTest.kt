package com.v1per.synthx.data.sxmic

import com.v1per.synthx.testing.ProductionSource
import com.v1per.synthx.ui.testing.TestTimeouts
import org.junit.Rule
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Rules for the sXmic code that are read from the sources:
 * - nothing on PROTOCOL.md section 11's ban list (code, key, nonce, proof, session ID, full fingerprint,
 *   addresses, device key) can be logged, because the sXmic packages contain no logging or printing call at all;
 * - the confirmation and the pin are compared in constant time;
 * - the Settings entry is debug-only and only the debug manifest holds the network permissions.
 */
class SxmicSourceRulesTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm()

    private val sxmicCode: Map<String, String> = ProductionSource.allCode().filterKeys { path ->
        path.replace(File.separatorChar, '/').let {
            it.startsWith("com/v1per/synthx/data/sxmic/") || it.startsWith("com/v1per/synthx/ui/screens/sxmic/")
        }
    }

    @Test fun theScanSeesTheSxmicPackages() {
        assertTrue(sxmicCode.keys.any { it.endsWith("SxmicPairingService.kt") }, "found ${sxmicCode.keys}")
        assertTrue(sxmicCode.keys.any { it.endsWith("SxmicViewModel.kt") }, "found ${sxmicCode.keys}")
    }

    @Test fun theSxmicPackagesNeverLogOrPrint() {
        val logging =
            Regex(
                """\bLog\s*\.\s*(v|d|i|w|e|wtf|println)\s*\(|\bprintln\s*\(|\bprint\s*\(|printStackTrace\s*\(|System\s*\.\s*(out|err)\b|android\.util\.Log\b|\bTimber\b""",
            )
        val offenders = sxmicCode.filterValues { logging.containsMatchIn(it) }.keys
        assertEquals(
            emptySet(),
            offenders,
            "sXmic code must not log: secrets and addresses are banned from logs (PROTOCOL.md 11)",
        )
    }

    @Test fun confirmationAndPinComparisonsAreConstantTime() {
        val protocol = ProductionSource.definingFile("object SxmicProtocol")
        assertTrue(
            Regex(
                """fun constantTimeEquals\([^)]*\): Boolean = MessageDigest\.isEqual\(a, b\)""",
            ).containsMatchIn(protocol),
            "constantTimeEquals must stay MessageDigest.isEqual",
        )
        val verifyConfirm = protocol.substringAfter("fun verifyConfirm(").substringBefore("fun constantTimeEquals")
        assertTrue("return constantTimeEquals(expected, receivedBytes)" in verifyConfirm)
        val tls = ProductionSource.definingFile("class FingerprintTrustManager")
        assertEquals(
            3,
            Regex("""SxmicProtocol\.constantTimeEquals\(""").findAll(tls).count(),
            "trust manager and verifier",
        )
        val compared = Regex("""contentEquals\(|\.equals\(|==\s*expected|expected\s*==|==\s*pinned""")
        val offenders = (sxmicCode.filterKeys { it.endsWith("SxmicTls.kt") || it.endsWith("SxmicProtocol.kt") })
            .filterValues { compared.containsMatchIn(it) }.keys
        assertEquals(emptySet(), offenders)
    }

    @Test fun theSettingsEntryIsDebugOnly() {
        val settings = ProductionSource.code("com/v1per/synthx/ui/screens/settings/SettingsScreen.kt")
        assertEquals(1, Regex("""R\.string\.settings_sxmic""").findAll(settings).count())
        val gated = debugBlocks(settings).filter { "R.string.settings_sxmic" in it }
        assertEquals(1, gated.size, "the sXmic row must sit inside an if (BuildConfig.DEBUG) block")
    }

    @Test fun onlyTheDebugManifestHoldsTheNetworkPermissions() {
        val src = listOf(File("src"), File("app/src")).first(File::isDirectory)
        val main = File(src, "main/AndroidManifest.xml").readText()
        val debug = File(src, "debug/AndroidManifest.xml").readText()
        for (permission in listOf("android.permission.INTERNET", "android.permission.ACCESS_LOCAL_NETWORK")) {
            assertTrue("\"$permission\"" !in main, "$permission must not be in the main manifest yet")
            assertTrue("\"$permission\"" in debug, "$permission must be in the debug manifest")
        }
        listOf("benchmark", "release").forEach { buildType ->
            val manifest = File(src, "$buildType/AndroidManifest.xml")
            if (manifest.isFile) assertTrue("android.permission.INTERNET" !in manifest.readText(), buildType)
        }
    }

    /** The bodies of every `if (BuildConfig.DEBUG) { ... }` block, braces matched. */
    private fun debugBlocks(code: String): List<String> {
        val blocks = mutableListOf<String>()
        var from = 0
        while (true) {
            val start = code.indexOf("if (BuildConfig.DEBUG) {", from)
            if (start < 0) return blocks
            var depth = 0
            var index = code.indexOf('{', start)
            val open = index
            while (index < code.length) {
                when (code[index]) {
                    '{' -> depth++
                    '}' -> if (--depth == 0) break
                }
                index++
            }
            blocks += code.substring(open, index + 1)
            from = index + 1
        }
    }
}
