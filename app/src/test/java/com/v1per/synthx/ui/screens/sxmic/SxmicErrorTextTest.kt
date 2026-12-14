package com.v1per.synthx.ui.screens.sxmic

import com.v1per.synthx.R
import com.v1per.synthx.data.sxmic.SxmicErrorCode
import com.v1per.synthx.data.sxmic.SxmicFailure
import com.v1per.synthx.ui.testing.TestTimeouts
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals

/** Every failure and every spec error code has its fixed message; the PC's own message is never used. */
class SxmicErrorTextTest {
    @get:Rule(order = TestTimeouts.RULE_ORDER)
    val testTimeout = TestTimeouts.jvm()

    @Test fun everyServerCodeHasItsMessage() {
        val expected = mapOf(
            SxmicErrorCode.PAIRING_INVALID to R.string.sxmic_error_code_used,
            SxmicErrorCode.PAIRING_EXPIRED to R.string.sxmic_error_code_used,
            SxmicErrorCode.PAIRING_USED to R.string.sxmic_error_code_used,
            SxmicErrorCode.UNAUTHENTICATED to R.string.sxmic_unpaired_on_pc,
            SxmicErrorCode.FORBIDDEN_SOURCE to R.string.sxmic_error_forbidden_source,
            SxmicErrorCode.TOO_MANY_DEVICES to R.string.sxmic_error_too_many_devices,
            SxmicErrorCode.REQUEST_TIMEOUT to R.string.sxmic_error_request_timeout,
            SxmicErrorCode.STORAGE_FULL to R.string.sxmic_error_storage_full,
            SxmicErrorCode.INTERNAL_ERROR to R.string.sxmic_error_internal,
            SxmicErrorCode.REQUEST_CLOSED to R.string.sxmic_error_request_closed,
            SxmicErrorCode.NOT_FOUND to R.string.sxmic_error_request_closed,
            SxmicErrorCode.NO_LIBRARY to R.string.sxmic_error_no_library,
            SxmicErrorCode.REQUEST_PAUSED to R.string.sxmic_error_request_paused,
            SxmicErrorCode.PAUSED_ON_PC to R.string.sxmic_error_paused_on_pc,
            SxmicErrorCode.JOB_QUEUED to R.string.sxmic_error_job_queued,
            SxmicErrorCode.LOOKAHEAD_FULL to R.string.sxmic_error_wait,
            SxmicErrorCode.UPLOAD_IN_PROGRESS to R.string.sxmic_error_wait,
            SxmicErrorCode.NOT_RECONCILING to R.string.sxmic_error_wait,
            SxmicErrorCode.LENGTH_MISMATCH to R.string.sxmic_error_resend,
            SxmicErrorCode.CONTENT_MISMATCH to R.string.sxmic_error_resend,
            SxmicErrorCode.SIZE_MISMATCH to R.string.sxmic_error_song_changed,
            SxmicErrorCode.ID_MISMATCH to R.string.sxmic_error_song_changed,
            SxmicErrorCode.NOT_UPLOADING to R.string.sxmic_error_not_needed,
            SxmicErrorCode.SONG_SKIPPED to R.string.sxmic_error_not_needed,
            SxmicErrorCode.NOT_REQUESTED to R.string.sxmic_error_not_needed,
            SxmicErrorCode.MANIFEST_INVALID to R.string.sxmic_error_manifest_invalid,
            SxmicErrorCode.SONGS_INVALID to R.string.sxmic_failed_songs_invalid,
            SxmicErrorCode.BAD_REQUEST to R.string.sxmic_error_incompatible,
            SxmicErrorCode.METHOD_NOT_ALLOWED to R.string.sxmic_error_incompatible,
            SxmicErrorCode.NOT_PICKED_UP to R.string.sxmic_error_incompatible,
            SxmicErrorCode.NOT_A_PROMPT to R.string.sxmic_error_incompatible,
            SxmicErrorCode.ALREADY_ACCEPTED to R.string.sxmic_error_incompatible,
            SxmicErrorCode.NOT_ACCEPTED to R.string.sxmic_error_incompatible,
            SxmicErrorCode.NOT_A_JOB to R.string.sxmic_error_incompatible,
            SxmicErrorCode.NOT_A_LIBRARY_REQUEST to R.string.sxmic_error_incompatible,
            SxmicErrorCode.CHUNK_CONFLICT to R.string.sxmic_error_incompatible,
            SxmicErrorCode.MANIFEST_INCOMPLETE to R.string.sxmic_error_incompatible,
            SxmicErrorCode.NOT_A_SONGS_REQUEST to R.string.sxmic_error_incompatible,
            SxmicErrorCode.SONGS_INCOMPLETE to R.string.sxmic_error_incompatible,
            SxmicErrorCode.COVERS_INCOMPLETE to R.string.sxmic_error_incompatible,
            SxmicErrorCode.COVER_NOT_REFERENCED to R.string.sxmic_error_incompatible,
            SxmicErrorCode.COVER_INVALID to R.string.sxmic_error_incompatible,
            SxmicErrorCode.COVER_MISMATCH to R.string.sxmic_error_incompatible,
            SxmicErrorCode.FIELD_TOO_LONG to R.string.sxmic_error_incompatible,
            SxmicErrorCode.NOT_RECEIVED to R.string.sxmic_error_incompatible,
            SxmicErrorCode.NOT_SKIPPABLE to R.string.sxmic_error_incompatible,
            SxmicErrorCode.UNKNOWN_MESSAGE to R.string.sxmic_error_incompatible,
            SxmicErrorCode.STALE_ROUND to R.string.sxmic_error_incompatible,
            SxmicErrorCode.RECONCILE_INCOMPLETE to R.string.sxmic_error_incompatible,
            SxmicErrorCode.LENGTH_REQUIRED to R.string.sxmic_error_incompatible,
            SxmicErrorCode.PAYLOAD_TOO_LARGE to R.string.sxmic_error_incompatible,
            SxmicErrorCode.UNSUPPORTED_MEDIA_TYPE to R.string.sxmic_error_incompatible,
            SxmicErrorCode.DUPLICATE_ID to R.string.sxmic_error_incompatible,
            SxmicErrorCode.ACK_MISMATCH to R.string.sxmic_error_incompatible,
            SxmicErrorCode.UNKNOWN to R.string.sxmic_error_unknown,
        )
        assertEquals(SxmicErrorCode.entries.toSet(), expected.keys)
        expected.forEach { (code, message) -> assertEquals(message, SxmicErrorText.forServerCode(code), code.name) }
    }

