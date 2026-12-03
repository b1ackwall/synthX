package com.v1per.synthx.ui.screens.sxmic

import androidx.annotation.StringRes

/** The local network permission as the page shows it. */
enum class SxmicPermissionState {
    /** Below Android 17: there is nothing to ask. */
    NotRequired,
    Granted,

    /** Not granted and not refused at the system prompt on this visit. */
    NotGranted,

    /** Refused at the system prompt: the page offers the app settings. */
    Denied,
}

/** The live status of a paired PC, from the heartbeat. Shown as text only. */
enum class SxmicConnection { Checking, Connected, NotReachable, IdentityChanged, PermissionNeeded, Failed }

/** What the page shows about the paired PC. Holds no secret. */
data class SxmicPairedInfo(val address: String, val fingerprintHex: String, val deviceName: String)

data class SxmicUiState(
    val loading: Boolean = true,
    val paired: SxmicPairedInfo? = null,
    /** The form is open over an existing pairing ("Pair again"). */
    val pairAgainOpen: Boolean = false,
    val isPairing: Boolean = false,
    @param:StringRes val formError: Int? = null,
    /** A lasting note above the form, such as "unpaired on the PC". */
    @param:StringRes val notice: Int? = null,
    val connection: SxmicConnection = SxmicConnection.Checking,
    @param:StringRes val connectionError: Int? = null,
    val lastContactMillis: Long? = null,
    val permission: SxmicPermissionState = SxmicPermissionState.NotRequired,
    val rationaleVisible: Boolean = false,
    /** Set when the system prompt should be launched; the screen clears it as it launches. */
    val permissionRequestPending: Boolean = false,
    val unpairConfirmVisible: Boolean = false,
    @param:StringRes val transientMessage: Int? = null,
    /** The paired section's address change is open. */
    val addressEditOpen: Boolean = false,
    /** The new address is being verified with a ping. */
    val addressVerifying: Boolean = false,
    @param:StringRes val addressError: Int? = null,
) {
    val formVisible: Boolean get() = !loading && (paired == null || pairAgainOpen)
}
