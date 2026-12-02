package com.v1per.synthx.data.sxmic

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.v1per.synthx.ui.testing.TestTimeouts
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.GeneralSecurityException

/**
 * [KeystoreSecretWrapper] and [FileSxmicPairingStore] against the real Android Keystore. Uses its own key alias and
 * a folder under the app's cache, so the app's own pairing and key are never touched.
 */
@RunWith(AndroidJUnit4::class)
class KeystoreSxmicPairingStoreInstrumentedTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.device()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val wrapper = KeystoreSecretWrapper(alias = "sxmic_device_key_wrap_test")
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
        assertThrows(GeneralSecurityException::class.java) { wrapper.unwrap(wrapped) }
    }

    @Test fun withTheKeyGoneTheCiphertextCannotBeRead() {
        val wrapped = wrapper.wrap(byteArrayOf(1, 2, 3))
        wrapper.destroy()
        assertThrows(GeneralSecurityException::class.java) { wrapper.unwrap(wrapped) }
    }

    @Test fun theStoreRoundTripsThroughTheKeystore() {
        val store = FileSxmicPairingStore(directory, wrapper)
        store.save(pairing)
        val loaded = checkNotNull(store.load()) { "the saved pairing must load back" }
        assertEquals(pairing.deviceKey, loaded.deviceKey)
        assertArrayEquals(pairing.fingerprint, loaded.fingerprint)
        assertFalse(pairing.deviceKey in File(directory, FileSxmicPairingStore.FILE_NAME).readText())
    }

    @Test fun aFileWhoseKeystoreKeyIsGoneReadsAsNotPairedAndIsDeleted() {
        val store = FileSxmicPairingStore(directory, wrapper)
        store.save(pairing)
        wrapper.destroy()
        assertNull(store.load())
        assertFalse(File(directory, FileSxmicPairingStore.FILE_NAME).exists())
    }

    @Test fun clearForgetsTheFileAndTheKey() {
        val store = FileSxmicPairingStore(directory, wrapper)
        store.save(pairing)
        val wrapped = wrapper.wrap(byteArrayOf(9))
        store.clear()
        assertNull(store.load())
        assertThrows(GeneralSecurityException::class.java) { wrapper.unwrap(wrapped) }
    }
}
