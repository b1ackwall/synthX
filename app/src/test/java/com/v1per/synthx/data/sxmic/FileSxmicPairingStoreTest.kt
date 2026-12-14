package com.v1per.synthx.data.sxmic

import com.v1per.synthx.ui.testing.TestTimeouts
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.GeneralSecurityException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The pairing file with a fake key wrapper standing in for the Android Keystore. */
class FileSxmicPairingStoreTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm()

    @get:Rule
    val folder = TemporaryFolder()

    /** Reversible but not the identity, and able to lose its key like a Keystore key after a device transfer. */
    private class FakeWrapper : SecretWrapper {
        var keyPresent = true
        var destroyed = 0

        override fun wrap(plain: ByteArray): ByteArray {
            keyPresent = true
            return plain.map { (it.toInt() xor MASK).toByte() }.toByteArray()
        }

        override fun unwrap(wrapped: ByteArray): ByteArray {
            if (!keyPresent) throw GeneralSecurityException("no key")
            return wrapped.map { (it.toInt() xor MASK).toByte() }.toByteArray()
        }

        override fun destroy() {
            keyPresent = false
            destroyed++
        }
    }

    private val wrapper = FakeWrapper()
    private val directory: File get() = folder.root
    private val store get() = FileSxmicPairingStore(directory, wrapper)
    private val file: File get() = File(directory, FileSxmicPairingStore.FILE_NAME)

    private val pairing = SxmicPairing(
        deviceId = "d_6yuQMIee0j9E",
        deviceName = "Test phone",
        fingerprint = ByteArray(32) { it.toByte() },
        endpoint = SxmicEndpoint("192.168.50.20", 8713),
        heartbeatSeconds = 10,
        deviceKey = "FH80gxmOjqV-XKYIOMt3DefZUd_ZveZzRFcxfZhEhNk",
    )

    @Test fun aSavedPairingLoadsBack() {
        store.save(pairing)
        val loaded = assertNotNull(store.load())
        assertEquals(pairing.deviceId, loaded.deviceId)
        assertEquals(pairing.deviceName, loaded.deviceName)
        assertContentEquals(pairing.fingerprint, loaded.fingerprint)
        assertEquals(pairing.endpoint, loaded.endpoint)
        assertEquals(pairing.heartbeatSeconds, loaded.heartbeatSeconds)
        assertEquals(pairing.deviceKey, loaded.deviceKey)
        assertFalse(File(directory, "${FileSxmicPairingStore.FILE_NAME}.tmp").exists())
    }

    @Test fun theFileHoldsNoPlainDeviceKeyAndTheAddressesAsAList() {
        store.save(pairing)
        val text = file.readText()
        assertFalse(pairing.deviceKey in text, "the device key must only be stored wrapped")
        assertTrue("\"addresses\":[\"192.168.50.20\"]" in text)
        assertTrue("\"port\":8713" in text)
    }

    @Test fun noFileIsNotPaired() {
        assertNull(store.load())
    }

    @Test fun aCorruptFileIsDeletedAndReadsAsNotPaired() {
        directory.mkdirs()
        file.writeText("{not json")
        assertNull(store.load())
        assertFalse(file.exists())
        assertEquals(1, wrapper.destroyed)
    }

    @Test fun aFileWithAWrongFieldIsDeleted() {
        store.save(pairing)
        file.writeText(file.readText().replace("\"version\":1", "\"version\":2"))
        assertNull(store.load())
        assertFalse(file.exists())
    }

    @Test fun anUndecryptableKeyIsDeletedAndReadsAsNotPaired() {
        store.save(pairing)
        wrapper.keyPresent = false
        assertNull(store.load())
        assertFalse(file.exists())
    }

    @Test fun aDecryptedKeyThatIsNotAKeyIsRefused() {
        store.save(SxmicPairing("d_x", "n", pairing.fingerprint, pairing.endpoint, 10, "short"))
        assertNull(store.load())
        assertFalse(file.exists())
    }

    /**
     * "Always allow for this PC" is stored with the pairing: off by default (also for a file written before the
     * field existed), kept when the address changes, only for this PC's device ID, and gone with the pairing.
     */
    @Test fun alwaysAllowIsStoredWithThePairingAndGoesWithIt() {
        store.save(pairing)
        assertFalse(assertNotNull(store.load()).metadataAlwaysAllowed)
        assertFalse(store.allowMetadataAlways("d_AAAAAAAAAAAA"), "another PC's ID changes nothing")
        assertFalse(assertNotNull(store.load()).metadataAlwaysAllowed)
        assertTrue(store.allowMetadataAlways(pairing.deviceId))
        assertTrue(assertNotNull(store.load()).metadataAlwaysAllowed)
        assertTrue("\"metadata_always_allowed\":true" in file.readText())
        assertTrue(store.updateEndpoint(pairing.deviceId, SxmicEndpoint("192.168.50.21", 8713)))
        assertTrue(assertNotNull(store.load()).metadataAlwaysAllowed, "kept when the address changes")
        file.writeText(file.readText().replace(",\"metadata_always_allowed\":true", ""))
        assertFalse(assertNotNull(store.load()).metadataAlwaysAllowed, "an older file reads as not allowed")
        store.clear()
        assertNull(store.load())
        assertFalse(store.allowMetadataAlways(pairing.deviceId), "nothing to allow once unpaired")
    }

    @Test fun clearDeletesTheFileAndTheWrappingKey() {
        store.save(pairing)
        store.clear()
        assertFalse(file.exists())
        assertEquals(1, wrapper.destroyed)
        assertNull(store.load())
    }

    private companion object {
        const val MASK = 0x5A
    }
}
