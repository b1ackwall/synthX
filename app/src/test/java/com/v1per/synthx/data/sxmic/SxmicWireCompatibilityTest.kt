package com.v1per.synthx.data.sxmic

import com.v1per.synthx.data.sxmic.sync.FakeHistoryStore
import com.v1per.synthx.data.sxmic.sync.SxmicKeptPlaysStore
import java.io.File
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.v1per.synthx.R
import com.v1per.synthx.data.sxmic.sync.NoTransactionLog
import com.v1per.synthx.data.sxmic.sync.SxmicHistoryRunState
import com.v1per.synthx.data.sxmic.sync.SxmicHistoryRunner
import com.v1per.synthx.data.sxmic.sync.SxmicMetadataRunner
import com.v1per.synthx.data.sxmic.sync.SxmicMetadataSendState
import com.v1per.synthx.data.sxmic.sync.SxmicCancelStore
import com.v1per.synthx.data.sxmic.sync.SxmicJobStore
import com.v1per.synthx.data.sxmic.sync.SxmicSession
import com.v1per.synthx.ui.screens.sxmic.SxmicConnection
import com.v1per.synthx.ui.screens.sxmic.SxmicSyncController
import com.v1per.synthx.ui.screens.sxmic.SxmicViewModel
import com.v1per.synthx.ui.testing.TestTimeouts
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.net.HttpURLConnection
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Wire compatibility with the real sXmic backend, on the JVM, with this app's own protocol, client, store and
 * ViewModel. Skipped unless SXMIC_WIRE_UI_PORT and SXMIC_WIRE_SYNC_PORT name a running sXmic whose sync service
 * is started (environment variables, because Gradle does not forward system properties to test workers).
 * SXMIC_WIRE_EXPIRED=1 also runs the expired-session case, which waits for a session's 5 minutes to run out.
 *
 * The test drives sXmic's localhost control API itself (open a pairing session, read the code, list and remove
 * devices), the way the web page would.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SxmicWireCompatibilityTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm(seconds = 420)

    @get:Rule
    val folder = TemporaryFolder()

    private val uiPort = System.getenv("SXMIC_WIRE_UI_PORT")?.toIntOrNull()
    private val syncPort = System.getenv("SXMIC_WIRE_SYNC_PORT")?.toIntOrNull()
    private val endpoint get() = SxmicEndpoint("127.0.0.1", checkNotNull(syncPort))
    private val service = SxmicPairingService()

    /** Stands in for the Keystore on the JVM; the Keystore itself is covered by the instrumented test. */
    private class XorWrapper : SecretWrapper {
        override fun wrap(plain: ByteArray) = plain.map { (it.toInt() xor 0x33).toByte() }.toByteArray()

        override fun unwrap(wrapped: ByteArray) = wrap(wrapped)

        override fun destroy() = Unit
    }

    @Test fun typedPairingHeartbeatAndUnpairingAgainstTheRealPc() {
        assumeConfigured()
        val dispatcher = UnconfinedTestDispatcher()
        Dispatchers.setMain(dispatcher)
        val store = FileSxmicComputerStore(folder.root, XorWrapper())
        val sessionScope = CoroutineScope(dispatcher)
        val session = wireSession(store, sessionScope)
        val vm = SxmicViewModel(
            session = session,
            service = service,
            permission = session.permission,
            deviceName = { "Wire test phone" },
            build = "debug",
            sync = SxmicSyncController(
                session = session,
                scope = sessionScope,
                startService = { false },
                startForWork = { false },
                stopService = {},
                cancelService = {},
                clearLimitNotice = {},
                metadataRunner = { SxmicMetadataRunner { request -> SxmicMetadataSendState.Closed(request.id) } },
                historyRunner = { SxmicHistoryRunner { request -> SxmicHistoryRunState.Closed(request.id) } },
                songCount = { null },
                transactions = NoTransactionLog,
            ),
            saved = SavedStateHandle(),
        )
        val visible = CoroutineScope(dispatcher)
        try {
            val opened = control("POST", "/api/sync/pairing").obj("pairing")
            val code = opened.str("code")
            println(
                "sXmic pairing session open; code shown as ${code.length} characters, address ${opened.str(
                    "address_text",
                )}",
            )

            waitFor("the page to load") { !vm.uiState.value.loading }
            vm.onAddressChange("127.0.0.1:$syncPort")
            vm.submitForm()
            waitFor("the address step") { vm.uiState.value.form.codeStep && !vm.uiState.value.form.busy }
            vm.onCodeChange(code.lowercase().replace('-', '–'))
            val started = System.nanoTime()
            vm.submitForm()
            waitFor("pairing to finish") { !vm.uiState.value.form.busy }
            println("typed pairing incl. PBKDF2 took ${(System.nanoTime() - started) / 1_000_000} ms on this JVM")
            assertNull(vm.uiState.value.form.error?.let { "form error $it" })
            val snapshot = control("GET", "/api/sync")
            assertEquals("paired", snapshot.obj("pairing").str("state"))
            // An sXmic from before the names sends none: the address stands in.
            val name = snapshot["computer_name"]?.jsonPrimitive?.content
            println("sXmic ${if (name == null) "sends no name" else "sends its name"}")
            assertEquals(name ?: endpoint.display, assertNotNull(vm.uiState.value.selected).label)
            assertEquals(1, store.load().computers.size)

            visible.launch { vm.runWhileVisible() }
            waitFor("the first heartbeat") { vm.uiState.value.connection == SxmicConnection.Connected }
            val device = devices().single { it.str("name") == "Wire test phone" }
            println("PC lists the device: build=${device.str("build")} online=${device.bool("online")}")
            assertEquals("debug", device.str("build"))
            assertTrue(device.bool("online"))

            vm.requestUnpair()
            vm.confirmUnpair()
            waitFor("the computer to be forgotten") {
                vm.uiState.value.computers.isEmpty() &&
                    !vm.uiState.value.unpairing
            }
            val listed = devices().any { it.str("id") == device.str("id") }
            println("unpaired on the phone; sXmic ${if (listed) "still lists" else "removed"} the phone")
            val expected = if (name == null) R.string.sxmic_unpaired_remove_there else R.string.sxmic_unpaired
            assertEquals(expected, vm.uiState.value.message?.text)
            assertEquals(name == null, listed)
            assertEquals(0, store.load().computers.size)
            if (listed) control("DELETE", "/api/sync/devices/${device.str("id")}")
        } finally {
            visible.cancel()
            vm.viewModelScope.cancel()
            sessionScope.cancel()
            Dispatchers.resetMain()
        }
    }

    @Test fun aWrongCodeIsRefusedAndClosesTheSession() {
        assumeConfigured()
        val code = control("POST", "/api/sync/pairing").obj("pairing").str("code").replace("-", "")
        val wrong = if (code == "22222222") "33333333" else "22222222"
        val outcome = runBlocking { service.pair(endpoint, wrong, "Wire test phone", "debug") }
        val failure = assertIs<SxmicFailure.Server>(assertIs<SxmicOutcome.Failed>(outcome).failure)
        assertEquals(SxmicErrorCode.PAIRING_INVALID, failure.code)
        assertEquals(403, failure.httpStatus)
        assertEquals("failed", control("GET", "/api/sync").obj("pairing").str("state"))
        val again = runBlocking { service.pair(endpoint, code, "Wire test phone", "debug") }
        val closed = assertIs<SxmicFailure.Server>(assertIs<SxmicOutcome.Failed>(again).failure)
        println("wrong code -> ${failure.code}; the right code afterwards -> ${closed.code}")
        assertTrue(closed.code in setOf(SxmicErrorCode.PAIRING_INVALID, SxmicErrorCode.PAIRING_USED))
    }

    @Test fun anExpiredSessionIsRefused() {
        assumeConfigured()
        assumeTrue("set SXMIC_WIRE_EXPIRED=1 to wait out a session", System.getenv("SXMIC_WIRE_EXPIRED") == "1")
        val pairing = control("POST", "/api/sync/pairing").obj("pairing")
        val code = pairing.str("code").replace("-", "")
        Thread.sleep((pairing.getValue("seconds_left").jsonPrimitive.int + 3) * 1_000L)
        val outcome = runBlocking { service.pair(endpoint, code, "Wire test phone", "debug") }
        val failure = assertIs<SxmicFailure.Server>(assertIs<SxmicOutcome.Failed>(outcome).failure)
        println("expired session -> ${failure.code} (${failure.httpStatus})")
        assertTrue(failure.code in setOf(SxmicErrorCode.PAIRING_EXPIRED, SxmicErrorCode.PAIRING_INVALID))
    }

    private fun wireSession(store: SxmicComputerStore, scope: CoroutineScope) = SxmicSession(
        store = store,
        jobStore = SxmicJobStore(folder.root),
        service = service,
        permission = SxmicPermissionCheck(sdkInt = 36) { false },
        scope = scope,
        io = Dispatchers.IO,
        apiFactory = { SxmicSyncClient(it()) },
        cancelStore = SxmicCancelStore(folder.root),
        keptPlays = SxmicKeptPlaysStore(File(folder.root, SxmicKeptPlaysStore.DIRECTORY)),
        playHistory = FakeHistoryStore(),
    )

    private fun assumeConfigured() {
        assumeTrue("SXMIC_WIRE_UI_PORT and SXMIC_WIRE_SYNC_PORT are not set", uiPort != null && syncPort != null)
    }

    private fun devices() = control("GET", "/api/sync").getValue("devices").jsonArray.map { it.jsonObject }

    private fun control(method: String, path: String): JsonObject {
        val connection = URI("http://127.0.0.1:$uiPort$path").toURL().openConnection() as HttpURLConnection
        try {
            connection.requestMethod = method
            val status = connection.responseCode
            val body = (if (status >= 400) connection.errorStream else connection.inputStream)
                ?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
            check(status == 200) { "sXmic control $method $path answered $status: $body" }
            return Json.parseToJsonElement(body).jsonObject
        } finally {
            connection.disconnect()
        }
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 60_000_000_000L
        while (!condition()) {
            check(System.nanoTime() < deadline) { "timed out waiting for $what" }
            Thread.sleep(50)
        }
    }

    private fun JsonObject.obj(key: String): JsonObject = getValue(key).jsonObject

    private fun JsonObject.str(key: String): String = (getValue(key) as JsonPrimitive).content

    private fun JsonObject.bool(key: String): Boolean = getValue(key).jsonPrimitive.content == "true"
}
