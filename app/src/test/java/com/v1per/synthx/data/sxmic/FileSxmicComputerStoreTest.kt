package com.v1per.synthx.data.sxmic

import com.v1per.synthx.ui.testing.TestTimeouts
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.security.KeyStoreException
import java.security.ProviderException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The computers' files with a fake key wrapper standing in for the Android Keystore. */
class FileSxmicComputerStoreTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm()

    @get:Rule
    val folder = TemporaryFolder()

    /** Reversible but not the identity, able to lose its key like a Keystore key, or to fail for a while. */
    private class FakeWrapper : SecretWrapper {
        var keyPresent = true
        var failing: Exception? = null
        var destroyed = 0

        override fun wrap(plain: ByteArray): ByteArray {
            keyPresent = true
            return plain.map { (it.toInt() xor MASK).toByte() }.toByteArray()
        }

        override fun unwrap(wrapped: ByteArray): ByteArray {
            failing?.let { throw it }
            if (!keyPresent) throw SxmicKeyLostException("no key")
            return wrapped.map { (it.toInt() xor MASK).toByte() }.toByteArray()
        }

        override fun destroy() {
            keyPresent = false
            destroyed++
        }
    }

    private val wrapper = FakeWrapper()
    private val store get() = FileSxmicComputerStore(folder.root, wrapper)
    private val directory get() = File(folder.root, "sxmic_computers")
    private val legacy get() = File(folder.root, "sxmic_pairing.json")

    private fun computer(seed: Int, name: String? = "Example $seed") = SxmicComputer(
        SxmicPairing(
            deviceId = "d_6yuQMIee0j9$seed",
            deviceName = "Test phone",
            fingerprint = ByteArray(32) { (it + seed).toByte() },
            endpoint = SxmicEndpoint("192.168.50.2$seed", 8713),
            heartbeatSeconds = 10,
            deviceKey = KEY,
        ),
        name,
        lastUsedMillis = 1_000L + seed,
    )

    private val pc = computer(1)
    private val laptop = computer(2)

    private fun fileOf(computer: SxmicComputer) = File(directory, "${computer.id}.json")

    private fun loaded(id: String) = assertNotNull(store.load().computers.firstOrNull { it.id == id })

    private fun assertSame(expected: SxmicComputer, actual: SxmicComputer) {
        assertEquals(expected.pairing.deviceId, actual.pairing.deviceId)
        assertEquals(expected.pairing.deviceName, actual.pairing.deviceName)
        assertContentEquals(expected.pairing.fingerprint, actual.pairing.fingerprint)
        assertEquals(expected.pairing.endpoint, actual.pairing.endpoint)
        assertEquals(expected.pairing.heartbeatSeconds, actual.pairing.heartbeatSeconds)
        assertEquals(expected.pairing.deviceKey, actual.pairing.deviceKey)
        assertEquals(expected.pairing.metadataAlwaysAllowed, actual.pairing.metadataAlwaysAllowed)
        assertEquals(expected.name, actual.name)
        assertEquals(expected.lastUsedMillis, actual.lastUsedMillis)
    }

    /** The one pairing file of earlier versions, as they wrote it. */
    private fun writeLegacy(extra: String = ",\"metadata_always_allowed\":true") {
        val wrapped = SxmicProtocol.b64url(wrapper.wrap(KEY.toByteArray()))
        legacy.writeText(
            """{"version":1,"device_id":"${pc.pairing.deviceId}","device_name":"Test phone",""" +
                """"fingerprint":"${SxmicProtocol.b64url(pc.pairing.fingerprint)}","addresses":["192.168.50.21"],""" +
                """"port":8713,"heartbeat_s":10,"device_key_wrapped":"$wrapped"$extra}""",
        )
    }

    @Test fun eachComputerHasItsOwnFileNamedByItsCertificate() {
        store.save(pc)
        store.save(laptop)
        assertEquals(setOf("${pc.id}.json", "${laptop.id}.json"), directory.list()!!.toSet())
        assertTrue(Regex("[0-9a-f]{64}").matches(pc.id))
        assertSame(pc, loaded(pc.id))
        assertSame(laptop, loaded(laptop.id))
    }

    @Test fun theFileHoldsNoPlainDeviceKeyAndTheAddressesAsAList() {
        store.save(pc)
        val text = fileOf(pc).readText()
        assertFalse(KEY in text, "the device key must only be stored wrapped")
        assertTrue("\"addresses\":[\"192.168.50.21\"]" in text)
        assertTrue("\"port\":8713" in text)
    }

    @Test fun nothingSavedIsNoComputer() {
        val saved = store.load()
        assertEquals(0, saved.computers.size + saved.damaged + saved.locked)
    }

    @Test fun aDamagedRecordAffectsOnlyItselfAndIsReported() {
        store.save(pc)
        store.save(laptop)
        fileOf(pc).writeText("{not json")
        val saved = store.load()
        assertEquals(listOf(laptop.id), saved.computers.map { it.id })
        assertEquals(1, saved.damaged)
        assertEquals(0, saved.locked)
        assertTrue(fileOf(pc).exists(), "still reported on the next visit")
        assertEquals(0, wrapper.destroyed, "the laptop needs the key")
        store.save(computer(3))
        assertEquals(0, store.load().damaged, "pairing again settles it")
        assertEquals(2, store.load().computers.size)
    }

    @Test fun wrongFieldsAreDamaged() {
        val breaks = listOf<(String) -> String>(
            { it.replace("\"version\":1", "\"version\":2") },
            { it.replace("\"addresses\":[\"192.168.50.21\"]", "\"addresses\":[]") },
            {
                it.replace(
                    SxmicProtocol.b64url(pc.pairing.fingerprint),
                    SxmicProtocol.b64url(laptop.pairing.fingerprint),
                )
            },
            { it.replace(Regex("\"device_key_wrapped\":\"[^\"]+\""), "\"device_key_wrapped\":\"AAAA\"") },
        )
        for ((index, damage) in breaks.withIndex()) {
            store.save(pc)
            fileOf(pc).writeText(damage(fileOf(pc).readText()))
            assertEquals(1, store.load().damaged, "case $index")
            assertEquals(0, store.load().computers.size, "case $index")
        }
    }

    @Test fun aLostKeyIsDamagedButATemporaryKeystoreFailureDeletesNothing() {
        store.save(pc)
        store.save(laptop)
        val files = directory.list()!!.toSet()
        val temporary = listOf(
            KeyStoreException("busy"),
            ProviderException("busy"),
            IOException("busy"),
            IllegalStateException("busy"),
        )
        for (failure in temporary) {
            wrapper.failing = failure
            val saved = store.load()
            assertEquals(2, saved.locked, "$failure")
            assertEquals(0, saved.damaged, "$failure")
            assertEquals(files, directory.list()!!.toSet(), "$failure")
        }
        assertEquals(0, wrapper.destroyed)
        wrapper.failing = null
        assertEquals(2, store.load().computers.size, "back once the Keystore works")
        wrapper.keyPresent = false
        assertEquals(2, store.load().damaged)
    }

    @Test fun changesTouchOneFieldOfOneComputerAndKeepItsKey() {
        store.save(pc)
        store.save(laptop)
        assertTrue(store.updateEndpoint(pc.id, SxmicEndpoint("192.168.50.99", 9000)))
        assertTrue(store.allowMetadataAlways(pc.id))
        assertTrue(store.noteConnected(pc.id, "Renamed", 5_000L))
        val changed = loaded(pc.id)
        assertEquals(SxmicEndpoint("192.168.50.99", 9000), changed.pairing.endpoint)
        assertTrue(changed.pairing.metadataAlwaysAllowed)
        assertEquals("Renamed", changed.name)
        assertEquals(5_000L, changed.lastUsedMillis)
        assertEquals(KEY, changed.pairing.deviceKey)
        assertSame(laptop, loaded(laptop.id))
        assertFalse(store.allowMetadataAlways("0".repeat(64)), "nothing to change for an unknown computer")
    }

    @Test fun theSharedKeyGoesOnlyWithTheLastComputer() {
        store.save(pc)
        store.save(laptop)
        store.remove(pc.id)
        assertEquals(0, wrapper.destroyed)
        assertSame(laptop, loaded(laptop.id))
        store.remove(laptop.id)
        assertEquals(1, wrapper.destroyed)
        assertEquals(emptyList(), directory.list()!!.toList())
    }

    @Test fun anotherRecordThatCannotBeReadNowKeepsTheSharedKey() {
        store.save(pc)
        store.save(laptop)
        wrapper.failing = ProviderException("busy")
        store.remove(pc.id)
        assertEquals(0, wrapper.destroyed)
    }

    @Test fun theOnePairingOfEarlierVersionsIsMovedWithItsWrappedKeyUnchanged() {
        writeLegacy()
        val wrapped = Regex("\"device_key_wrapped\":\"[^\"]+\"").find(legacy.readText())!!.value
        val moved = loaded(pc.id)
        assertEquals(KEY, moved.pairing.deviceKey)
        assertEquals(pc.pairing.deviceId, moved.pairing.deviceId)
        assertTrue(moved.pairing.metadataAlwaysAllowed)
        assertNull(moved.name)
        assertNull(moved.lastUsedMillis)
        assertTrue(wrapped in fileOf(pc).readText(), "the wrapped key is copied, not made again")
        assertFalse(legacy.exists())
        assertEquals(listOf("${pc.id}.json"), directory.list()!!.toList())
        assertEquals(KEY, loaded(pc.id).pairing.deviceKey, "and it stays")
    }

    @Test fun anOlderFileWithoutTheChoiceIsMovedToo() {
        writeLegacy(extra = "")
        assertFalse(loaded(pc.id).pairing.metadataAlwaysAllowed)
    }

    @Test fun aMoveCutOffAnywhereIsDoneAgain() {
        writeLegacy()
        directory.mkdirs()
        File(directory, "${pc.id}.json.tmp").writeText("{half")
        assertEquals(KEY, loaded(pc.id).pairing.deviceKey, "cut off before the rename")

        writeLegacy()
        store.noteConnected(pc.id, "Renamed", 9_000L)
        assertEquals("Renamed", loaded(pc.id).name, "cut off before the old file went: the new one is newer")
        assertFalse(legacy.exists())

        writeLegacy()
        fileOf(pc).writeText("{half")
        assertEquals(KEY, loaded(pc.id).pairing.deviceKey, "an unreadable new file is replaced by the old one")
        assertFalse(legacy.exists())
    }

    @Test fun aMoveThatCannotBeWrittenKeepsTheOldFileInUse() {
        writeLegacy()
        directory.writeText("a file where the folder should be")
        val saved = store.load()
        assertEquals(listOf(pc.id), saved.computers.map { it.id })
        assertTrue(legacy.exists())
        directory.delete()
        assertEquals(KEY, loaded(pc.id).pairing.deviceKey)
        assertFalse(legacy.exists(), "moved on the next visit")
    }

    @Test fun aTemporaryKeystoreFailureDuringTheMoveLosesNothing() {
        writeLegacy()
        wrapper.failing = ProviderException("busy")
        assertEquals(1, store.load().locked)
        wrapper.failing = null
        assertEquals(KEY, loaded(pc.id).pairing.deviceKey)
    }

    private companion object {
        const val MASK = 0x5A
        const val KEY = "FH80gxmOjqV-XKYIOMt3DefZUd_ZveZzRFcxfZhEhNk"
    }
}
