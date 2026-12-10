package com.uacompanion.riko

import android.content.Context
import android.os.SystemClock

data class VerificationOutcome(
    val verified: Boolean,
    val statusCode: String,
    val detail: String
)

/**
 * Verifies real Android execution outcomes instead of assuming an Intent launch succeeded.
 */
class ExecutionVerifier(
    private val context: Context,
    private val screenContextProvider: ScreenContextProvider
) {
    fun verifyAppForegrounded(
        expectedPackage: String,
        appLabel: String,
        timeoutMs: Long = 1800L
    ): VerificationOutcome {
        val accSvc = YueAccessibilityService.instance
        if (accSvc == null) {
            val enabled = YueAccessibilityService.isEnabled(context)
            val note = if (enabled) {
                "UNVERIFIED_ACC_PENDING: Launch sent for $appLabel, but Accessibility binding is pending."
            } else {
                "UNVERIFIED_NO_ACC: Launch sent for $appLabel, but Screen Control Accessibility is Off so foreground cannot be verified."
            }
            return VerificationOutcome(false, "UNVERIFIED_NO_ACCESSIBILITY", note)
        }

        val deadline = SystemClock.uptimeMillis() + timeoutMs
        var lastPkg = ""
        while (SystemClock.uptimeMillis() < deadline) {
            lastPkg = accSvc.getForegroundPackage().orEmpty()
            if (lastPkg.equals(expectedPackage, ignoreCase = true)) {
                return VerificationOutcome(
                    verified = true,
                    statusCode = "VERIFIED_FOREGROUND",
                    detail = "Confirmed $appLabel ($expectedPackage) is active in foreground."
                )
            }
            SystemClock.sleep(220L)
        }

        return VerificationOutcome(
            verified = false,
            statusCode = "FAILED_NOT_FOREGROUND",
            detail = "Launched $appLabel ($expectedPackage), but active foreground app is '${lastPkg.ifBlank { "unknown" }}'."
        )
    }

    fun verifyUiChangedOrUpdated(
        beforeSummary: String,
        afterSummary: String,
        actionLabel: String
    ): VerificationOutcome {
        if (afterSummary.isBlank()) {
            return VerificationOutcome(false, "UNVERIFIED_NO_UI", "$actionLabel ran, but no active UI tree was exposed.")
        }
        if (beforeSummary != afterSummary) {
            return VerificationOutcome(true, "VERIFIED_UI_CHANGED", "$actionLabel updated the visible UI cleanly.")
        }
        return VerificationOutcome(false, "VERIFIED_UI_UNCHANGED", "$actionLabel completed without visible UI changes.")
    }
}
