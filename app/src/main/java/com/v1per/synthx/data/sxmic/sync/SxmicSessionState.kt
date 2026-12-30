package com.v1per.synthx.data.sxmic.sync

import com.v1per.synthx.data.sxmic.SxmicComputer
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.data.sxmic.SxmicPairing
import com.v1per.synthx.data.sxmic.SxmicRequest

/** The link to the current computer as its checks and the heartbeat see it. */
enum class SxmicLink { CHECKING, CONNECTED, NOT_REACHABLE, IDENTITY_CHANGED, PERMISSION_NEEDED, FAILED }

/** What the session knows. [pairing] holds the device key: never put it in UI state. */
data class SxmicSessionState(
    val loaded: Boolean = false,
    /** The current computer's pairing: the only one that is pinged. */
    val pairing: SxmicPairing? = null,
    /** The automatic choice is on and no computer has answered yet: [pairing] is the last used one until one does. */
    val choosing: Boolean = false,
    val link: SxmicLink = SxmicLink.CHECKING,
    /** The last failure when [link] is [SxmicLink.FAILED] or [SxmicLink.NOT_REACHABLE]. */
    val failure: SxmicFailure? = null,
    val lastContactMillis: Long? = null,
    /** The device's open request of a kind this phone knows, from the last heartbeat answer. */
    val openRequest: SxmicRequest? = null,
    /** How far the computer's clock was ahead of this phone's at the last answer. */
    val serverAheadMillis: Long = 0,
    /** Counts heartbeat answers, so two equal answers can be told apart. */
    val answers: Long = 0,
    /** The computer that answered 401: this phone was removed there, and the computer has been forgotten here. */
    val removedOnPc: SxmicComputer? = null,
)
