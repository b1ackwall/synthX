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
            SxmicErrorCode.RATE_LIMITED to R.string.sxmic_error_rate_limited,
            SxmicErrorCode.REQUEST_TIMEOUT to R.string.sxmic_error_request_timeout,
            SxmicErrorCode.BUSY to R.string.sxmic_error_busy,
            SxmicErrorCode.SHUTTING_DOWN to R.string.sxmic_error_busy,
            SxmicErrorCode.STORAGE_FULL to R.string.sxmic_error_storage_full,
            SxmicErrorCode.INTERNAL_ERROR to R.string.sxmic_error_internal,
            SxmicErrorCode.BAD_REQUEST to R.string.sxmic_error_incompatible,
            SxmicErrorCode.LENGTH_MISMATCH to R.string.sxmic_error_incompatible,
            SxmicErrorCode.UNSUPPORTED_ELEMENT_TYPE to R.string.sxmic_error_incompatible,
            SxmicErrorCode.NOT_FOUND to R.string.sxmic_error_incompatible,
            SxmicErrorCode.METHOD_NOT_ALLOWED to R.string.sxmic_error_incompatible,
            SxmicErrorCode.UPLOAD_IN_PROGRESS to R.string.sxmic_error_incompatible,
            SxmicErrorCode.LENGTH_REQUIRED to R.string.sxmic_error_incompatible,
            SxmicErrorCode.PAYLOAD_TOO_LARGE to R.string.sxmic_error_incompatible,
            SxmicErrorCode.UNSUPPORTED_FORMAT to R.string.sxmic_error_incompatible,
            SxmicErrorCode.CONTENT_MISMATCH to R.string.sxmic_error_incompatible,
            SxmicErrorCode.ID_MISMATCH to R.string.sxmic_error_incompatible,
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
}
