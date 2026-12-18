package com.example.viewmodel

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.local.CallSessionEntity
import com.example.data.local.PreferencesManager
import com.example.data.local.StoredPairingConfig
import com.example.data.network.ApiResult
import com.example.data.network.VpsHttpClient
import com.example.data.network.VpsTlsPolicyController
import com.example.data.repository.DiagnosticsRepository
import com.example.di.AppContainer
import com.example.model.AudioOutputRoute
import com.example.model.CallControlUiState
import com.example.model.CallPhase
import com.example.model.CallTelemetryUiState
import com.example.model.ConnectionRoute
import com.example.model.CorrelationIds
import com.example.model.DiagCategory
import com.example.model.DiagSeverity
import com.example.model.IceServerConfig
import com.example.model.LocalAudioMixState
import com.example.model.PartnerInfo
import com.example.model.QualityTier
import com.example.model.RetryOutcome
import com.example.model.ShareMode
import com.example.model.SharedDiagnosticEvent
import com.example.model.UploadUiState
import com.example.model.VpsVideoItem
import com.example.rtc.RemoteSharedMediaSnapshot
import com.example.rtc.SignalingClient
import com.example.rtc.SignalingEvent
import com.example.rtc.SyncedVpsPlayerController
import com.example.rtc.VpsPlayerUiState
import com.example.rtc.WebRtcCallEngine
import com.example.service.CallForegroundService
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

enum class ActiveScreenRoute {
    HOME,
    VPS_LIBRARY,
    DIAGNOSTICS
}

