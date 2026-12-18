package com.example.model

import java.util.UUID

enum class DiagSource {
    ANDROID,
    PWA,
    VPS
}

enum class DiagCategory {
    CONNECTION,
    CAMERA_MIC,
    SCREEN_CAPTURE,
    VPS_UPLOAD,
    VIDEO_PLAYBACK,
    BUFFERING,
    SYNC,
    UNHANDLED_EXCEPTION,
    PROCESS_LIFECYCLE,
    SERVER_HTTP
}

enum class DiagSeverity {
    INFO,
    WARN,
    ERROR,
    RECOVERY
}

enum class RetryOutcome {
    NONE,
    RETRY_SCHEDULED,
    RETRY_SUCCEEDED,
    RETRY_EXHAUSTED,
    RECOVERED,
    NOT_RETRYABLE
}

enum class ConnectionRoute {
    DIRECT,
    TURN,
    UNKNOWN
}

enum class QualityTier(val label: String, val maxBitrateBps: Int, val scaleDownBy: Double) {
    HD_720P("720p HD", 1_800_000, 1.0),
    SD_360P("360p Balanced", 600_000, 2.0),
    LOW_180P("180p Voice-Priority", 180_000, 4.0),
    AUDIO_ONLY("Audio Only (Weak Network)", 50_000, 4.0)
}

data class NetworkStatsSnapshot(
    val rttMs: Int? = null,
    val packetLossPct: Float? = null,
    val bitrateKbps: Int? = null,
    val qualityTier: String? = null
)

/**
 * Canonical Shared Diagnostics Contract across Android, Companion PWA, and Oracle VPS.
 * Uses one server-issued [callId] during calls, and a [requestId] for operations/failures
 * before or outside a call.
 */
data class SharedDiagnosticEvent(
    val eventId: String = "evt_and_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(8)}",
    val callId: String? = null,
    val requestId: String? = null,
    val source: DiagSource = DiagSource.ANDROID,
    val category: DiagCategory,
    val severity: DiagSeverity,
    val operation: String,
    val timestampMs: Long = System.currentTimeMillis(),
    val normalizedTimestampMs: Long = timestampMs,
    val errorCode: String? = null,
    val sanitizedCause: String = "",
    val retryOutcome: RetryOutcome = RetryOutcome.NONE,
    val routeType: ConnectionRoute = ConnectionRoute.UNKNOWN,
    val networkStats: NetworkStatsSnapshot? = null,
    val syncedToVps: Boolean = false
)

object CorrelationIds {
    fun newRequestId(): String =
        "req_${System.currentTimeMillis()}_${UUID.randomUUID().toString().replace("-", "").take(8)}"
}
