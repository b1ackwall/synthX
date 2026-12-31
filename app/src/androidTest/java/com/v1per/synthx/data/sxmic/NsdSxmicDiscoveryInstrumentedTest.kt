package com.v1per.synthx.data.sxmic

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import androidx.core.content.ContextCompat
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.v1per.synthx.ui.testing.TestTimeouts
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The search over Android's own NsdManager: the device announces an invented sXmic computer itself and finds it again.
 * On Android 17 it needs the local network permission granted to the app beforehand; without it the tests are skipped.
 */
@RunWith(AndroidJUnit4::class)
class NsdSxmicDiscoveryInstrumentedTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.device()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val nsd = context.getSystemService(NsdManager::class.java)
    private val announced = mutableListOf<NsdManager.RegistrationListener>()
    private val permission = SxmicPermissionCheck(Build.VERSION.SDK_INT) {
        ContextCompat.checkSelfPermission(context, SxmicPermissionCheck.PERMISSION) ==
            PackageManager.PERMISSION_GRANTED
    }
    private val discovery = NsdSxmicDiscovery(context, permission)

    @Before fun needsThePermission() = assumeTrue("the local network permission is not granted", permission.granted())

    @After fun withdrawAll() = announced.toList().forEach(::withdraw)

    @Test fun anAnnouncedComputerIsFoundAndLeavesWhenItIsWithdrawn(): Unit = runBlocking {
        announce("5e6f7a8b", version = "2")
        val listener = announce(ID, version = "1")
        var seen = false
        withTimeout(SEARCH_MS) {
            discovery.found().first { found ->
                assertFalse("another format is no computer", found.any { it.shortId == "5e6f7a8b" })
                val computer = found.firstOrNull { it.shortId == ID }
                if (computer != null && !seen) {
                    seen = true
                    assertTrue("${computer.endpoints}", computer.endpoints.all { it.port == PORT && !it.isLoopback })
                    withdraw(listener)
                }
                seen && computer == null
            }
        }
    }

    @Test fun twoSearchesInARowBothFindIt(): Unit = runBlocking {
        announce(ID, version = "1")
        repeat(2) {
            withTimeout(SEARCH_MS) { discovery.found().first { found -> found.any { it.shortId == ID } } }
        }
    }

    @Test fun withoutThePermissionTheSearchEndsAtOnce(): Unit = runBlocking {
        val denied =
            NsdSxmicDiscovery(context, SxmicPermissionCheck(SxmicPermissionCheck.SDK_REQUIRING_PERMISSION) { false })
        assertEquals(emptyList<Any>(), withTimeout(SEARCH_MS) { denied.found().toList() })
    }

    private fun announce(id: String, version: String): NsdManager.RegistrationListener {
        val registered = CountDownLatch(1)
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) = registered.countDown()

            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) = Unit

            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit

            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) = Unit
        }
        val service = NsdServiceInfo().apply {
            serviceName = "sxmic-$id"
            serviceType = SxmicAnnouncement.SERVICE_TYPE
            port = PORT
            setAttribute("v", version)
            setAttribute("id", id)
        }
        nsd.registerService(service, NsdManager.PROTOCOL_DNS_SD, listener)
        assertTrue("the device could not announce", registered.await(SEARCH_MS, TimeUnit.MILLISECONDS))
        announced += listener
        return listener
    }

    private fun withdraw(listener: NsdManager.RegistrationListener) {
        if (announced.remove(listener)) nsd.unregisterService(listener)
    }

    private companion object {
        const val ID = "1a2b3c4d"
        const val PORT = 8713
        const val SEARCH_MS = 20_000L
    }
}
