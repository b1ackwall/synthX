package com.v1per.synthx.data.sxmic

import com.v1per.synthx.ui.testing.TestTimeouts
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** What counts as an sXmic computer among the announcements on the network. */
class SxmicAnnouncementTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm()

    private val txt = mapOf("v" to "1", "id" to "1a2b3c4d")
    private val here = listOf("192.168.50.20")

    private fun found(id: String, vararg hosts: String) = SxmicFoundComputer(id, hosts.map { SxmicEndpoint(it, 8713) })

    @Test fun aFullAnnouncementIsRead() {
        assertEquals(found("1a2b3c4d", "192.168.50.20"), SxmicAnnouncement.read(txt, here, 8713))
    }

    @Test fun anotherFormatOrABadIdIsNotAComputer() {
        assertNull(SxmicAnnouncement.read(txt - "v", here, 8713))
        assertNull(SxmicAnnouncement.read(txt + ("v" to "2"), here, 8713))
        assertNull(SxmicAnnouncement.read(txt - "id", here, 8713))
        for (id in listOf("", "1a2b3c4", "1a2b3c4d5", "1A2B3C4D", "1a2b3c4x", "1a2b3c4d\n")) {
            assertNull(SxmicAnnouncement.read(txt + ("id" to id), here, 8713), "ID \"$id\"")
        }
    }

    @Test fun onlyPrivateAddressesOfOtherDevicesCount() {
        val addresses = listOf("8.8.8.8", "127.0.0.1", "100.64.0.1", "169.254.1.1", "10.20.30.40", "192.168.50.20")
        assertEquals(found("1a2b3c4d", "10.20.30.40", "192.168.50.20"), SxmicAnnouncement.read(txt, addresses, 8713))
        assertNull(SxmicAnnouncement.read(txt, addresses.take(4), 8713))
        assertNull(SxmicAnnouncement.read(txt, here, 0))
    }

    @Test fun aComputerIsListedOnceHoweverOftenItIsAnnounced() {
        val merged = SxmicAnnouncement.merge(
            listOf(
                found("1a2b3c4d", "192.168.50.20"),
                found("99999999", "192.168.50.30"),
                found("1a2b3c4d", "192.168.50.20", "10.20.30.40"),
            ),
        )
        assertEquals(
            listOf(found("1a2b3c4d", "192.168.50.20", "10.20.30.40"), found("99999999", "192.168.50.30")),
            merged,
        )
    }
}
