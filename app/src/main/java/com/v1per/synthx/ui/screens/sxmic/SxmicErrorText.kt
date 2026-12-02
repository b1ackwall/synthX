package com.v1per.synthx.ui.screens.sxmic

import androidx.annotation.StringRes
import com.v1per.synthx.R
import com.v1per.synthx.data.sxmic.SxmicErrorCode
import com.v1per.synthx.data.sxmic.SxmicFailure

/** The fixed text for every failure. The PC's own `message` is never shown (PROTOCOL.md 9). */
internal object SxmicErrorText {
    @StringRes
    fun forFailure(failure: SxmicFailure): Int = when (failure) {
        is SxmicFailure.Server -> forServerCode(failure.code)
        SxmicFailure.Unreachable -> R.string.sxmic_error_unreachable
        SxmicFailure.IdentityChanged -> R.string.sxmic_error_identity_changed
        SxmicFailure.IdentityChangedDuringPairing -> R.string.sxmic_error_identity_changed_during_pairing
        SxmicFailure.ConfirmationFailed -> R.string.sxmic_error_confirmation
        SxmicFailure.TlsFailed -> R.string.sxmic_error_tls
        SxmicFailure.MalformedResponse -> R.string.sxmic_error_malformed
    }

    @StringRes
    fun forServerCode(code: SxmicErrorCode): Int = when (code) {
        SxmicErrorCode.PAIRING_INVALID,
        SxmicErrorCode.PAIRING_EXPIRED,
        SxmicErrorCode.PAIRING_USED,
        -> R.string.sxmic_error_code_used

        SxmicErrorCode.UNAUTHENTICATED -> R.string.sxmic_unpaired_on_pc

        SxmicErrorCode.FORBIDDEN_SOURCE -> R.string.sxmic_error_forbidden_source

        SxmicErrorCode.TOO_MANY_DEVICES -> R.string.sxmic_error_too_many_devices

        SxmicErrorCode.RATE_LIMITED -> R.string.sxmic_error_rate_limited

        SxmicErrorCode.REQUEST_TIMEOUT -> R.string.sxmic_error_request_timeout

        SxmicErrorCode.BUSY, SxmicErrorCode.SHUTTING_DOWN -> R.string.sxmic_error_busy

        SxmicErrorCode.STORAGE_FULL -> R.string.sxmic_error_storage_full

        SxmicErrorCode.INTERNAL_ERROR -> R.string.sxmic_error_internal

        SxmicErrorCode.BAD_REQUEST,
        SxmicErrorCode.LENGTH_MISMATCH,
        SxmicErrorCode.UNSUPPORTED_ELEMENT_TYPE,
        SxmicErrorCode.NOT_FOUND,
        SxmicErrorCode.METHOD_NOT_ALLOWED,
        SxmicErrorCode.UPLOAD_IN_PROGRESS,
        SxmicErrorCode.LENGTH_REQUIRED,
        SxmicErrorCode.PAYLOAD_TOO_LARGE,
        SxmicErrorCode.UNSUPPORTED_FORMAT,
        SxmicErrorCode.CONTENT_MISMATCH,
        SxmicErrorCode.ID_MISMATCH,
        -> R.string.sxmic_error_incompatible

        SxmicErrorCode.UNKNOWN -> R.string.sxmic_error_unknown
    }
}
