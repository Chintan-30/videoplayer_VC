package com.example.model

data class PartnerInfo(
    val displayName: String,
    val platform: String,
    val online: Boolean
)

data class VpsVideoItem(
    val id: String,
    val title: String,
    val format: String,
    val sizeBytes: Long,
    val updatedAtMs: Long,
    val streamPath: String
)

data class IceServerConfig(
    val urls: List<String>,
    val username: String? = null,
    val credential: String? = null
)

enum class CallPhase {
    IDLE,
    OUTGOING_RINGING,
    INCOMING_RINGING,
    CONNECTING,
    ACTIVE,
    RECONNECTING
}

sealed interface ShareMode {
    data object None : ShareMode
    data class LocalScreenShare(val hasInternalAudio: Boolean) : ShareMode
    data object RemoteScreenShare : ShareMode
    data class SharedVpsVideo(
        val videoId: String,
        val videoTitle: String,
        val isPlaying: Boolean,
        val positionMs: Long,
        val isBuffering: Boolean = false
    ) : ShareMode
}

enum class AudioOutputRoute(val label: String) {
    SPEAKER("Speakerphone"),
    EARPIECE_OR_HEADSET("Earpiece / Headset")
}

data class LocalAudioMixState(
    val callVoiceVolume: Float = 1.0f,
    val isCallVoiceMuted: Boolean = false,
    val mediaVolume: Float = 1.0f,
    val isMediaMuted: Boolean = false,
    val outputRoute: AudioOutputRoute = AudioOutputRoute.SPEAKER
) {
    val effectiveVoiceGain: Float
        get() = if (isCallVoiceMuted) 0f else callVoiceVolume.coerceIn(0f, 1f)

    val effectiveMediaGain: Float
        get() = if (isMediaMuted) 0f else mediaVolume.coerceIn(0f, 1f)
}

/**
 * Coarse-grained Call UI State.
 * Kept strictly isolated from 1-2s network stats ticks so video renderers never blink
 * and the Share button never flickers between enabled and disabled.
 */
data class CallControlUiState(
    val phase: CallPhase = CallPhase.IDLE,
    val callId: String? = null,
    val incomingCallerName: String? = null,
    val incomingCallerPlatform: String? = null,
    val endedByUser: Boolean = false,
    val isMicMuted: Boolean = false,
    val isCameraOff: Boolean = false,
    val isFrontCamera: Boolean = true,
    val isSelfLargeInNormalCall: Boolean = false,
    val shareMode: ShareMode = ShareMode.None,
    val isFullScreen: Boolean = false,
    val controlsVisible: Boolean = true,
    val statusBanner: String? = null
) {
    val isInCallScreenVisible: Boolean
        get() = phase == CallPhase.OUTGOING_RINGING ||
            phase == CallPhase.CONNECTING ||
            phase == CallPhase.ACTIVE ||
            phase == CallPhase.RECONNECTING

    /**
     * Deterministic Share button state — only disabled when not yet active in a call
     * or when the remote partner currently holds the screen-share lock.
     */
    val isShareButtonEnabled: Boolean
        get() = phase == CallPhase.ACTIVE && shareMode !is ShareMode.RemoteScreenShare
}

data class CallTelemetryUiState(
    val routeType: ConnectionRoute = ConnectionRoute.UNKNOWN,
    val rttMs: Int? = null,
    val packetLossPct: Float? = null,
    val outboundVideoKbps: Int? = null,
    val qualityTier: QualityTier = QualityTier.HD_720P,
    val isWeakNetworkActive: Boolean = false,
    val callDurationSec: Long = 0L
)

sealed interface UploadUiState {
    data object Idle : UploadUiState
    data class Uploading(val progressFraction: Float, val requestId: String) : UploadUiState
    data class Success(val videoId: String, val requestId: String) : UploadUiState
    data class Error(val message: String, val errorCode: String, val requestId: String) : UploadUiState
}
