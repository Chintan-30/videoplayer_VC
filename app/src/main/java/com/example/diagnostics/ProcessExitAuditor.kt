package com.example.diagnostics

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import com.example.model.DiagCategory
import com.example.model.DiagSeverity
import com.example.model.DiagSource
import com.example.model.RetryOutcome
import com.example.model.SharedDiagnosticEvent
import java.io.File

/**
 * Audits previous OS process termination and installs a global uncaught exception recorder.
 * Strictly distinguishes confirmed OS crash reasons from unexplained OS process kills:
 * "If the OS kills the process without reporting a cause, label it an unexpected interruption,
 * not a confirmed crash reason."
 */
class ProcessExitAuditor(private val context: Context) {

    private val markerFile: File
        get() = File(context.filesDir, "wt_process_session_marker.txt")

    private val crashBreadCrumbFile: File
        get() = File(context.filesDir, "wt_uncaught_crash_breadcrumb.txt")

    fun markSessionActive(activeCallId: String?) {
        try {
            markerFile.writeText("ACTIVE|${activeCallId.orEmpty()}|${System.currentTimeMillis()}")
        } catch (_: Exception) {
            // Best-effort marker write during low-disk condition
        }
    }

    fun markSessionCleanExit() {
        try {
            if (markerFile.exists()) {
                markerFile.writeText("CLEAN||${System.currentTimeMillis()}")
            }
        } catch (_: Exception) {
            // Best-effort clean shutdown marker
        }
    }

    fun installGlobalUncaughtExceptionHandler(onPersistBlocking: (SharedDiagnosticEvent) -> Unit) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val activeCallId = readLastActiveCallId()
                val sanitized = DiagnosticsSanitizer.sanitizeThrowable(throwable)
                crashBreadCrumbFile.writeText(
                    "${System.currentTimeMillis()}|${activeCallId.orEmpty()}|$sanitized"
                )
                val event = SharedDiagnosticEvent(
                    callId = activeCallId,
                    source = DiagSource.ANDROID,
                    category = DiagCategory.UNHANDLED_EXCEPTION,
                    severity = DiagSeverity.ERROR,
                    operation = "runtime.uncaught_exception_${thread.name.take(24)}",
                    errorCode = throwable::class.java.simpleName.uppercase().take(48).ifBlank { "UNCAUGHT_EXCEPTION" },
                    sanitizedCause = sanitized,
                    retryOutcome = RetryOutcome.NOT_RETRYABLE
                )
                onPersistBlocking(DiagnosticsSanitizer.sanitizeEvent(event))
            } catch (_: Throwable) {
                // Never mask original uncaught throwable when delegating to Android OS
            } finally {
                previous?.uncaughtException(thread, throwable)
            }
        }
    }

    /**
     * Inspects previous session state on startup and returns any lifecycle diagnostic event
     * that occurred when the previous process exited.
     */
    fun auditPreviousExit(osReportedExitReasonOverride: Int? = null): SharedDiagnosticEvent? {
        // 1. Check if our uncaught exception handler wrote a confirmed crash breadcrumb
        if (crashBreadCrumbFile.exists()) {
            val raw = try {
                crashBreadCrumbFile.readText()
            } catch (_: Exception) {
                ""
            }
            try {
                crashBreadCrumbFile.delete()
            } catch (_: Exception) {
            }
            if (raw.isNotBlank()) {
                val parts = raw.split("|", limit = 3)
                val ts = parts.getOrNull(0)?.toLongOrNull() ?: System.currentTimeMillis()
                val callId = parts.getOrNull(1)?.ifBlank { null }
                val detail = parts.getOrNull(2).orEmpty()
                return DiagnosticsSanitizer.sanitizeEvent(
                    SharedDiagnosticEvent(
                        callId = callId,
                        source = DiagSource.ANDROID,
                        category = DiagCategory.UNHANDLED_EXCEPTION,
                        severity = DiagSeverity.ERROR,
                        operation = "process.previous_uncaught_crash",
                        timestampMs = ts,
                        errorCode = "CONFIRMED_UNCAUGHT_EXCEPTION",
                        sanitizedCause = "Previous session ended with uncaught exception: $detail",
                        retryOutcome = RetryOutcome.RECOVERED
                    )
                )
            }
        }

        // 2. Check if previous session exited without a clean marker
        if (!markerFile.exists()) return null
        val markerText = try {
            markerFile.readText()
        } catch (_: Exception) {
            return null
        }
        if (!markerText.startsWith("ACTIVE|")) return null

        val parts = markerText.split("|")
        val lastCallId = parts.getOrNull(1)?.ifBlank { null }
        val exitReason = osReportedExitReasonOverride ?: queryLatestOsExitReason()

        val isConfirmedCrash = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && (
            exitReason == ApplicationExitInfo.REASON_CRASH ||
                exitReason == ApplicationExitInfo.REASON_CRASH_NATIVE ||
                exitReason == ApplicationExitInfo.REASON_ANR
            )

        return if (isConfirmedCrash) {
            val code = when (exitReason) {
                ApplicationExitInfo.REASON_CRASH_NATIVE -> "OS_REPORTED_NATIVE_CRASH"
                ApplicationExitInfo.REASON_ANR -> "OS_REPORTED_ANR"
                else -> "OS_REPORTED_CRASH"
            }
            DiagnosticsSanitizer.sanitizeEvent(
                SharedDiagnosticEvent(
                    callId = lastCallId,
                    source = DiagSource.ANDROID,
                    category = DiagCategory.PROCESS_LIFECYCLE,
                    severity = DiagSeverity.ERROR,
                    operation = "process.previous_exit_audit",
                    errorCode = code,
                    sanitizedCause = "OS reported previous process exit code: $code",
                    retryOutcome = RetryOutcome.RECOVERED
                )
            )
        } else {
            // OS killed or reclaimed the process without reporting a confirmed crash cause
            DiagnosticsSanitizer.sanitizeEvent(
                SharedDiagnosticEvent(
                    callId = lastCallId,
                    source = DiagSource.ANDROID,
                    category = DiagCategory.PROCESS_LIFECYCLE,
                    severity = DiagSeverity.WARN,
                    operation = "process.previous_exit_audit",
                    errorCode = "UNEXPECTED_INTERRUPTION",
                    sanitizedCause = "Unexpected interruption (OS terminated process without reporting a crash cause)",
                    retryOutcome = RetryOutcome.RECOVERED
                )
            )
        }
    }

    private fun readLastActiveCallId(): String? {
        return try {
            if (!markerFile.exists()) return null
            val parts = markerFile.readText().split("|")
            parts.getOrNull(1)?.ifBlank { null }
        } catch (_: Exception) {
            null
        }
    }

    private fun queryLatestOsExitReason(): Int? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return null
            val reasons = am.getHistoricalProcessExitReasons(context.packageName, 0, 1)
            reasons.firstOrNull()?.reason
        } catch (_: Exception) {
            null
        }
    }
}
