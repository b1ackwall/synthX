package com.v1per.synthx.data.sxmic

import android.content.Context
import android.net.Network
import android.net.nsd.DiscoveryRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.ext.SdkExtensions
import androidx.annotation.RequiresApi
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.Executor

/**
 * [SxmicDiscovery] over Android's NsdManager. Without the local network permission it does not search at all: Android
 * would show its own device picker instead (FLAG_NO_PICKER rules that out as well).
 */
internal class NsdSxmicDiscovery(private val app: Context, private val permission: SxmicPermissionCheck) :
    SxmicDiscovery {

    override fun found(): Flow<List<SxmicFoundComputer>> = callbackFlow {
        val nsd = app.getSystemService(NsdManager::class.java)
        if (nsd == null || !permission.granted()) {
            close()
            return@callbackFlow
        }
        val onChange: (List<SxmicFoundComputer>) -> Unit = { trySend(it) }
        val search = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            WatchingNsdSearch(nsd, onChange) { close() }
        } else {
            ResolvingNsdSearch(nsd, onChange) { close() }
        }
        val multicast = multicastLock()
        multicast?.acquire()
        search.start()
        awaitClose {
            search.stop()
            multicast?.release()
        }
    }.conflate()

    /** Only for Android versions that do not receive multicast for a searching app by themselves. */
    private fun multicastLock(): WifiManager.MulticastLock? {
        val managed = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            SdkExtensions.getExtensionVersion(Build.VERSION_CODES.TIRAMISU) >= EXTENSION_MANAGING_MULTICAST
        if (managed) return null
        return app.getSystemService(WifiManager::class.java)?.createMulticastLock(LOCK_TAG)
    }

    private companion object {
        const val EXTENSION_MANAGING_MULTICAST = 7
        const val LOCK_TAG = "synthX:sxmicSearch"
    }
}

/** One announcement: a name may be there on several networks at once. */
private data class NsdKey(val name: String, val network: Network?)

private fun NsdServiceInfo.key() = NsdKey(
    serviceName,
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) network else null,
)

/** One search from [start] to [stop]; what it has found so far goes to [onChange]. Its callbacks come on any thread. */
private abstract class NsdSearch(
    protected val nsd: NsdManager,
    private val onChange: (List<SxmicFoundComputer>) -> Unit,
    private val onImpossible: () -> Unit,
) {
    protected val sameThread = Executor(Runnable::run)
    private val found = LinkedHashMap<NsdKey, SxmicFoundComputer>()
    private var stopped = false

    private val listener = object : NsdManager.DiscoveryListener {
        override fun onServiceFound(service: NsdServiceInfo) = whileRunning { look(service) }

        override fun onServiceLost(service: NsdServiceInfo) = whileRunning {
            lookAway(service.key())
            note(service.key(), null)
        }

        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = onImpossible()

        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit

        override fun onDiscoveryStarted(serviceType: String) = Unit

        override fun onDiscoveryStopped(serviceType: String) = Unit
    }

    /** Asks for the address of [service], and [note]s it. */
    protected abstract fun look(service: NsdServiceInfo)

    protected abstract fun lookAway(key: NsdKey)

    fun start() = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN) {
            val request = DiscoveryRequest.Builder(SxmicAnnouncement.SERVICE_TYPE)
                .setFlags(DiscoveryRequest.FLAG_NO_PICKER)
                .build()
            nsd.discoverServices(request, sameThread, listener)
        } else {
            nsd.discoverServices(SxmicAnnouncement.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        }
    } catch (_: SecurityException) {
        onImpossible()
    }

    @Synchronized
    fun stop() {
        stopped = true
        unlessGone { nsd.stopServiceDiscovery(listener) }
        found.keys.toList().forEach(::lookAway)
    }

    protected fun note(key: NsdKey, computer: SxmicFoundComputer?) {
        val before = if (computer == null) found.remove(key) else found.put(key, computer)
        if (before != computer) onChange(SxmicAnnouncement.merge(found.values))
    }

    @Synchronized
    protected fun whileRunning(block: () -> Unit) {
        if (!stopped) block()
    }

    /** NsdManager throws for a listener that it has let go of by itself, such as after a failed start. */
    protected fun unlessGone(block: () -> Unit) = try {
        block()
    } catch (_: IllegalArgumentException) {
    }

    protected fun read(service: NsdServiceInfo, addresses: List<InetAddress>): SxmicFoundComputer? =
        SxmicAnnouncement.read(
            attributes = service.attributes.mapValues { it.value?.decodeToString().orEmpty() },
            addresses = addresses.filterIsInstance<Inet4Address>().mapNotNull { it.hostAddress },
            port = service.port,
        )
}

/** Android 14 and later: every announcement is watched, so a new address is noticed as it comes. */
@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
private class WatchingNsdSearch(
    nsd: NsdManager,
    onChange: (List<SxmicFoundComputer>) -> Unit,
    onImpossible: () -> Unit,
) : NsdSearch(nsd, onChange, onImpossible) {
    private val watched = HashMap<NsdKey, NsdManager.ServiceInfoCallback>()

    override fun look(service: NsdServiceInfo) {
        val key = service.key()
        if (key in watched) return
        val callback = object : NsdManager.ServiceInfoCallback {
            override fun onServiceUpdated(info: NsdServiceInfo) =
                whileRunning { note(key, read(info, info.hostAddresses)) }

            override fun onServiceLost() = whileRunning { note(key, null) }

            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) = whileRunning { watched.remove(key) }

            override fun onServiceInfoCallbackUnregistered() = Unit
        }
        watched[key] = callback
        nsd.registerServiceInfoCallback(service, sameThread, callback)
    }

    override fun lookAway(key: NsdKey) {
        watched.remove(key)?.let { unlessGone { nsd.unregisterServiceInfoCallback(it) } }
    }
}

/** Android 13 and earlier: announcements are asked for their address once, one after the other. */
private class ResolvingNsdSearch(
    nsd: NsdManager,
    onChange: (List<SxmicFoundComputer>) -> Unit,
    onImpossible: () -> Unit,
) : NsdSearch(nsd, onChange, onImpossible) {
    private val waiting = ArrayDeque<NsdServiceInfo>()
    private var asking: NsdKey? = null

    override fun look(service: NsdServiceInfo) {
        waiting += service
        if (asking == null) askNext()
    }

    override fun lookAway(key: NsdKey) {
        waiting.removeAll { it.key() == key }
    }

    // The replacements, registerServiceInfoCallback and hostAddresses, exist from Android 14 on.
    @Suppress("DEPRECATION")
    private fun askNext() {
        val service = waiting.removeFirstOrNull()
        asking = service?.key()
        if (service == null) return
        val listener = object : NsdManager.ResolveListener {
            override fun onServiceResolved(info: NsdServiceInfo) = whileRunning {
                note(service.key(), read(info, listOfNotNull(info.host)))
                askNext()
            }

            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) = whileRunning(::askNext)
        }
        nsd.resolveService(service, listener)
    }
}
