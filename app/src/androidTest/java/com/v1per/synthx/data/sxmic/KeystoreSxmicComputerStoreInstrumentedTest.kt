package com.v1per.synthx.data.sxmic

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.v1per.synthx.ui.testing.TestTimeouts
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * [KeystoreSecretWrapper] and [FileSxmicComputerStore] against the real Android Keystore. Uses its own key alias and
 * a folder under the app's cache, so the app's own pairing and key are never touched.
 */
@RunWith(AndroidJUnit4::class)
class KeystoreSxmicComputerStoreInstrumentedTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.device()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val wrapper = KeystoreSecretWrapper(alias = ALIAS)
    private lateinit var directory: File

    private val pairing = SxmicPairing(
        deviceId = "d_6yuQMIee0j9E",
        deviceName = "Test phone",
        fingerprint = ByteArray(32) { it.toByte() },
        endpoint = SxmicEndpoint("192.168.50.20", 8713),
        heartbeatSeconds = 10,
        deviceKey = "FH80gxmOjqV-XKYIOMt3DefZUd_ZveZzRFcxfZhEhNk",
    )

    @Before fun setUp() {
        directory = File(context.cacheDir, "sxmic-store-test").apply {
            deleteRecursively()
            mkdirs()
        }
        wrapper.destroy()
    }

    @After fun tearDown() {
        wrapper.destroy()
        directory.deleteRecursively()
    }

    @Test fun wrappedBytesRoundTripAndAreNotThePlainBytes() {
        val plain = pairing.deviceKey.toByteArray(Charsets.US_ASCII)
        val wrapped = wrapper.wrap(plain)
        assertFalse(wrapped.toList().windowed(plain.size).any { it == plain.toList() })
        assertArrayEquals(plain, wrapper.unwrap(wrapped))
    }

    @Test fun aTamperedCiphertextIsRefused() {
        val wrapped = wrapper.wrap(byteArrayOf(1, 2, 3))
        wrapped[wrapped.lastIndex] = (wrapped.last().toInt() xor 1).toByte()
        assertThrows(SxmicKeyLostException::class.java) { wrapper.unwrap(wrapped) }
    }

    @Test fun withTheKeyGoneTheCiphertextCannotBeRead() {
        val wrapped = wrapper.wrap(byteArrayOf(1, 2, 3))
        wrapper.destroy()
        assertThrows(SxmicKeyLostException::class.java) { wrapper.unwrap(wrapped) }
    }

    @Test fun theStoreRoundTripsThroughTheKeystore() {
        val store = FileSxmicComputerStore(directory, wrapper)
        store.save(SxmicComputer(pairing, "Example PC", 1_000L))
        val loaded = store.load().computers.single()
        assertEquals(pairing.deviceKey, loaded.pairing.deviceKey)
        assertArrayEquals(pairing.fingerprint, loaded.pairing.fingerprint)
        assertEquals("Example PC", loaded.name)
        val file = File(File(directory, FileSxmicComputerStore.DIRECTORY), "${loaded.id}.json")
        assertFalse(pairing.deviceKey in file.readText())
    }

    /**
     * The update from the version that kept one pairing: its file, exactly as that version wrote it with the Keystore
     * key it made, becomes the first saved computer without pairing again.
     */
    @Test fun thePairingOfTheOneComputerVersionIsKept() {
        val wrapped = SxmicProtocol.b64url(wrapper.wrap(pairing.deviceKey.toByteArray(Charsets.US_ASCII)))
        val old = File(directory, "sxmic_pairing.json")
        old.writeText(
            """{"version":1,"device_id":"${pairing.deviceId}","device_name":"Test phone",""" +
                """"fingerprint":"${SxmicProtocol.b64url(pairing.fingerprint)}","addresses":["192.168.50.20"],""" +
                """"port":8713,"heartbeat_s":10,"device_key_wrapped":"$wrapped","metadata_always_allowed":true}""",
        )
        // Twice: the first load moves the file, the second one is every start after it.
        repeat(2) {
            val saved = FileSxmicComputerStore(directory, KeystoreSecretWrapper(alias = ALIAS)).load()
            assertEquals(0, saved.damaged + saved.locked)
            val kept = saved.computers.single()
            assertEquals(pairing.deviceKey, kept.pairing.deviceKey)
            assertEquals(pairing.deviceId, kept.pairing.deviceId)
            assertEquals(pairing.endpoint, kept.pairing.endpoint)
            assertArrayEquals(pairing.fingerprint, kept.pairing.fingerprint)
            assertTrue(kept.pairing.metadataAlwaysAllowed)
            assertFalse(old.exists())
        }
    }

    @Test fun aLostKeystoreKeyIsReportedAndTheFileIsLeft() {
        val store = FileSxmicComputerStore(directory, wrapper)
        store.save(SxmicComputer(pairing))
        wrapper.destroy()
        val saved = store.load()
        assertEquals(1, saved.damaged)
        assertEquals(0, saved.computers.size)
    }

    @Test fun removingTheLastComputerForgetsTheKey() {
        val store = FileSxmicComputerStore(directory, wrapper)
        store.save(SxmicComputer(pairing))
        val wrapped = wrapper.wrap(byteArrayOf(9))
        store.remove(pairing.computerId)
        assertEquals(0, store.load().computers.size)
        assertThrows(SxmicKeyLostException::class.java) { wrapper.unwrap(wrapped) }
    }

    private companion object {
        const val ALIAS = "sxmic_device_key_wrap_test"
    }
}