    @Test fun everyClientSideFailureHasItsMessage() {
        assertEquals(R.string.sxmic_error_unreachable, SxmicErrorText.forFailure(SxmicFailure.Unreachable))
        assertEquals(R.string.sxmic_error_identity_changed, SxmicErrorText.forFailure(SxmicFailure.IdentityChanged))
        assertEquals(
            R.string.sxmic_error_identity_changed_during_pairing,
            SxmicErrorText.forFailure(SxmicFailure.IdentityChangedDuringPairing),
        )
        assertEquals(R.string.sxmic_error_confirmation, SxmicErrorText.forFailure(SxmicFailure.ConfirmationFailed))
        assertEquals(R.string.sxmic_error_tls, SxmicErrorText.forFailure(SxmicFailure.TlsFailed))
        assertEquals(R.string.sxmic_error_malformed, SxmicErrorText.forFailure(SxmicFailure.MalformedResponse))
        assertEquals(
            R.string.sxmic_error_code_used,
            SxmicErrorText.forFailure(SxmicFailure.Server(SxmicErrorCode.PAIRING_EXPIRED, 403, false)),
        )
    }

    /** A code this app does not know is judged by its status class; a bodiless 503 is "busy". */
    @Test fun anUnknownCodeIsJudgedByItsStatus() {
        fun text(status: Int) = SxmicErrorText.forFailure(SxmicFailure.Server(SxmicErrorCode.UNKNOWN, status, false))
        assertEquals(R.string.sxmic_error_busy, text(503))
        assertEquals(R.string.sxmic_error_internal, text(500))
        assertEquals(R.string.sxmic_error_unknown, text(409))
    }
}
