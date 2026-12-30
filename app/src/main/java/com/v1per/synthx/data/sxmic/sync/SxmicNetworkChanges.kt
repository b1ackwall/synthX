package com.v1per.synthx.data.sxmic.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkRequest
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch

/**
 * Emits whenever a network comes or goes, while collected. It needs no internet connection: the computer is on the
 * local network. ACCESS_NETWORK_STATE comes with WorkManager's manifest. The networks that are there already are reported at once by Android and are no change.
 */
internal fun sxmicNetworkChanges(app: Context): Flow<Unit> = callbackFlow {
    val connectivity = app.getSystemService(ConnectivityManager::class.java)
    var listening = false
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = changed()

        override fun onLost(network: Network) = changed()

        private fun changed() {
            if (listening) trySend(Unit)
        }
    }
    connectivity.registerNetworkCallback(NetworkRequest.Builder().build(), callback)
    launch {
        delay(FIRST_REPORT_MS)
        listening = true
    }
    awaitClose { connectivity.unregisterNetworkCallback(callback) }
}

/** Within this time Android has reported the networks that were there before. */
private const val FIRST_REPORT_MS = 1_000L
