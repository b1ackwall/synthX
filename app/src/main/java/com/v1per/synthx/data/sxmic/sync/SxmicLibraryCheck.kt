package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.sxmic.LibraryFingerprintWire
import com.v1per.synthx.data.sxmic.SxmicSyncApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Answers library checks (PROTOCOL.md 7.18) beside the heartbeat, silently: nothing of them reaches any state. */
internal class SxmicLibraryCheck(
    private val scope: CoroutineScope,
    /** This phone's library fingerprint, or null when it cannot be read. */
    private val library: suspend () -> LibraryFingerprintWire?,
    /** The sync API of the computer that knows this phone by this ID, while it is the current one. */
    private val apiOf: (String) -> SxmicSyncApi?,
) {
    private val monitor = Any()
    private var checkJob: Job? = null
    private var lastCheckId: String? = null

    /**
     * The PC repeats an open check in every answer, so each is looked at once. A failure is not retried or shown.
     */
    fun answer(requestId: String, deviceId: String): Unit = synchronized(monitor) {
        if (requestId == lastCheckId) return
        lastCheckId = requestId
        checkJob?.cancel()
        checkJob = scope.launch {
            val fingerprint = library() ?: return@launch
            apiOf(deviceId)?.libraryCheck(requestId, fingerprint)
        }
    }
}
