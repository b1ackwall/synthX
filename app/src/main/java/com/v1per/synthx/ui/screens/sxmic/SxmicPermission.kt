package com.v1per.synthx.ui.screens.sxmic

import android.Manifest
import android.annotation.SuppressLint

/**
 * The local network permission. Apps targeting Android 17 (API 37) must hold ACCESS_LOCAL_NETWORK to reach a
 * device on the local network; a denial shows up only as a connection timeout, so it is checked before every
 * connection. Below API 37 it does not exist and nothing is asked.
 *
 * [isGranted] is the platform check; it is a parameter so the decision is testable without a device.
 */
class SxmicPermissionCheck(val sdkInt: Int, private val isGranted: () -> Boolean) {
    val required: Boolean get() = sdkInt >= SDK_REQUIRING_PERMISSION

    /** True when connecting is allowed: below API 37 always, otherwise only with the permission held. */
    fun granted(): Boolean = !required || isGranted()

    companion object {
        /** Android 17. */
        const val SDK_REQUIRING_PERMISSION = 37

        // A compile-time constant, inlined; it is only requested or checked when sdkInt >= 37.
        @SuppressLint("InlinedApi")
        const val PERMISSION = Manifest.permission.ACCESS_LOCAL_NETWORK
    }
}