class WatchTogetherViewModel(
    private val appContext: Context,
    private val preferencesManager: PreferencesManager,
    private val vpsHttpClient: VpsHttpClient,
    private val diagnosticsRepository: DiagnosticsRepository,
    val signalingClient: SignalingClient,
    val webRtcCallEngine: WebRtcCallEngine,
    val syncedVpsPlayerController: SyncedVpsPlayerController,
    private val tlsPolicyController: VpsTlsPolicyController? = null
) : ViewModel() {

    private val _currentRoute = MutableStateFlow(ActiveScreenRoute.HOME)
    val currentRoute: StateFlow<ActiveScreenRoute> = _currentRoute.asStateFlow()

    val pairingConfig: StateFlow<StoredPairingConfig> = preferencesManager.pairingConfigFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, StoredPairingConfig())

    val isSignalingConnected: StateFlow<Boolean> = signalingClient.isConnected

    private val _partnerPresence = MutableStateFlow<PartnerInfo?>(null)
    val partnerPresence: StateFlow<PartnerInfo?> = _partnerPresence.asStateFlow()

    private val _rejoinableCallIdOnHome = MutableStateFlow<String?>(null)
    val rejoinableCallIdOnHome: StateFlow<String?> = _rejoinableCallIdOnHome.asStateFlow()

    private val _generatedPairCode = MutableStateFlow<String?>(null)
    val generatedPairCode: StateFlow<String?> = _generatedPairCode.asStateFlow()

    private val _pairingFeedback = MutableStateFlow<String?>(null)
    val pairingFeedback: StateFlow<String?> = _pairingFeedback.asStateFlow()

    private val _isPairingBusy = MutableStateFlow(false)
    val isPairingBusy: StateFlow<Boolean> = _isPairingBusy.asStateFlow()

    // Coarse-grained Call UI State (never updated by 1Hz stats or playback clocks)
    private val _callControlState = MutableStateFlow(CallControlUiState())
    val callControlState: StateFlow<CallControlUiState> = _callControlState.asStateFlow()

    // Fine-grained 1-2s telemetry & duration StateFlow
    private val _callTelemetryState = MutableStateFlow(CallTelemetryUiState())
    val callTelemetryState: StateFlow<CallTelemetryUiState> = _callTelemetryState.asStateFlow()

    // Independent local audio controls (Call Voice vs Media Volume)
    private val _audioMixState = MutableStateFlow(LocalAudioMixState())
    val audioMixState: StateFlow<LocalAudioMixState> = _audioMixState.asStateFlow()

    // VPS Video Library & Upload state
    private val _vpsVideos = MutableStateFlow<List<VpsVideoItem>>(emptyList())
    val vpsVideos: StateFlow<List<VpsVideoItem>> = _vpsVideos.asStateFlow()

    private val _isLibraryLoading = MutableStateFlow(false)
    val isLibraryLoading: StateFlow<Boolean> = _isLibraryLoading.asStateFlow()

    private val _libraryError = MutableStateFlow<String?>(null)
    val libraryError: StateFlow<String?> = _libraryError.asStateFlow()

    private val _soloPreviewVideo = MutableStateFlow<VpsVideoItem?>(null)
    val soloPreviewVideo: StateFlow<VpsVideoItem?> = _soloPreviewVideo.asStateFlow()

    private val _uploadState = MutableStateFlow<UploadUiState>(UploadUiState.Idle)
    val uploadState: StateFlow<UploadUiState> = _uploadState.asStateFlow()

    val playerUiState: StateFlow<VpsPlayerUiState> = syncedVpsPlayerController.playerState

    // Diagnostics streams
    val recentCallSessions: StateFlow<List<CallSessionEntity>> = diagnosticsRepository.recentCallsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val recentDiagnosticEvents: StateFlow<List<SharedDiagnosticEvent>> = diagnosticsRepository.recentEventsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private var activeIceServers: List<IceServerConfig> = emptyList()
    private var uploadJob: Job? = null
    private var callTimerJob: Job? = null
    private var autoHideControlsJob: Job? = null
    private var hasCameraPermCached = false
    private var hasMicPermCached = false

    init {
        observePreferencesAndConnect()
        observeSignalingEvents()
        bindWebRtcListener()
        bindPlayerSyncCommands()
    }

    fun navigateTo(route: ActiveScreenRoute) {
        if (route != ActiveScreenRoute.VPS_LIBRARY) {
            stopSoloPreview()
        }
        _currentRoute.value = route
        if (route == ActiveScreenRoute.VPS_LIBRARY) {
            refreshVpsVideoLibrary()
        } else if (route == ActiveScreenRoute.DIAGNOSTICS) {
            diagnosticsRepository.flushOfflineQueueAsync()
        }
    }

    fun navigateBackToHome() {
        stopSoloPreview()
        _currentRoute.value = ActiveScreenRoute.HOME
    }

    private fun observePreferencesAndConnect() {
        viewModelScope.launch {
            preferencesManager.audioMixFlow.collect { savedMix ->
                _audioMixState.value = savedMix
                applyLocalAudioMixToEngines(savedMix)
            }
        }
        viewModelScope.launch {
            preferencesManager.pairingConfigFlow.collect { cfg ->
                tlsPolicyController?.updatePolicy(
                    vpsBaseUrl = cfg.vpsBaseUrl,
                    allowSelfSigned = cfg.allowSelfSignedTls,
                    existingPinnedSha256 = cfg.pinnedTlsCertSha256
                )
                if (cfg.partnerName.isNotBlank() && _partnerPresence.value == null) {
                    _partnerPresence.value = PartnerInfo(
                        displayName = cfg.partnerName,
                        platform = cfg.partnerPlatform,
                        online = false
                    )
                }
                if (cfg.isVpsConfigured && cfg.isPaired) {
                    signalingClient.connect(cfg.vpsBaseUrl, cfg.pairToken)
                    refreshPairStatusFromVps(cfg)
                }
            }
        }
    }

    private fun refreshPairStatusFromVps(cfg: StoredPairingConfig) {
        viewModelScope.launch {
            when (val res = vpsHttpClient.fetchPairStatus(cfg.vpsBaseUrl, cfg.pairToken)) {
                is ApiResult.Success -> {
                    res.data.partner?.let { p ->
                        _partnerPresence.value = p
                        preferencesManager.updatePartnerMetadata(p.displayName, p.platform)
                    }
                    _rejoinableCallIdOnHome.value = res.data.activeCallId
                }
                is ApiResult.Failure -> {
                    if (res.httpStatus != null && res.httpStatus >= 500) {
                        diagnosticsRepository.recordEvent(
                            category = DiagCategory.SERVER_HTTP,
                            severity = DiagSeverity.ERROR,
                            operation = "pair.fetch_status",
                            requestId = res.requestId,
                            errorCode = res.errorCode,
                            cause = res.sanitizedMessage,
                            retryOutcome = RetryOutcome.RETRY_SCHEDULED
                        )
                    }
                }
            }
        }
    }

    fun setAllowSelfSignedTls(allow: Boolean) {
        viewModelScope.launch {
            preferencesManager.setAllowSelfSignedTls(allow)
            val cfg = pairingConfig.value
            tlsPolicyController?.updatePolicy(
                vpsBaseUrl = cfg.vpsBaseUrl,
                allowSelfSigned = allow,
                existingPinnedSha256 = cfg.pinnedTlsCertSha256
            )
            _pairingFeedback.value = if (allow) {
                "Self-signed / sslip.io certificate pinning (SHA-256 TOFU) enabled for this VPS."
            } else {
                "Strict CA-only TLS verification enabled."
            }
        }
    }

    fun resetPinnedTlsCertificate() {
        viewModelScope.launch {
            tlsPolicyController?.clearPinnedCertificate()
            preferencesManager.clearPinnedTlsCertificate()
            _pairingFeedback.value = "Cleared pinned SSL certificate. The new certificate will pin on your next connection."
        }
    }

    private suspend fun buildSslFailureFeedback(url: String, failure: ApiResult.Failure): String {
        if (failure.errorCode.startsWith("SSL_") && url.startsWith("https://", ignoreCase = true)) {
            val httpAlive = vpsHttpClient.probePlainHttpReachability(url)
            if (httpAlive) {
                return "Your VPS is live on HTTP (http://), but port 443 failed TLS (${failure.errorCode}). Switch the scheme chip to http:// for immediate Android testing, or enable ZeroSSL/Caddy HTTPS on port 443 so Companion PWA camera/mic works in browsers."
            }
        }
        return failure.sanitizedMessage
    }

    fun saveVpsServerSettings(vpsUrl: String, displayName: String) {
        viewModelScope.launch {
            _isPairingBusy.value = true
            _pairingFeedback.value = null
            val normalized = PreferencesManager.normalizeVpsUrl(vpsUrl)
            val prevCfg = pairingConfig.value
            tlsPolicyController?.updatePolicy(
                vpsBaseUrl = normalized,
                allowSelfSigned = prevCfg.allowSelfSignedTls,
                existingPinnedSha256 = prevCfg.pinnedTlsCertSha256
            )
            preferencesManager.saveVpsUrlAndName(normalized, displayName)

            when (val health = vpsHttpClient.checkHealth(normalized)) {
                is ApiResult.Success -> {
                    val pinNote = tlsPolicyController?.pinnedCertSha256
                        ?.takeIf { it.isNotBlank() }
                        ?.let { " (SHA-256 certificate pinned)" }
                        .orEmpty()
                    _pairingFeedback.value = "Connected to Oracle VPS successfully$pinNote."
                    val cfg = pairingConfig.value
                    if (cfg.isPaired) {
                        signalingClient.connect(normalized, cfg.pairToken)
                    }
                }
                is ApiResult.Failure -> {
                    val guidance = buildSslFailureFeedback(normalized, health)
                    _pairingFeedback.value = "VPS connection issue (${health.errorCode}): $guidance"
                    diagnosticsRepository.recordEvent(
                        category = DiagCategory.CONNECTION,
                        severity = DiagSeverity.ERROR,
                        operation = "vps.health_check",
                        requestId = health.requestId,
                        errorCode = health.errorCode,
                        cause = guidance,
                        retryOutcome = if (health.retryable) RetryOutcome.RETRY_SCHEDULED else RetryOutcome.NOT_RETRYABLE
                    )
                }
            }
            _isPairingBusy.value = false
        }
    }

    fun generateOneTimePairCode(vpsUrlInput: String, displayNameInput: String) {
        viewModelScope.launch {
            val normalized = PreferencesManager.normalizeVpsUrl(
                vpsUrlInput.ifBlank { pairingConfig.value.vpsBaseUrl }
            )
            if (normalized.isBlank()) {
                _pairingFeedback.value = "Enter your Oracle VPS URL first."
                return@launch
            }
            _isPairingBusy.value = true
            _pairingFeedback.value = null
            val prevCfg = pairingConfig.value
            tlsPolicyController?.updatePolicy(
                vpsBaseUrl = normalized,
                allowSelfSigned = prevCfg.allowSelfSignedTls,
                existingPinnedSha256 = prevCfg.pinnedTlsCertSha256
            )
            preferencesManager.saveVpsUrlAndName(normalized, displayNameInput)
            val cfg = pairingConfig.value

            when (val res = vpsHttpClient.createPairCode(normalized, displayNameInput.ifBlank { cfg.displayName }, cfg.deviceId)) {
                is ApiResult.Success -> {
                    _generatedPairCode.value = res.data.code
                    preferencesManager.savePairingCredentials(
                        pairId = res.data.pairId,
                        pairToken = res.data.pairToken,
                        role = res.data.role
                    )
                    signalingClient.connect(normalized, res.data.pairToken)
                    diagnosticsRepository.recordEvent(
                        category = DiagCategory.CONNECTION,
                        severity = DiagSeverity.INFO,
                        operation = "pair.generate_code",
                        requestId = res.requestId,
                        cause = "Generated one-time 6-digit pairing code and QR link"
                    )
                }
                is ApiResult.Failure -> {
                    val guidance = buildSslFailureFeedback(normalized, res)
                    _pairingFeedback.value = "(${res.errorCode}) $guidance"
                    diagnosticsRepository.recordEvent(
                        category = DiagCategory.CONNECTION,
                        severity = DiagSeverity.ERROR,
                        operation = "pair.generate_code",
                        requestId = res.requestId,
                        errorCode = res.errorCode,
                        cause = guidance,
                        retryOutcome = RetryOutcome.NOT_RETRYABLE
                    )
                }
            }
            _isPairingBusy.value = false
        }
    }

    fun joinWithSixDigitCode(vpsUrlInput: String, displayNameInput: String, sixDigitCode: String) {
        viewModelScope.launch {
            val normalized = PreferencesManager.normalizeVpsUrl(
                vpsUrlInput.ifBlank { pairingConfig.value.vpsBaseUrl }
            )
            val cleanCode = sixDigitCode.filter { it.isDigit() }
            if (normalized.isBlank() || cleanCode.length != 6) {
                _pairingFeedback.value = "Enter your VPS URL and a valid 6-digit pairing code."
                return@launch
            }
            _isPairingBusy.value = true
            _pairingFeedback.value = null
            val prevCfg = pairingConfig.value
            tlsPolicyController?.updatePolicy(
                vpsBaseUrl = normalized,
                allowSelfSigned = prevCfg.allowSelfSignedTls,
                existingPinnedSha256 = prevCfg.pinnedTlsCertSha256
            )
            preferencesManager.saveVpsUrlAndName(normalized, displayNameInput)
            val cfg = pairingConfig.value

            when (val res = vpsHttpClient.joinPairCode(normalized, cleanCode, displayNameInput.ifBlank { cfg.displayName }, cfg.deviceId)) {
                is ApiResult.Success -> {
                    _generatedPairCode.value = null
                    _partnerPresence.value = res.data.partner
                    preferencesManager.savePairingCredentials(
                        pairId = res.data.pairId,
                        pairToken = res.data.pairToken,
                        role = res.data.role,
                        partnerName = res.data.partner.displayName,
                        partnerPlatform = res.data.partner.platform
                    )
                    _pairingFeedback.value = "Paired permanently with ${res.data.partner.displayName}!"
                    signalingClient.connect(normalized, res.data.pairToken)
                    diagnosticsRepository.recordEvent(
                        category = DiagCategory.CONNECTION,
                        severity = DiagSeverity.INFO,
                        operation = "pair.join_succeeded",
                        requestId = res.requestId,
                        cause = "Completed permanent 1-to-1 pairing (${res.data.partner.platform})"
                    )
                }
                is ApiResult.Failure -> {
                    val guidance = buildSslFailureFeedback(normalized, res)
                    _pairingFeedback.value = "(${res.errorCode}) $guidance"
                    diagnosticsRepository.recordEvent(
                        category = DiagCategory.CONNECTION,
                        severity = DiagSeverity.ERROR,
                        operation = "pair.join_code",
                        requestId = res.requestId,
                        errorCode = res.errorCode,
                        cause = guidance,
                        retryOutcome = RetryOutcome.NOT_RETRYABLE
                    )
                }
            }
            _isPairingBusy.value = false
        }
    }

    fun unpairDevice() {
        viewModelScope.launch {
            signalingClient.disconnect()
            preferencesManager.unpairDevice()
            _partnerPresence.value = null
            _generatedPairCode.value = null
            _pairingFeedback.value = "Device unpaired."
        }
    }

    // --- Direct Video Calling ---

    fun startOutgoingDirectCall(hasCameraPerm: Boolean, hasMicPerm: Boolean) {
        hasCameraPermCached = hasCameraPerm
        hasMicPermCached = hasMicPerm

        if (!hasMicPerm && !hasCameraPerm) {
            diagnosticsRepository.recordEventAsync(
                category = DiagCategory.CAMERA_MIC,
                severity = DiagSeverity.ERROR,
                operation = "call.permissions_check",
                errorCode = "CAMERA_AND_MIC_DENIED",
                cause = "Both camera and microphone permissions were denied before starting call",
                retryOutcome = RetryOutcome.NOT_RETRYABLE
            )
        }

        CallForegroundService.startForCall(appContext)
        _callControlState.update {
            CallControlUiState(
                phase = CallPhase.OUTGOING_RINGING,
                endedByUser = false,
                isMicMuted = false,
                isCameraOff = !hasCameraPerm,
                controlsVisible = true
            )
        }
        webRtcCallEngine.startLocalMedia(
            hasCameraPermission = hasCameraPerm,
            hasMicPermission = hasMicPerm,
            isMicMuted = false,
            isCameraOff = !hasCameraPerm,
            useFrontCamera = true
        )
        webRtcCallEngine.applyIndependentAudioGains(
            voiceGain = _audioMixState.value.effectiveVoiceGain,
            mediaGain = _audioMixState.value.effectiveMediaGain
        )

        val sent = signalingClient.sendJson("call:invite")
        if (!sent) {
            diagnosticsRepository.recordEventAsync(
                category = DiagCategory.CONNECTION,
                severity = DiagSeverity.ERROR,
                operation = "call.send_invite",
                errorCode = "SIGNALING_NOT_CONNECTED",
                cause = "Attempted call while VPS signaling socket was disconnected",
                retryOutcome = RetryOutcome.RETRY_SCHEDULED
            )
        }
    }

    fun acceptIncomingCall(hasCameraPerm: Boolean, hasMicPerm: Boolean) {
        hasCameraPermCached = hasCameraPerm
        hasMicPermCached = hasMicPerm
        val callId = _callControlState.value.callId ?: return

        CallForegroundService.startForCall(appContext)
        _callControlState.update {
            it.copy(
                phase = CallPhase.CONNECTING,
                endedByUser = false,
                isCameraOff = !hasCameraPerm,
                controlsVisible = true
            )
        }
        viewModelScope.launch {
            diagnosticsRepository.startOrUpdateCallSession(
                callId = callId,
                partnerLabel = _partnerPresence.value?.displayName ?: "Partner"
            )
            diagnosticsRepository.recordEvent(
                category = DiagCategory.CONNECTION,
                severity = DiagSeverity.INFO,
                operation = "call.accept",
                callId = callId,
                cause = "Accepted incoming video call"
            )
        }

        webRtcCallEngine.startLocalMedia(
            hasCameraPermission = hasCameraPerm,
            hasMicPermission = hasMicPerm,
            isMicMuted = _callControlState.value.isMicMuted,
            isCameraOff = !hasCameraPerm,
            useFrontCamera = _callControlState.value.isFrontCamera
        )
        webRtcCallEngine.applyIndependentAudioGains(
            voiceGain = _audioMixState.value.effectiveVoiceGain,
            mediaGain = _audioMixState.value.effectiveMediaGain
        )
        webRtcCallEngine.preparePeerConnection(activeIceServers)
        signalingClient.sendJson("call:accept") {
            put("callId", callId)
        }
        startCallDurationClock()
    }

    fun declineIncomingCall() {
        val callId = _callControlState.value.callId
        signalingClient.sendJson("call:decline") {
            if (callId != null) put("callId", callId)
        }
        viewModelScope.launch {
            if (callId != null) {
                diagnosticsRepository.recordEvent(
                    category = DiagCategory.CONNECTION,
                    severity = DiagSeverity.INFO,
                    operation = "call.decline",
                    callId = callId,
                    cause = "Declined incoming video call"
                )
                diagnosticsRepository.finishCallSession(callId, "Declined")
            }
        }
        _callControlState.value = CallControlUiState()
    }

    fun rejoinActiveCallFromHome(callId: String, hasCameraPerm: Boolean, hasMicPerm: Boolean) {
        hasCameraPermCached = hasCameraPerm
        hasMicPermCached = hasMicPerm
        CallForegroundService.startForCall(appContext)
        _callControlState.update {
            it.copy(
                phase = CallPhase.RECONNECTING,
                callId = callId,
                endedByUser = false,
                controlsVisible = true,
                statusBanner = "Rejoining active call & syncing playback…"
            )
        }
        webRtcCallEngine.startLocalMedia(
            hasCameraPermission = hasCameraPerm,
            hasMicPermission = hasMicPerm,
            isMicMuted = _callControlState.value.isMicMuted,
            isCameraOff = _callControlState.value.isCameraOff,
            useFrontCamera = _callControlState.value.isFrontCamera
        )
        signalingClient.sendJson("call:rejoin") {
            put("callId", callId)
        }
        startCallDurationClock()
    }

    /**
     * Explicit user End Call: sets [endedByUser] = true so auto-rejoin NEVER fires after hangup.
     */
    fun endCallByUser() {
        val callId = _callControlState.value.callId
        _callControlState.update { it.copy(endedByUser = true, phase = CallPhase.IDLE) }
        signalingClient.sendJson("call:end") {
            if (callId != null) put("callId", callId)
        }
        viewModelScope.launch {
            if (callId != null) {
                diagnosticsRepository.recordEvent(
                    category = DiagCategory.CONNECTION,
                    severity = DiagSeverity.INFO,
                    operation = "call.end_by_user",
                    callId = callId,
                    cause = "User tapped End Call; automatic reconnect disabled"
                )
                diagnosticsRepository.finishCallSession(callId, "Ended by user")
            }
        }
        cleanupActiveCallEngines()
    }

    // --- In-Call Controls (Mic, Camera, Swap Tiles, Full Screen, Auto-hide) ---

    fun toggleMicMute() {
        val nextMuted = !_callControlState.value.isMicMuted
        _callControlState.update { it.copy(isMicMuted = nextMuted) }
        // Only mutes outgoing voice mic — never touches movie or shared media audio!
        webRtcCallEngine.setMicMuted(nextMuted)
        resetControlsAutoHideTimer()
    }

    fun toggleCameraMute() {
        val nextOff = !_callControlState.value.isCameraOff
        _callControlState.update { it.copy(isCameraOff = nextOff) }
        webRtcCallEngine.setCameraOff(nextOff)
        resetControlsAutoHideTimer()
    }

    fun flipCamera() {
        webRtcCallEngine.flipCamera { isFront ->
            _callControlState.update { it.copy(isFrontCamera = isFront) }
        }
        resetControlsAutoHideTimer()
    }

    /**
     * WhatsApp / Samsung Dialer style tap-to-swap in normal calls:
     * Only flips [isSelfLargeInNormalCall] slot assignment without recreating WebRTC tracks!
     */
    fun toggleNormalCallPrimaryTile() {
        if (_callControlState.value.shareMode == ShareMode.None) {
            _callControlState.update {
                it.copy(isSelfLargeInNormalCall = !it.isSelfLargeInNormalCall)
            }
        }
    }

    fun toggleFullScreen() {
        _callControlState.update { state ->
            val nextFull = !state.isFullScreen
            state.copy(isFullScreen = nextFull, controlsVisible = true)
        }
        resetControlsAutoHideTimer()
    }

    fun onCallStageTapped() {
        _callControlState.update { it.copy(controlsVisible = !it.controlsVisible) }
        if (_callControlState.value.controlsVisible) {
            resetControlsAutoHideTimer()
        }
    }

    private fun resetControlsAutoHideTimer() {
        autoHideControlsJob?.cancel()
        if (_callControlState.value.shareMode == ShareMode.None && !_callControlState.value.isFullScreen) {
            return
        }
        autoHideControlsJob = viewModelScope.launch {
            delay(4_500L)
            if (_callControlState.value.shareMode != ShareMode.None || _callControlState.value.isFullScreen) {
                _callControlState.update { it.copy(controlsVisible = false) }
            }
        }
    }

    // --- Share Entire Phone Screen & Synced VPS Video ---

    fun onScreenSharePermissionResult(resultCode: Int, data: Intent?) {
        val callId = _callControlState.value.callId
        if (resultCode != Activity.RESULT_OK || data == null) {
            viewModelScope.launch {
                diagnosticsRepository.recordEvent(
                    category = DiagCategory.SCREEN_CAPTURE,
                    severity = DiagSeverity.ERROR,
                    operation = "screen_share.request_permission",
                    callId = callId,
                    errorCode = "SCREEN_PERMISSION_DENIED",
                    cause = "User denied Android screen capture permission; continuing video call",
                    retryOutcome = RetryOutcome.NOT_RETRYABLE
                )
            }
            _callControlState.update {
                it.copy(statusBanner = "Screen share cancelled — call continues normally")
            }
            clearBannerLater()
            return
        }

        // Promote foreground service to include MEDIA_PROJECTION immediately before getMediaProjection()
        CallForegroundService.promoteForScreenShare(appContext)

        viewModelScope.launch {
            // Brief yield so FGS promotion commits in ActivityManager before getMediaProjection
            delay(120L)
            val startResult = webRtcCallEngine.startEntirePhoneScreenShare(resultCode, data)
            startResult.onSuccess { hasInternalAudio ->
                _callControlState.update {
                    it.copy(
                        shareMode = ShareMode.LocalScreenShare(hasInternalAudio = hasInternalAudio),
                        controlsVisible = true
                    )
                }
                signalingClient.sendJson("share:start") {
                    put("mode", "SCREEN")
                    put("hasScreenAudio", hasInternalAudio)
                }
                diagnosticsRepository.recordEvent(
                    category = DiagCategory.SCREEN_CAPTURE,
                    severity = DiagSeverity.INFO,
                    operation = "screen_share.started",
                    callId = callId,
                    cause = "Sharing entire phone screen (internalAudio=$hasInternalAudio)"
                )
                resetControlsAutoHideTimer()
            }.onFailure { err ->
                _callControlState.update {
                    it.copy(statusBanner = "Could not start screen share (${err.javaClass.simpleName})")
                }
                clearBannerLater()
            }
        }
    }

    fun startSharedVpsVideoInCall(video: VpsVideoItem) {
        val cfg = pairingConfig.value
        val callId = _callControlState.value.callId
        if (_callControlState.value.shareMode is ShareMode.LocalScreenShare) {
            webRtcCallEngine.stopEntirePhoneScreenShare()
        }

        _callControlState.update {
            it.copy(
                shareMode = ShareMode.SharedVpsVideo(
                    videoId = video.id,
                    videoTitle = video.title,
                    isPlaying = true,
                    positionMs = 0L
                ),
                controlsVisible = true
            )
        }

        syncedVpsPlayerController.loadAndSyncVideo(
            baseUrl = cfg.vpsBaseUrl,
            pairToken = cfg.pairToken,
            activeCallId = callId,
            videoId = video.id,
            videoTitle = video.title,
            startPositionMs = 0L,
            shouldPlay = true
        )

        signalingClient.sendJson("share:start") {
            put("mode", "VPS_VIDEO")
            put("videoId", video.id)
            put("videoTitle", video.title)
            put("positionMs", 0L)
        }
        resetControlsAutoHideTimer()
    }

    fun stopActiveSharing() {
        val currentShare = _callControlState.value.shareMode
        if (currentShare is ShareMode.LocalScreenShare) {
            webRtcCallEngine.stopEntirePhoneScreenShare()
            CallForegroundService.startForCall(appContext) // Demote FGS back to camera|microphone
        } else if (currentShare is ShareMode.SharedVpsVideo) {
            syncedVpsPlayerController.stopSharedVideo()
        }
        _callControlState.update {
            it.copy(shareMode = ShareMode.None, controlsVisible = true)
        }
        signalingClient.sendJson("share:stop") {
            _callControlState.value.callId?.let { put("callId", it) }
        }
    }

    // --- Independent Local Audio Controls ---

    fun setCallVoiceVolume(volume: Float) {
        val updated = _audioMixState.value.copy(
            callVoiceVolume = volume.coerceIn(0f, 1f),
            isCallVoiceMuted = false
        )
        updateLocalAudioMix(updated)
    }

    fun toggleCallVoiceMute() {
        val updated = _audioMixState.value.copy(
            isCallVoiceMuted = !_audioMixState.value.isCallVoiceMuted
        )
        updateLocalAudioMix(updated)
    }

    fun setMediaVolume(volume: Float) {
        val updated = _audioMixState.value.copy(
            mediaVolume = volume.coerceIn(0f, 1f),
            isMediaMuted = false
        )
        updateLocalAudioMix(updated)
    }

    fun toggleMediaMute() {
        val updated = _audioMixState.value.copy(
            isMediaMuted = !_audioMixState.value.isMediaMuted
        )
        updateLocalAudioMix(updated)
    }

    fun setAudioOutputRoute(route: AudioOutputRoute) {
        val updated = _audioMixState.value.copy(outputRoute = route)
        _audioMixState.value = updated
        webRtcCallEngine.configureCallAudioRouting(route)
    }

    private fun updateLocalAudioMix(mix: LocalAudioMixState) {
        _audioMixState.value = mix
        applyLocalAudioMixToEngines(mix)
        viewModelScope.launch {
            preferencesManager.saveLocalAudioMix(mix)
        }
    }

    private fun applyLocalAudioMixToEngines(mix: LocalAudioMixState) {
        webRtcCallEngine.applyIndependentAudioGains(
            voiceGain = mix.effectiveVoiceGain,
            mediaGain = mix.effectiveMediaGain
        )
        syncedVpsPlayerController.setLocalMediaVolume(mix.effectiveMediaGain)
    }

    // --- VPS Video Library & Password-Protected Upload ---

    fun refreshVpsVideoLibrary() {
        val cfg = pairingConfig.value
        if (!cfg.isVpsConfigured || !cfg.isPaired) {
            _libraryError.value = "Pair with your Oracle VPS first to browse the VPS video folder."
            return
        }
        viewModelScope.launch {
            _isLibraryLoading.value = true
            _libraryError.value = null
            when (val res = vpsHttpClient.fetchVideoLibrary(cfg.vpsBaseUrl, cfg.pairToken, _callControlState.value.callId)) {
                is ApiResult.Success -> {
                    _vpsVideos.value = res.data.videos
                }
                is ApiResult.Failure -> {
                    _libraryError.value = res.sanitizedMessage
                    diagnosticsRepository.recordEvent(
                        category = DiagCategory.VIDEO_PLAYBACK,
                        severity = DiagSeverity.ERROR,
                        operation = "vps.fetch_video_library",
                        requestId = res.requestId,
                        errorCode = res.errorCode,
                        cause = res.sanitizedMessage,
                        retryOutcome = if (res.retryable) RetryOutcome.RETRY_SCHEDULED else RetryOutcome.NOT_RETRYABLE
                    )
                }
            }
            _isLibraryLoading.value = false
        }
    }

    fun startSoloVideoPreview(video: VpsVideoItem) {
        val cfg = pairingConfig.value
        _soloPreviewVideo.value = video
        syncedVpsPlayerController.loadAndSyncVideo(
            baseUrl = cfg.vpsBaseUrl,
            pairToken = cfg.pairToken,
            activeCallId = null,
            videoId = video.id,
            videoTitle = video.title,
            startPositionMs = 0L,
            shouldPlay = true
        )
    }

    fun stopSoloPreview() {
        if (_soloPreviewVideo.value != null) {
            _soloPreviewVideo.value = null
            if (_callControlState.value.shareMode !is ShareMode.SharedVpsVideo) {
                syncedVpsPlayerController.stopSharedVideo()
            }
        }
    }

    /**
     * Uploads a video selected via Android's zero-permission document picker directly to the VPS.
     * [transientUploadPassword] is used ONLY for this single HTTP request header and never stored.
     */
    fun uploadVideoToVps(videoUri: Uri, transientUploadPassword: String) {
        val cfg = pairingConfig.value
        val reqId = CorrelationIds.newRequestId()
        uploadJob?.cancel()
        uploadJob = viewModelScope.launch {
            _uploadState.value = UploadUiState.Uploading(0f, reqId)

            val result = vpsHttpClient.uploadVideoToVps(
                context = appContext,
                baseUrl = cfg.vpsBaseUrl,
                pairToken = cfg.pairToken,
                videoUri = videoUri,
                uploadPassword = transientUploadPassword,
                activeCallId = _callControlState.value.callId,
                requestId = reqId,
                onProgress = { progress ->
                    _uploadState.value = UploadUiState.Uploading(progress, reqId)
                }
            )

            when (result) {
                is ApiResult.Success -> {
                    _uploadState.value = UploadUiState.Success(result.data, result.requestId)
                    diagnosticsRepository.recordEvent(
                        category = DiagCategory.VPS_UPLOAD,
                        severity = DiagSeverity.INFO,
                        operation = "vps.video_upload",
                        requestId = result.requestId,
                        cause = "Uploaded video (${result.data}) to VPS library",
                        retryOutcome = RetryOutcome.NONE
                    )
                    refreshVpsVideoLibrary()
                }
                is ApiResult.Failure -> {
                    _uploadState.value = UploadUiState.Error(
                        message = result.sanitizedMessage,
                        errorCode = result.errorCode,
                        requestId = result.requestId
                    )
                    diagnosticsRepository.recordEvent(
                        category = DiagCategory.VPS_UPLOAD,
                        severity = DiagSeverity.ERROR,
                        operation = "vps.video_upload",
                        requestId = result.requestId,
                        errorCode = result.errorCode,
                        cause = result.sanitizedMessage,
                        retryOutcome = if (result.retryable) RetryOutcome.RETRY_SCHEDULED else RetryOutcome.NOT_RETRYABLE
                    )
                }
            }
        }
    }

    fun cancelActiveUpload() {
        uploadJob?.cancel()
        uploadJob = null
        _uploadState.value = UploadUiState.Idle
    }

    fun resetUploadState() {
        _uploadState.value = UploadUiState.Idle
    }

    // --- Merged Redacted Diagnostics Export ---

    suspend fun buildMergedDiagnosticsReport(callId: String? = _callControlState.value.callId): String {
        return diagnosticsRepository.buildMergedRedactedTimeline(callId).second
    }

    // --- Signaling & WebRTC Event Wiring ---

    private fun observeSignalingEvents() {
        viewModelScope.launch {
            signalingClient.events.collect { event ->
                when (event) {
                    is SignalingEvent.PairCompleted -> {
                        _generatedPairCode.value = null
                        _partnerPresence.value = event.partner
                        preferencesManager.updatePartnerMetadata(event.partner.displayName, event.partner.platform)
                        _pairingFeedback.value = "Paired with ${event.partner.displayName}!"
                    }

                    is SignalingEvent.PresenceState -> {
                        event.partner?.let { p ->
                            _partnerPresence.value = p
                            preferencesManager.updatePartnerMetadata(p.displayName, p.platform)
                        }
                        _rejoinableCallIdOnHome.value = event.activeCallId
                    }

                    is SignalingEvent.CallRinging -> {
                        activeIceServers = event.iceServers
                        _callControlState.update { it.copy(callId = event.callId) }
                        diagnosticsRepository.startOrUpdateCallSession(
                            callId = event.callId,
                            partnerLabel = _partnerPresence.value?.displayName ?: "Partner"
                        )
                    }

                    is SignalingEvent.CallIncoming -> {
                        if (_callControlState.value.phase == CallPhase.IDLE) {
                            activeIceServers = event.iceServers
                            diagnosticsRepository.setActiveCallId(event.callId)
                            _callControlState.update {
                                it.copy(
                                    phase = CallPhase.INCOMING_RINGING,
                                    callId = event.callId,
                                    incomingCallerName = event.callerName,
                                    incomingCallerPlatform = event.callerPlatform,
                                    endedByUser = false
                                )
                            }
                        }
                    }

                    is SignalingEvent.CallAccepted -> {
                        _callControlState.update {
                            it.copy(phase = CallPhase.ACTIVE, callId = event.callId, statusBanner = null)
                        }
                        webRtcCallEngine.preparePeerConnection(activeIceServers)
                        webRtcCallEngine.createAndSendOffer(iceRestart = false)
                        startCallDurationClock()
                    }

                    is SignalingEvent.CallDeclined -> {
                        val cid = event.callId ?: _callControlState.value.callId
                        if (cid != null) {
                            diagnosticsRepository.finishCallSession(cid, "Partner declined")
                        }
                        cleanupActiveCallEngines()
                        _callControlState.value = CallControlUiState()
                    }

                    is SignalingEvent.WebRtcOffer -> {
                        if (_callControlState.value.phase == CallPhase.CONNECTING ||
                            _callControlState.value.phase == CallPhase.RECONNECTING
                        ) {
                            _callControlState.update { it.copy(phase = CallPhase.ACTIVE, statusBanner = null) }
                        }
                        webRtcCallEngine.onRemoteOfferReceived(event.sdp)
                    }

                    is SignalingEvent.WebRtcAnswer -> {
                        if (_callControlState.value.phase != CallPhase.ACTIVE) {
                            _callControlState.update { it.copy(phase = CallPhase.ACTIVE, statusBanner = null) }
                        }
                        webRtcCallEngine.onRemoteAnswerReceived(event.sdp)
                    }

                    is SignalingEvent.WebRtcIce -> {
                        webRtcCallEngine.onRemoteIceCandidateReceived(
                            event.sdpMid,
                            event.sdpMLineIndex,
                            event.candidate
                        )
                    }

                    is SignalingEvent.ShareStateUpdated -> {
                        applyAuthoritativeShareSnapshot(event.sharerRole, event.sharedMedia)
                    }

                    is SignalingEvent.ShareDenied -> {
                        _callControlState.update { it.copy(statusBanner = event.message) }
                        clearBannerLater()
                    }

                    is SignalingEvent.PlaybackSync -> {
                        syncedVpsPlayerController.applyRemotePlaybackSync(
                            positionMs = event.positionMs,
                            isPlaying = event.isPlaying,
                            serverSentAtMs = event.serverSentAtMs,
                            serverClockOffsetMs = signalingClient.serverClockOffsetMs
                        )
                    }

                    is SignalingEvent.SocketDisconnected -> {
                        val state = _callControlState.value
                        if (state.isInCallScreenVisible && !state.endedByUser) {
                            _callControlState.update {
                                it.copy(
                                    phase = CallPhase.RECONNECTING,
                                    statusBanner = "Connection dropped — rejoining call & preserving mute states…"
                                )
                            }
                        }
                    }

                    is SignalingEvent.SocketReconnected -> {
                        val state = _callControlState.value
                        if (!state.endedByUser && state.callId != null && state.isInCallScreenVisible) {
                            signalingClient.sendJson("call:rejoin") {
                                put("callId", state.callId)
                            }
                        }
                    }

                    is SignalingEvent.CallRejoinedState -> {
                        val state = _callControlState.value
                        if (!state.endedByUser) {
                            activeIceServers = event.iceServers
                            diagnosticsRepository.startOrUpdateCallSession(
                                callId = event.callId,
                                partnerLabel = _partnerPresence.value?.displayName ?: "Partner",
                                incrementRejoin = true
                            )
                            diagnosticsRepository.recordEvent(
                                category = DiagCategory.CONNECTION,
                                severity = DiagSeverity.RECOVERY,
                                operation = "call.rejoined_and_resynced",
                                callId = event.callId,
                                cause = "Rejoined active call preserving micMuted=${state.isMicMuted}, camOff=${state.isCameraOff}",
                                retryOutcome = RetryOutcome.RETRY_SUCCEEDED
                            )
                            // Preserve exact mic and camera mute states when rejoining!
                            webRtcCallEngine.startLocalMedia(
                                hasCameraPermission = hasCameraPermCached,
                                hasMicPermission = hasMicPermCached,
                                isMicMuted = state.isMicMuted,
                                isCameraOff = state.isCameraOff,
                                useFrontCamera = state.isFrontCamera
                            )
                            webRtcCallEngine.preparePeerConnection(activeIceServers)
                            applyAuthoritativeShareSnapshot(event.sharerRole, event.sharedMedia)
                            _callControlState.update {
                                it.copy(phase = CallPhase.ACTIVE, statusBanner = null)
                            }
                        }
                    }

                    is SignalingEvent.CallPartnerRejoined -> {
                        if (event.shouldCreateIceRestartOffer && !_callControlState.value.endedByUser) {
                            _callControlState.update { it.copy(statusBanner = null) }
                            webRtcCallEngine.createAndSendOffer(iceRestart = true)
                        }
                    }

                    is SignalingEvent.CallPartnerReconnecting -> {
                        _callControlState.update {
                            it.copy(statusBanner = "Partner connection weak — waiting for rejoin…")
                        }
                    }

                    is SignalingEvent.CallEnded -> {
                        val cid = event.callId ?: _callControlState.value.callId
                        if (cid != null) {
                            diagnosticsRepository.finishCallSession(cid, "Ended by partner")
                        }
                        cleanupActiveCallEngines()
                        _callControlState.value = CallControlUiState()
                    }

                    is SignalingEvent.LibraryUpdated -> {
                        refreshVpsVideoLibrary()
                    }
                }
            }
        }
    }

    private fun applyAuthoritativeShareSnapshot(
        sharerRole: String?,
        media: RemoteSharedMediaSnapshot?
    ) {
        val myRole = pairingConfig.value.role
        if (media == null) {
            if (_callControlState.value.shareMode is ShareMode.LocalScreenShare) {
                webRtcCallEngine.stopEntirePhoneScreenShare()
            }
            syncedVpsPlayerController.stopSharedVideo()
            _callControlState.update { it.copy(shareMode = ShareMode.None, controlsVisible = true) }
            return
        }

        when (media.mode) {
            "SCREEN" -> {
                syncedVpsPlayerController.stopSharedVideo()
                val nextMode = if (sharerRole == myRole) {
                    ShareMode.LocalScreenShare(hasInternalAudio = media.hasScreenAudio)
                } else {
                    ShareMode.RemoteScreenShare
                }
                _callControlState.update { it.copy(shareMode = nextMode) }
                resetControlsAutoHideTimer()
            }
            "VPS_VIDEO" -> {
                val vidId = media.videoId ?: return
                val title = media.videoTitle ?: "Shared Movie"
                _callControlState.update {
                    it.copy(
                        shareMode = ShareMode.SharedVpsVideo(
                            videoId = vidId,
                            videoTitle = title,
                            isPlaying = media.isPlaying,
                            positionMs = media.positionMs
                        )
                    )
                }
                val cfg = pairingConfig.value
                syncedVpsPlayerController.loadAndSyncVideo(
                    baseUrl = cfg.vpsBaseUrl,
                    pairToken = cfg.pairToken,
                    activeCallId = _callControlState.value.callId,
                    videoId = vidId,
                    videoTitle = title,
                    startPositionMs = media.positionMs,
                    shouldPlay = media.isPlaying
                )
                resetControlsAutoHideTimer()
            }
        }
    }

    private fun bindWebRtcListener() {
        webRtcCallEngine.listener = object : WebRtcCallEngine.Listener {
            override fun onLocalSdpReady(type: String, sdp: String) {
                val wireType = if (type == "offer") "webrtc:offer" else "webrtc:answer"
                signalingClient.sendJson(wireType) {
                    _callControlState.value.callId?.let { put("callId", it) }
                    put("sdp", sdp)
                }
            }

            override fun onLocalIceCandidate(sdpMid: String?, sdpMLineIndex: Int, candidate: String) {
                signalingClient.sendJson("webrtc:ice") {
                    _callControlState.value.callId?.let { put("callId", it) }
                    put(
                        "candidate",
                        org.json.JSONObject()
                            .put("sdpMid", sdpMid ?: "")
                            .put("sdpMLineIndex", sdpMLineIndex)
                            .put("candidate", candidate)
                    )
                }
            }

            override fun onIceConnectionDisconnected() {
                val state = _callControlState.value
                if (!state.endedByUser && state.isInCallScreenVisible) {
                    diagnosticsRepository.recordEventAsync(
                        category = DiagCategory.CONNECTION,
                        severity = DiagSeverity.WARN,
                        operation = "webrtc.ice_disconnected",
                        callId = state.callId,
                        errorCode = "ICE_DISCONNECTED",
                        cause = "WebRTC media transport interrupted; attempting ICE restart",
                        retryOutcome = RetryOutcome.RETRY_SCHEDULED
                    )
                    _callControlState.update {
                        it.copy(
                            phase = CallPhase.RECONNECTING,
                            statusBanner = "Network hiccup — reconnecting audio & video…"
                        )
                    }
                    if (signalingClient.isConnected.value && state.callId != null) {
                        signalingClient.sendJson("call:rejoin") {
                            put("callId", state.callId)
                        }
                    }
                }
            }

            override fun onIceConnectionConnected() {
                _callControlState.update { state ->
                    if (state.isInCallScreenVisible) {
                        state.copy(phase = CallPhase.ACTIVE, statusBanner = null)
                    } else {
                        state
                    }
                }
            }

            override fun onTelemetryUpdated(
                route: ConnectionRoute,
                rttMs: Int?,
                packetLossPct: Float?,
                outboundVideoKbps: Int?,
                qualityTier: QualityTier,
                isWeakNetwork: Boolean
            ) {
                _callTelemetryState.update {
                    it.copy(
                        routeType = route,
                        rttMs = rttMs,
                        packetLossPct = packetLossPct,
                        outboundVideoKbps = outboundVideoKbps,
                        qualityTier = qualityTier,
                        isWeakNetworkActive = isWeakNetwork
                    )
                }
                val cid = _callControlState.value.callId
                if (cid != null) {
                    viewModelScope.launch {
                        diagnosticsRepository.updateCallTelemetrySummary(
                            callId = cid,
                            routeType = route,
                            rttMs = rttMs,
                            packetLossPct = packetLossPct,
                            qualityTier = qualityTier.name
                        )
                    }
                }
            }

            override fun onScreenProjectionStoppedBySystem() {
                diagnosticsRepository.recordEventAsync(
                    category = DiagCategory.SCREEN_CAPTURE,
                    severity = DiagSeverity.INFO,
                    operation = "screen_share.stopped_by_system",
                    callId = _callControlState.value.callId,
                    cause = "Screen projection stopped from Android system status bar or lock screen; returning to call"
                )
                stopActiveSharing()
            }
        }
    }

    private fun bindPlayerSyncCommands() {
        syncedVpsPlayerController.onLocalSyncCommand = { action, posMs, isPlaying ->
            if (_callControlState.value.shareMode is ShareMode.SharedVpsVideo) {
                signalingClient.sendJson("sync:playback") {
                    _callControlState.value.callId?.let { put("callId", it) }
                    put("action", action)
                    put("positionMs", posMs)
                    put("isPlaying", isPlaying)
                }
            }
        }
    }

    private fun startCallDurationClock() {
        callTimerJob?.cancel()
        _callTelemetryState.update { it.copy(callDurationSec = 0L) }
        callTimerJob = viewModelScope.launch {
            while (isActive && _callControlState.value.isInCallScreenVisible) {
                delay(1_000L)
                _callTelemetryState.update { it.copy(callDurationSec = it.callDurationSec + 1L) }
                syncedVpsPlayerController.refreshProgressSnapshot()
            }
        }
    }

    private fun clearBannerLater() {
        viewModelScope.launch {
            delay(4_000L)
            _callControlState.update { state ->
                if (state.phase == CallPhase.ACTIVE) state.copy(statusBanner = null) else state
            }
        }
    }

    private fun cleanupActiveCallEngines() {
        callTimerJob?.cancel()
        autoHideControlsJob?.cancel()
        syncedVpsPlayerController.stopSharedVideo()
        webRtcCallEngine.releaseCallResources()
        CallForegroundService.stop(appContext)
        _callTelemetryState.value = CallTelemetryUiState()
    }

    override fun onCleared() {
        super.onCleared()
        diagnosticsRepository.markCleanAppShutdown()
    }

    class Factory(private val container: AppContainer) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return WatchTogetherViewModel(
                appContext = container.appContext,
                preferencesManager = container.preferencesManager,
                vpsHttpClient = container.vpsHttpClient,
                diagnosticsRepository = container.diagnosticsRepository,
                signalingClient = container.signalingClient,
                webRtcCallEngine = container.webRtcCallEngine,
                syncedVpsPlayerController = container.syncedVpsPlayerController,
                tlsPolicyController = container.tlsPolicyController
            ) as T
        }
    }
}
