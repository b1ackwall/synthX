package com.v1per.synthx.data.sxmic

import android.content.Context
import android.os.Build
import android.provider.Settings
import com.v1per.synthx.BuildConfig

/** What this build tells the PC about itself when it pairs (PROTOCOL.md 5.3). */
object SxmicDeviceIdentity {
    /** Used only when neither the device name nor the model has a printable character. */
    private const val FALLBACK_NAME = "synthX"

    /** The user's device name from system settings, else the model, cleaned as the PC stores it. */
    fun deviceName(context: Context): String =
        SxmicProtocol.cleanDeviceName(Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME))
            ?: SxmicProtocol.cleanDeviceName(Build.MODEL)
            ?: FALLBACK_NAME

    /** `release`, `debug` or `benchmark`: the Gradle build type, which the spec's `build` field mirrors. */
    val build: String get() = BuildConfig.BUILD_TYPE
}
