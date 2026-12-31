package com.v1per.synthx.ui.screens.sxmic

import androidx.annotation.StringRes
import com.v1per.synthx.data.sxmic.SxmicComputer
import com.v1per.synthx.data.sxmic.sync.SxmicComputerList
import com.v1per.synthx.data.sxmic.sync.SxmicJobState
import com.v1per.synthx.data.sxmic.sync.SxmicLink
import com.v1per.synthx.data.sxmic.sync.SxmicLock
import com.v1per.synthx.data.sxmic.sync.SxmicSessionState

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

/** The live status of the current computer. Shown as text only. */
enum class SxmicConnection { Checking, Connected, Offline, IdentityChanged, PermissionNeeded, Failed }

/** One saved computer as listed. Holds no secret. */
data class SxmicComputerRow(
    val id: String,
    /** Its name, or its address when it sent none. */
    val label: String,
    /** Shown as well when another computer has the same label. */
    val address: String? = null,
    val selected: Boolean = false,
    val lastConnectedMillis: Long? = null,
)

/** A text with the computer's name as its argument. */
data class SxmicMessage(@param:StringRes val text: Int, val computer: String)

data class SxmicUiState(
    val loading: Boolean = true,
    val computers: List<SxmicComputerRow> = emptyList(),
    /** Saved computers that can never be read again, and those that could not be read this time. */
    val damaged: Int = 0,
    val locked: Int = 0,
    /** No more computers can be added. */
    val full: Boolean = false,
    /** Why the computer cannot be changed now, and [lockedTo]: with which one that work is. */
    val lock: SxmicLock? = null,
    val lockedTo: String? = null,
    /** Of the selected computer. */
    val connection: SxmicConnection = SxmicConnection.Checking,
    @param:StringRes val connectionError: Int? = null,
    val message: SxmicMessage? = null,
    val permission: SxmicPermissionState = SxmicPermissionState.NotRequired,
    val rationaleVisible: Boolean = false,
    /** Set when the system prompt should be launched; the screen clears it as it launches. */
    val permissionRequestPending: Boolean = false,
    val unpairConfirmVisible: Boolean = false,
    val unpairing: Boolean = false,
    val form: SxmicFormState = SxmicFormState(),
) {
    val selected: SxmicComputerRow? get() = computers.firstOrNull { it.selected }

    /** Switching, adding and unpairing are possible. */
    val changeable: Boolean get() = lock == null && !unpairing && !form.busy

    /** With no computer at all there is nothing to show but the form. */
    val formVisible: Boolean get() = !loading && (form.open || (computers.isEmpty() && locked == 0))

    val maySearch: Boolean
        get() = permission == SxmicPermissionState.NotRequired || permission == SxmicPermissionState.Granted

    /** The network is searched for as long as the form is open. */
    val searching: Boolean get() = formVisible && !form.pairsAgain && maySearch
}

/** The rows by label, so they do not move as computers connect. */
internal fun SxmicComputerList.toRows(selectedId: String?): List<SxmicComputerRow> {
    val labels = computers.groupingBy { it.label.lowercase() }.eachCount()
    return computers.sortedWith(compareBy({ it.label.lowercase() }, { it.id })).map { computer ->
        SxmicComputerRow(
            id = computer.id,
            label = computer.label,
            address = computer.pairing.endpoint.display.takeIf { labels.getValue(computer.label.lowercase()) > 1 },
            selected = computer.id == selectedId,
            lastConnectedMillis = computer.lastUsedMillis,
        )
    }
}

/** The session's part of the page: the computers, which one is selected, its status, and what blocks a change. */
internal fun SxmicUiState.with(
    session: SxmicSessionState,
    list: SxmicComputerList,
    lock: SxmicLock?,
    job: SxmicJobState?,
): SxmicUiState {
    val current = list.byId(session.pairing?.computerId)
    return copy(
        loading = !session.loaded,
        computers = list.toRows(current?.id),
        damaged = list.damaged,
        locked = list.locked,
        full = list.isFull,
        lock = lock,
        lockedTo = lock?.let { (list.byDevice(job?.deviceId) ?: current)?.label },
        connection = session.link.toConnection(),
        connectionError = session.failure?.takeIf { session.link == SxmicLink.FAILED }?.let(SxmicErrorText::forFailure),
    )
}

private fun SxmicLink.toConnection(): SxmicConnection = when (this) {
    SxmicLink.CHECKING -> SxmicConnection.Checking
    SxmicLink.CONNECTED -> SxmicConnection.Connected
    SxmicLink.NOT_REACHABLE -> SxmicConnection.Offline
    SxmicLink.IDENTITY_CHANGED -> SxmicConnection.IdentityChanged
    SxmicLink.PERMISSION_NEEDED -> SxmicConnection.PermissionNeeded
    SxmicLink.FAILED -> SxmicConnection.Failed
}
