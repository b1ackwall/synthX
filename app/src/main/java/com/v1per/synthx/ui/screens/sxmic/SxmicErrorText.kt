package com.v1per.synthx.ui.screens.sxmic

import androidx.annotation.StringRes
import com.v1per.synthx.R
import com.v1per.synthx.data.sxmic.SxmicErrorCode
import com.v1per.synthx.data.sxmic.SxmicFailure

/**
 * The fixed text for every failure. The PC's own `message` is never shown (PROTOCOL.md 9). Every code of section 9
 * is listed explicitly; codes that only a bug on either side can cause share the "incompatible" text.
 */
internal object SxmicErrorText {
    private const val HTTP_UNAVAILABLE = 503
    private const val HTTP_SERVER_ERROR_FROM = 500

    @StringRes
    fun forFailure(failure: SxmicFailure): Int = when (failure) {
        is SxmicFailure.Server -> when {
            failure.code != SxmicErrorCode.UNKNOWN -> forServerCode(failure.code)

            // An unknown code is judged by its status class (section 9); a 503 has no body at all.
            failure.httpStatus == HTTP_UNAVAILABLE -> R.string.sxmic_error_busy

            failure.httpStatus >= HTTP_SERVER_ERROR_FROM -> R.string.sxmic_error_internal

            else -> R.string.sxmic_error_unknown
        }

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

        SxmicErrorCode.REQUEST_TIMEOUT -> R.string.sxmic_error_request_timeout

        SxmicErrorCode.STORAGE_FULL -> R.string.sxmic_error_storage_full

        SxmicErrorCode.INTERNAL_ERROR -> R.string.sxmic_error_internal

        SxmicErrorCode.REQUEST_CLOSED, SxmicErrorCode.NOT_FOUND -> R.string.sxmic_error_request_closed

        SxmicErrorCode.NO_LIBRARY -> R.string.sxmic_error_no_library

        SxmicErrorCode.REQUEST_PAUSED -> R.string.sxmic_error_request_paused

        SxmicErrorCode.PAUSED_ON_PC -> R.string.sxmic_error_paused_on_pc

        SxmicErrorCode.JOB_QUEUED -> R.string.sxmic_error_job_queued

        SxmicErrorCode.LOOKAHEAD_FULL, SxmicErrorCode.UPLOAD_IN_PROGRESS, SxmicErrorCode.NOT_RECONCILING ->
            R.string.sxmic_error_wait

        SxmicErrorCode.LENGTH_MISMATCH, SxmicErrorCode.CONTENT_MISMATCH -> R.string.sxmic_error_resend

        SxmicErrorCode.SIZE_MISMATCH, SxmicErrorCode.ID_MISMATCH -> R.string.sxmic_error_song_changed

        SxmicErrorCode.NOT_UPLOADING, SxmicErrorCode.SONG_SKIPPED, SxmicErrorCode.NOT_REQUESTED ->
            R.string.sxmic_error_not_needed

        SxmicErrorCode.MANIFEST_INVALID -> R.string.sxmic_error_manifest_invalid

        SxmicErrorCode.SONGS_INVALID -> R.string.sxmic_failed_songs_invalid

        SxmicErrorCode.BAD_REQUEST,
        SxmicErrorCode.METHOD_NOT_ALLOWED,
        SxmicErrorCode.NOT_PICKED_UP,
        SxmicErrorCode.NOT_A_PROMPT,
        SxmicErrorCode.ALREADY_ACCEPTED,
        SxmicErrorCode.NOT_ACCEPTED,
        SxmicErrorCode.NOT_A_JOB,
        SxmicErrorCode.NOT_A_LIBRARY_REQUEST,
        SxmicErrorCode.NOT_A_SONGS_REQUEST,
        SxmicErrorCode.SONGS_INCOMPLETE,
        SxmicErrorCode.COVERS_INCOMPLETE,
        SxmicErrorCode.COVER_NOT_REFERENCED,
        SxmicErrorCode.COVER_INVALID,
        SxmicErrorCode.COVER_MISMATCH,
        SxmicErrorCode.FIELD_TOO_LONG,
        SxmicErrorCode.CHUNK_CONFLICT,
        SxmicErrorCode.MANIFEST_INCOMPLETE,
        SxmicErrorCode.NOT_RECEIVED,
        SxmicErrorCode.NOT_SKIPPABLE,
        SxmicErrorCode.UNKNOWN_MESSAGE,
        SxmicErrorCode.STALE_ROUND,
        SxmicErrorCode.RECONCILE_INCOMPLETE,
        SxmicErrorCode.LENGTH_REQUIRED,
        SxmicErrorCode.PAYLOAD_TOO_LARGE,
        SxmicErrorCode.UNSUPPORTED_MEDIA_TYPE,
        SxmicErrorCode.DUPLICATE_ID,
        SxmicErrorCode.ACK_MISMATCH,
        -> R.string.sxmic_error_incompatible

        SxmicErrorCode.UNKNOWN -> R.string.sxmic_error_unknown
    }
}
