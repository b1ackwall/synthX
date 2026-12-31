package com.v1per.synthx.ui.screens.sxmic

import android.content.Context
import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.v1per.synthx.data.sxmic.sync.SxmicSession
import com.v1per.synthx.data.sxmic.sync.sxmicNetworkChanges
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * sXmic for the whole app: the connection while synthX is on screen ([runWhileVisible]) and the popup that asks about
 * a request on any page. Owned by the activity, so changing pages does not end it.
 */
class SxmicAppViewModel internal constructor(
    private val session: SxmicSession,
    private val sync: SxmicSyncController,
    private val networkChanges: Flow<Unit>,
    private val now: () -> Long,
) : ViewModel() {
    val syncState: StateFlow<SxmicSyncUiState> = sync.state

    /** Since when the popup is on screen; null while it is not. */
    private var popupSince: Long? = null

    /**
     * Connects to the chosen computer and handles its requests; returns only when cancelled. Without a saved computer
     * nothing runs, and nothing ever does unless the session is enabled. The shell calls it under
     * `repeatOnLifecycle(STARTED)`.
     */
    suspend fun runWhileVisible() {
        if (!session.enabled) return
        session.startApp()
        session.computers.list.map { it.computers.isNotEmpty() }.distinctUntilChanged().collectLatest { saved ->
            if (saved) connect()
        }
    }

    private suspend fun connect(): Unit = coroutineScope {
        launch { networkChanges.collect { session.retrySoon() } }
        launch { session.followAddresses() }
        launch { session.holdWhileActive(SxmicSession.Holder.APP) }
        sync.runWhileVisible()
    }

    fun onPopupShown() {
        popupSince = now()
    }

    fun onPopupClosed() {
        popupSince = null
    }

    /** False when the tap came too early to be meant for the popup. */
    fun accept(): Boolean = ifMeant(sync::accept)

    fun decline(): Boolean = ifMeant(sync::decline)

    fun setAlwaysAllow(checked: Boolean): Boolean = ifMeant { sync.setAlwaysAllow(checked) }

    /** Back, or a tap outside the popup. */
    fun later(): Boolean = ifMeant(sync::putOff)

    fun dismissGone() = sync.dismissGone()

    /** The popup may open under a finger that was about to tap something else. */
    private fun ifMeant(action: () -> Unit): Boolean {
        val since = popupSince ?: return false
        if (now() - since < TAPS_IGNORED_MS) return false
        action()
        return true
    }

    class Factory(private val context: Context) : ViewModelProvider.Factory {
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            if (!modelClass.isAssignableFrom(SxmicAppViewModel::class.java)) {
                throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
            }
            val app = context.applicationContext
            // Class<T> is erased; this factory only ever builds SxmicAppViewModel.
            @Suppress("UNCHECKED_CAST")
            return SxmicAppViewModel(
                session = SxmicSession.get(app),
                sync = SxmicSyncController.get(app),
                networkChanges = sxmicNetworkChanges(app),
                now = SystemClock::elapsedRealtime,
            ) as T
        }
    }

    internal companion object {
        const val TAPS_IGNORED_MS = 500L
    }
}
