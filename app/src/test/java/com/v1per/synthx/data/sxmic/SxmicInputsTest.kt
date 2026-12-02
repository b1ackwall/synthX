package com.v1per.synthx.data.sxmic

import com.v1per.synthx.ui.testing.TestTimeouts
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The typed address, the device name sent to the PC, and strict base64url. */
class SxmicInputsTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm()

    @Test fun privateAndLoopbackAddressesParseWithTheDefaultOrATypedPort() {
        assertEquals(SxmicEndpoint("192.168.50.20", 8713), SxmicEndpoint.parse("192.168.50.20"))
        assertEquals(SxmicEndpoint("192.168.50.20", 8713), SxmicEndpoint.parse(" 192.168.50.20:8713 "))
        assertEquals(SxmicEndpoint("10.0.2.2", 9001), SxmicEndpoint.parse("10.0.2.2:9001"))
        assertEquals(SxmicEndpoint("172.16.0.1", 8713), SxmicEndpoint.parse("172.16.0.1"))
        assertEquals(SxmicEndpoint("172.31.255.255", 1), SxmicEndpoint.parse("172.31.255.255:1"))
        assertEquals(SxmicEndpoint("127.0.0.1", 65535), SxmicEndpoint.parse("127.0.0.1:65535"))
        assertEquals("192.168.50.20:8713", SxmicEndpoint.parse("192.168.50.20")?.display)
    }

    @Test fun publicNamesMalformedAndOutOfRangeAddressesAreRefused() {
        listOf(
            "", " ", "pc.local", "localhost", "8.8.8.8", "172.32.0.1", "172.15.0.1", "169.254.1.1", "100.64.0.1",
            "192.169.0.1", "192.168.1", "192.168.1.1.1", "192.168.1.256", "192.168.01.1", "192.168.1.1:",
            "192.168.1.1:0", "192.168.1.1:65536", "192.168.1.1:80:80", "192.168.1.1:8a", "[::1]:8713", "fe80::1",
            "１９２.168.1.1", "192.168.1.1/24", "https://192.168.1.1",
        ).forEach { assertNull(SxmicEndpoint.parse(it), "\"$it\"") }
    }

    @Test fun deviceNamesAreCleanedLikeThePcCleansThem() {
        assertEquals("Pixel 9a", SxmicProtocol.cleanDeviceName("  Pixel\t\n 9a  "))
        val rightToLeftOverride = Char(0x202E)
        assertEquals("Ann’s phone", SxmicProtocol.cleanDeviceName("Ann’s$rightToLeftOverride phone\u0007"))
        assertEquals(
            "é".let {
                java.text.Normalizer.normalize(it, java.text.Normalizer.Form.NFC)
            },
            SxmicProtocol.cleanDeviceName("é"),
        )
        assertNull(SxmicProtocol.cleanDeviceName("​\u0000 \t"))
        assertNull(SxmicProtocol.cleanDeviceName(null))
        assertEquals(64, SxmicProtocol.cleanDeviceName("x".repeat(300))?.length)
        val emoji = "🎵".repeat(70)
        val cut = checkNotNull(SxmicProtocol.cleanDeviceName(emoji))
        assertEquals(64, cut.codePointCount(0, cut.length))
    }

    @Test fun base64UrlIsCanonicalUnpaddedAndOfTheRightLength() {
        val bytes = ByteArray(32) { 0xFB.toByte() }
        val text = SxmicProtocol.b64url(bytes)
        assertEquals(43, text.length)
        assertEquals(bytes.toList(), SxmicProtocol.decodeB64url(text, 32)?.toList())
        assertNull(SxmicProtocol.decodeB64url("$text=", 32))
        assertNull(SxmicProtocol.decodeB64url(text, 16))
        assertNull(SxmicProtocol.decodeB64url(text.replace('-', '+'), 32))
        assertNull(SxmicProtocol.decodeB64url("not base64!", 32))
        assertEquals(22, SxmicProtocol.newNonce().length)
    }
}
