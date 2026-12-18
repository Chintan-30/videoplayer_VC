package com.example.rtc

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.view.WindowManager
import com.example.data.repository.DiagnosticsRepository
import com.example.diagnostics.DiagnosticsSanitizer
import com.example.model.AudioOutputRoute
import com.example.model.ConnectionRoute
import com.example.model.DiagCategory
import com.example.model.DiagSeverity
import com.example.model.IceServerConfig
import com.example.model.NetworkStatsSnapshot
import com.example.model.QualityTier
import com.example.model.RetryOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpSender
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule

/**
 * Native WebRTC Call & Entire-Screen-Share Engine:
 * - Persistent EglBase & stable VideoTrack StateFlows prevent video blinking on tile swaps.
 * - Independent voice audio track vs screen media audio track so Call Voice and Media Volume
 *   remain 100% independent.
 * - Voice-first weak-network quality ladder (720p -> 360p -> 180p -> Audio-priority) via getStats().
 */
class WebRtcCallEngine(
    private val appContext: Context,
    private val diagnosticsRepository: DiagnosticsRepository,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
) {
    val eglBase: EglBase by lazy { EglBase.create() }

    private var peerConnectionFactory: PeerConnectionFactory? = null
    private var peerConnection: PeerConnection? = null

    private var cameraCapturer: CameraVideoCapturer? = null
    private var cameraSurfaceHelper: SurfaceTextureHelper? = null
    private var cameraVideoSource: VideoSource? = null
    private var localCameraVideoTrack: VideoTrack? = null
    private var cameraRtpSender: RtpSender? = null

    private var voiceAudioSource: AudioSource? = null
    private var localVoiceAudioTrack: AudioTrack? = null

    private var screenCapturer: VideoCapturer? = null
    private var screenSurfaceHelper: SurfaceTextureHelper? = null
    private var screenVideoSource: VideoSource? = null
    private var localScreenVideoTrack: VideoTrack? = null
    private var screenRtpSender: RtpSender? = null
    private var activeMediaProjection: MediaProjection? = null

    private var remoteVoiceTrack: AudioTrack? = null
    private var remoteScreenAudioTrack: AudioTrack? = null

    private var screenAudioDataChannel: DataChannel? = null
    private val screenAudioBridge = ScreenAudioBridge(diagnosticsRepository, scope)

    private val _localCameraTrackFlow = MutableStateFlow<VideoTrack?>(null)
    val localCameraTrackFlow: StateFlow<VideoTrack?> = _localCameraTrackFlow.asStateFlow()

    private val _remoteCameraTrackFlow = MutableStateFlow<VideoTrack?>(null)
    val remoteCameraTrackFlow: StateFlow<VideoTrack?> = _remoteCameraTrackFlow.asStateFlow()

    private val _localScreenTrackFlow = MutableStateFlow<VideoTrack?>(null)
    val localScreenTrackFlow: StateFlow<VideoTrack?> = _localScreenTrackFlow.asStateFlow()

    private val _remoteScreenTrackFlow = MutableStateFlow<VideoTrack?>(null)
    val remoteScreenTrackFlow: StateFlow<VideoTrack?> = _remoteScreenTrackFlow.asStateFlow()

    @Volatile
    private var currentVoiceGain: Float = 1.0f

    @Volatile
    private var currentMediaGain: Float = 1.0f

    @Volatile
    private var currentQualityTier: QualityTier = QualityTier.HD_720P

    private var statsMonitorJob: Job? = null
    private var consecutiveWeakSamples = 0
    private var consecutiveStrongSamples = 0
    private var prevPacketsLost = 0L
    private var prevPacketsReceived = 0L

    interface Listener {
        fun onLocalSdpReady(type: String, sdp: String)
        fun onLocalIceCandidate(sdpMid: String?, sdpMLineIndex: Int, candidate: String)
        fun onIceConnectionDisconnected()
        fun onIceConnectionConnected()
        fun onTelemetryUpdated(
            route: ConnectionRoute,
            rttMs: Int?,
            packetLossPct: Float?,
            outboundVideoKbps: Int?,
            qualityTier: QualityTier,
            isWeakNetwork: Boolean
        )
        fun onScreenProjectionStoppedBySystem()
    }

    var listener: Listener? = null

    private fun ensureFactory(): PeerConnectionFactory {
        peerConnectionFactory?.let { return it }

        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(appContext)
                .setEnableInternalTracer(false)
                .createInitializationOptions()
        )

        val audioDeviceModule = JavaAudioDeviceModule.builder(appContext)
            .setUseHardwareAcousticEchoCanceler(true)
            .setUseHardwareNoiseSuppressor(true)
            .setAudioRecordErrorCallback(object : JavaAudioDeviceModule.AudioRecordErrorCallback {
                override fun onWebRtcAudioRecordInitError(errorMessage: String?) {
                    diagnosticsRepository.recordEventAsync(
                        category = DiagCategory.CAMERA_MIC,
                        severity = DiagSeverity.ERROR,
                        operation = "webrtc.mic_init",
                        errorCode = "AUDIO_RECORD_INIT_ERROR",
                        cause = errorMessage.orEmpty(),
                        retryOutcome = RetryOutcome.NOT_RETRYABLE
                    )
                }

                override fun onWebRtcAudioRecordStartError(
                    errorCode: JavaAudioDeviceModule.AudioRecordStartErrorCode?,
                    errorMessage: String?
                ) {
                    diagnosticsRepository.recordEventAsync(
                        category = DiagCategory.CAMERA_MIC,
                        severity = DiagSeverity.ERROR,
                        operation = "webrtc.mic_start",
                        errorCode = errorCode?.name ?: "AUDIO_RECORD_START_ERROR",
                        cause = errorMessage.orEmpty(),
                        retryOutcome = RetryOutcome.NOT_RETRYABLE
                    )
                }

                override fun onWebRtcAudioRecordError(errorMessage: String?) {
                    diagnosticsRepository.recordEventAsync(
                        category = DiagCategory.CAMERA_MIC,
                        severity = DiagSeverity.ERROR,
                        operation = "webrtc.mic_runtime",
                        errorCode = "AUDIO_RECORD_RUNTIME_ERROR",
                        cause = errorMessage.orEmpty(),
                        retryOutcome = RetryOutcome.RECOVERED
                    )
                }
            })
            .createAudioDeviceModule()

        val encoderFactory = DefaultVideoEncoderFactory(eglBase.eglBaseContext, true, true)
        val decoderFactory = DefaultVideoDecoderFactory(eglBase.eglBaseContext)

        val factory = PeerConnectionFactory.builder()
            .setAudioDeviceModule(audioDeviceModule)
            .setVideoEncoderFactory(encoderFactory)
            .setVideoDecoderFactory(decoderFactory)
            .createPeerConnectionFactory()

        audioDeviceModule.release()
        peerConnectionFactory = factory
        return factory
    }

    fun startLocalMedia(
        hasCameraPermission: Boolean,
        hasMicPermission: Boolean,
        isMicMuted: Boolean,
        isCameraOff: Boolean,
        useFrontCamera: Boolean
    ) {
        val factory = ensureFactory()
        configureCallAudioRouting(AudioOutputRoute.SPEAKER)

        if (hasMicPermission && localVoiceAudioTrack == null) {
            try {
                val audioConstraints = MediaConstraints().apply {
                    mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
                    mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
                    mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
                }
                val src = factory.createAudioSource(audioConstraints)
                val track = factory.createAudioTrack("voice_audio_track", src)
                track.setEnabled(!isMicMuted)
                voiceAudioSource = src
                localVoiceAudioTrack = track
            } catch (micErr: Exception) {
                diagnosticsRepository.recordEventAsync(
                    category = DiagCategory.CAMERA_MIC,
                    severity = DiagSeverity.ERROR,
                    operation = "camera_mic.create_audio_track",
                    errorCode = "MIC_TRACK_INIT_FAILED",
                    cause = DiagnosticsSanitizer.sanitizeThrowable(micErr),
                    retryOutcome = RetryOutcome.NOT_RETRYABLE
                )
            }
        } else {
            localVoiceAudioTrack?.setEnabled(!isMicMuted)
        }

        if (hasCameraPermission && localCameraVideoTrack == null) {
            try {
                val capturer = createCameraCapturer(useFrontCamera)
                if (capturer != null) {
                    val helper = SurfaceTextureHelper.create("CameraCaptureThread", eglBase.eglBaseContext)
                    val videoSource = factory.createVideoSource(capturer.isScreencast)
                    capturer.initialize(helper, appContext, videoSource.capturerObserver)
                    capturer.startCapture(1280, 720, 24)

                    val track = factory.createVideoTrack("camera_video_track", videoSource)
                    track.setEnabled(!isCameraOff)

                    cameraCapturer = capturer
                    cameraSurfaceHelper = helper
                    cameraVideoSource = videoSource
                    localCameraVideoTrack = track
                    _localCameraTrackFlow.value = track
                } else {
                    diagnosticsRepository.recordEventAsync(
                        category = DiagCategory.CAMERA_MIC,
                        severity = DiagSeverity.WARN,
                        operation = "camera_mic.enumerate_camera",
                        errorCode = "NO_CAMERA_DEVICE_FOUND",
                        cause = "No hardware camera found; continuing call with audio",
                        retryOutcome = RetryOutcome.RECOVERED
                    )
                }
            } catch (camErr: Exception) {
                diagnosticsRepository.recordEventAsync(
                    category = DiagCategory.CAMERA_MIC,
                    severity = DiagSeverity.ERROR,
                    operation = "camera_mic.start_camera",
                    errorCode = "CAMERA_START_FAILED",
                    cause = DiagnosticsSanitizer.sanitizeThrowable(camErr),
                    retryOutcome = RetryOutcome.RECOVERED
                )
            }
        } else {
            localCameraVideoTrack?.setEnabled(!isCameraOff)
        }
    }

    fun preparePeerConnection(iceServers: List<IceServerConfig>) {
        closePeerConnectionOnly()
        val factory = ensureFactory()

        val rtcIceServers = if (iceServers.isEmpty()) {
            listOf(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer())
        } else {
            iceServers.map { cfg ->
                val builder = PeerConnection.IceServer.builder(cfg.urls)
                if (!cfg.username.isNullOrBlank()) builder.setUsername(cfg.username)
                if (!cfg.credential.isNullOrBlank()) builder.setPassword(cfg.credential)
                builder.createIceServer()
            }
        }

        val rtcConfig = PeerConnection.RTCConfiguration(rtcIceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }

        var remoteVideoCount = 0
        var remoteAudioCount = 0

        val pc = factory.createPeerConnection(
            rtcConfig,
            object : PeerConnection.Observer {
                override fun onSignalingChange(state: PeerConnection.SignalingState?) {}

                override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState?) {
                    when (newState) {
                        PeerConnection.IceConnectionState.CONNECTED,
                        PeerConnection.IceConnectionState.COMPLETED -> {
                            listener?.onIceConnectionConnected()
                        }
                        PeerConnection.IceConnectionState.DISCONNECTED,
                        PeerConnection.IceConnectionState.FAILED -> {
                            listener?.onIceConnectionDisconnected()
                        }
                        else -> Unit
                    }
                }

                override fun onIceConnectionReceivingChange(receiving: Boolean) {}
                override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {}

                override fun onIceCandidate(candidate: IceCandidate?) {
                    if (candidate != null) {
                        listener?.onLocalIceCandidate(
                            candidate.sdpMid,
                            candidate.sdpMLineIndex,
                            candidate.sdp
                        )
                    }
                }

                override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
                override fun onAddStream(stream: MediaStream?) {}
                override fun onRemoveStream(stream: MediaStream?) {}

                override fun onDataChannel(dc: DataChannel?) {
                    if (dc?.label() == SCREEN_AUDIO_DC_LABEL) {
                        attachScreenAudioDataChannel(dc)
                    }
                }

                override fun onRenegotiationNeeded() {}

                override fun onAddTrack(receiver: RtpReceiver?, mediaStreams: Array<out MediaStream>?) {
                    val track = receiver?.track() ?: return
                    val streamIds = mediaStreams?.map { it.id }.orEmpty()
                    val isTaggedScreen = streamIds.any { it.contains("screen", ignoreCase = true) } ||
                        track.id().contains("screen", ignoreCase = true)

                    when (track.kind()) {
                        MediaStreamTrack.VIDEO_TRACK_KIND -> {
                            remoteVideoCount += 1
                            val videoTrack = track as VideoTrack
                            if (isTaggedScreen || remoteVideoCount > 1) {
                                _remoteScreenTrackFlow.value = videoTrack
                            } else {
                                _remoteCameraTrackFlow.value = videoTrack
                            }
                        }
                        MediaStreamTrack.AUDIO_TRACK_KIND -> {
                            remoteAudioCount += 1
                            val audioTrack = track as AudioTrack
                            if (isTaggedScreen || remoteAudioCount > 1) {
                                remoteScreenAudioTrack = audioTrack
                                audioTrack.setVolume(currentMediaGain.toDouble())
                            } else {
                                remoteVoiceTrack = audioTrack
                                audioTrack.setVolume(currentVoiceGain.toDouble())
                            }
                        }
                    }
                }
            }
        )

        if (pc == null) {
            diagnosticsRepository.recordEventAsync(
                category = DiagCategory.CONNECTION,
                severity = DiagSeverity.ERROR,
                operation = "webrtc.create_peer_connection",
                errorCode = "PEER_CONNECTION_NULL",
                cause = "Failed initializing native RTCPeerConnection",
                retryOutcome = RetryOutcome.RETRY_SCHEDULED
            )
            return
        }

        localVoiceAudioTrack?.let { voice ->
            pc.addTrack(voice, listOf("voice_stream"))
        }
        localCameraVideoTrack?.let { cam ->
            cameraRtpSender = pc.addTrack(cam, listOf("camera_stream"))
        }
        localScreenVideoTrack?.let { scr ->
            screenRtpSender = pc.addTrack(scr, listOf("screen_stream"))
        }

        val dcInit = DataChannel.Init().apply {
            ordered = false
            maxRetransmits = 0
        }
        val dc = pc.createDataChannel(SCREEN_AUDIO_DC_LABEL, dcInit)
        attachScreenAudioDataChannel(dc)

        peerConnection = pc
        startStatsMonitorLoop(pc)
    }

    private fun attachScreenAudioDataChannel(dc: DataChannel?) {
        if (dc == null) return
        screenAudioDataChannel = dc
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) {}
            override fun onStateChange() {}
            override fun onMessage(buffer: DataChannel.Buffer) {
                screenAudioBridge.onIncomingAudioChunk(buffer)
            }
        })
    }

    fun createAndSendOffer(iceRestart: Boolean = false) {
        val pc = peerConnection ?: return
        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "true"))
            if (iceRestart) {
                mandatory.add(MediaConstraints.KeyValuePair("IceRestart", "true"))
            }
        }
        pc.createOffer(
            object : SimpleSdpObserver("createOffer") {
                override fun onCreateSuccess(desc: SessionDescription?) {
                    if (desc == null) return
                    pc.setLocalDescription(SimpleSdpObserver("setLocalOffer"), desc)
                    listener?.onLocalSdpReady("offer", desc.description)
                }
            },
            constraints
        )
    }

    fun onRemoteOfferReceived(sdp: String) {
        val pc = peerConnection ?: return
        val remoteDesc = SessionDescription(SessionDescription.Type.OFFER, sdp)
        pc.setRemoteDescription(
            object : SimpleSdpObserver("setRemoteOffer") {
                override fun onSetSuccess() {
                    pc.createAnswer(
                        object : SimpleSdpObserver("createAnswer") {
                            override fun onCreateSuccess(answerDesc: SessionDescription?) {
                                if (answerDesc == null) return
                                pc.setLocalDescription(SimpleSdpObserver("setLocalAnswer"), answerDesc)
                                listener?.onLocalSdpReady("answer", answerDesc.description)
                            }
                        },
                        MediaConstraints()
                    )
                }
            },
            remoteDesc
        )
    }

    fun onRemoteAnswerReceived(sdp: String) {
        val pc = peerConnection ?: return
        pc.setRemoteDescription(
            SimpleSdpObserver("setRemoteAnswer"),
            SessionDescription(SessionDescription.Type.ANSWER, sdp)
        )
    }

    fun onRemoteIceCandidateReceived(sdpMid: String?, sdpMLineIndex: Int, candidate: String) {
        val pc = peerConnection ?: return
        try {
            pc.addIceCandidate(IceCandidate(sdpMid, sdpMLineIndex, candidate))
        } catch (iceErr: Exception) {
            diagnosticsRepository.recordEventAsync(
                category = DiagCategory.CONNECTION,
                severity = DiagSeverity.WARN,
                operation = "webrtc.add_ice_candidate",
                errorCode = "ADD_ICE_CANDIDATE_FAILED",
                cause = DiagnosticsSanitizer.sanitizeThrowable(iceErr),
                retryOutcome = RetryOutcome.RECOVERED
            )
        }
    }

    /**
     * Starts entire phone screen sharing using MediaProjection + optional Android 10+
     * internal media audio capture while keeping both cameras and microphones active.
     */
    fun startEntirePhoneScreenShare(
        resultCode: Int,
        permissionData: Intent
    ): Result<Boolean> {
        stopScreenShareInternal(notifyCallback = false)
        val factory = ensureFactory()

        return try {
            val callback = object : MediaProjection.Callback() {
                override fun onStop() {
                    stopScreenShareInternal(notifyCallback = false)
                    listener?.onScreenProjectionStoppedBySystem()
                }
            }

            val capturer = ScreenCapturerAndroid(permissionData, callback)
            val helper = SurfaceTextureHelper.create("ScreenCaptureThread", eglBase.eglBaseContext)
            val videoSource = factory.createVideoSource(true)
            capturer.initialize(helper, appContext, videoSource.capturerObserver)

            val (captureW, captureH) = computeSafeScreenCaptureDimensions()
            capturer.startCapture(captureW, captureH, 20)

            val screenTrack = factory.createVideoTrack("screen_video_track", videoSource)
            screenTrack.setEnabled(true)

            screenCapturer = capturer
            screenSurfaceHelper = helper
            screenVideoSource = videoSource
            localScreenVideoTrack = screenTrack
            _localScreenTrackFlow.value = screenTrack

            peerConnection?.let { pc ->
                screenRtpSender = pc.addTrack(screenTrack, listOf("screen_stream"))
            }

            // Attempt Android 10+ internal media audio capture via ScreenCapturerAndroid's MediaProjection
            var hasInternalAudio = false
            val sendPcmCallback: (java.nio.ByteBuffer) -> Unit = { pcmByteBuffer ->
                val dc = screenAudioDataChannel
                if (dc != null && dc.state() == DataChannel.State.OPEN && dc.bufferedAmount() < 65_536L) {
                    dc.send(DataChannel.Buffer(pcmByteBuffer, true))
                }
            }
            val immediateProjection = capturer.mediaProjection
            if (immediateProjection != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                activeMediaProjection = immediateProjection
                hasInternalAudio = screenAudioBridge.startCapturingInternalAudio(immediateProjection, sendPcmCallback)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                // ScreenCapturerAndroid initializes mediaProjection on SurfaceTextureHelper's thread
                scope.launch {
                    var resolved: MediaProjection? = null
                    repeat(12) {
                        if (resolved == null && screenCapturer === capturer) {
                            delay(45L)
                            resolved = capturer.mediaProjection
                        }
                    }
                    val proj = resolved
                    if (proj != null && screenCapturer === capturer) {
                        activeMediaProjection = proj
                        screenAudioBridge.startCapturingInternalAudio(proj, sendPcmCallback)
                    }
                }
                hasInternalAudio = true
            }

            createAndSendOffer(iceRestart = false)
            Result.success(hasInternalAudio)
        } catch (ex: Exception) {
            diagnosticsRepository.recordEventAsync(
                category = DiagCategory.SCREEN_CAPTURE,
                severity = DiagSeverity.ERROR,
                operation = "screen_share.start_capturer",
                errorCode = "SCREEN_CAPTURER_START_FAILED",
                cause = DiagnosticsSanitizer.sanitizeThrowable(ex),
                retryOutcome = RetryOutcome.NOT_RETRYABLE
            )
            stopScreenShareInternal(notifyCallback = false)
            Result.failure(ex)
        }
    }

    fun stopEntirePhoneScreenShare() {
        stopScreenShareInternal(notifyCallback = true)
    }

    private fun stopScreenShareInternal(notifyCallback: Boolean) {
        screenAudioBridge.stopCapturing()
        _localScreenTrackFlow.value = null

        val sender = screenRtpSender
        screenRtpSender = null
        if (sender != null) {
            try {
                peerConnection?.removeTrack(sender)
            } catch (_: Exception) {
            }
        }

        val capturer = screenCapturer
        screenCapturer = null
        if (capturer != null) {
            try {
                capturer.stopCapture()
            } catch (_: Exception) {
            }
            try {
                capturer.dispose()
            } catch (_: Exception) {
            }
        }

        localScreenVideoTrack?.let {
            try {
                it.dispose()
            } catch (_: Exception) {
            }
        }
        localScreenVideoTrack = null

        screenVideoSource?.let {
            try {
                it.dispose()
            } catch (_: Exception) {
            }
        }
        screenVideoSource = null

        screenSurfaceHelper?.let {
            try {
                it.dispose()
            } catch (_: Exception) {
            }
        }
        screenSurfaceHelper = null
        activeMediaProjection = null

        if (notifyCallback && peerConnection != null) {
            createAndSendOffer(iceRestart = false)
        }
    }

    fun setMicMuted(muted: Boolean) {
        localVoiceAudioTrack?.setEnabled(!muted)
    }

    fun setCameraOff(cameraOff: Boolean) {
        localCameraVideoTrack?.setEnabled(!cameraOff)
    }

    fun flipCamera(onFlipped: (Boolean) -> Unit) {
        val cap = cameraCapturer ?: return
        cap.switchCamera(object : CameraVideoCapturer.CameraSwitchHandler {
            override fun onCameraSwitchDone(isFrontCamera: Boolean) {
                onFlipped(isFrontCamera)
            }

            override fun onCameraSwitchError(errorDescription: String?) {
                diagnosticsRepository.recordEventAsync(
                    category = DiagCategory.CAMERA_MIC,
                    severity = DiagSeverity.WARN,
                    operation = "camera_mic.switch_camera",
                    errorCode = "CAMERA_SWITCH_FAILED",
                    cause = errorDescription.orEmpty(),
                    retryOutcome = RetryOutcome.NOT_RETRYABLE
                )
            }
        })
    }

    /**
     * Independent local audio mixer application:
     * - [voiceGain] affects ONLY the remote partner's spoken voice track.
     * - [mediaGain] affects ONLY incoming shared screen media audio (and ExoPlayer movie volume).
     */
    fun applyIndependentAudioGains(voiceGain: Float, mediaGain: Float) {
        currentVoiceGain = voiceGain.coerceIn(0f, 1f)
        currentMediaGain = mediaGain.coerceIn(0f, 1f)

        try {
            remoteVoiceTrack?.setVolume(currentVoiceGain.toDouble())
        } catch (ex: Exception) {
            diagnosticsRepository.recordEventAsync(
                category = DiagCategory.CAMERA_MIC,
                severity = DiagSeverity.WARN,
                operation = "audio_mix.set_voice_volume",
                errorCode = "VOICE_VOLUME_ERROR",
                cause = DiagnosticsSanitizer.sanitizeThrowable(ex),
                retryOutcome = RetryOutcome.NONE
            )
        }

        try {
            remoteScreenAudioTrack?.setVolume(currentMediaGain.toDouble())
        } catch (ex: Exception) {
            diagnosticsRepository.recordEventAsync(
                category = DiagCategory.VIDEO_PLAYBACK,
                severity = DiagSeverity.WARN,
                operation = "audio_mix.set_screen_audio_volume",
                errorCode = "SCREEN_VOLUME_ERROR",
                cause = DiagnosticsSanitizer.sanitizeThrowable(ex),
                retryOutcome = RetryOutcome.NONE
            )
        }

        screenAudioBridge.setLocalMediaPlaybackGain(currentMediaGain)
    }

    fun configureCallAudioRouting(route: AudioOutputRoute) {
        try {
            val am = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            val useSpeaker = route == AudioOutputRoute.SPEAKER
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (useSpeaker) {
                    val speakerDevice = am.availableCommunicationDevices.firstOrNull {
                        it.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                    }
                    if (speakerDevice != null) {
                        am.setCommunicationDevice(speakerDevice)
                    }
                } else {
                    am.clearCommunicationDevice()
                }
            } else {
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = useSpeaker
            }
        } catch (ex: Exception) {
            diagnosticsRepository.recordEventAsync(
                category = DiagCategory.CAMERA_MIC,
                severity = DiagSeverity.WARN,
                operation = "audio_mix.route_change",
                errorCode = "AUDIO_ROUTE_CHANGE_FAILED",
                cause = DiagnosticsSanitizer.sanitizeThrowable(ex),
                retryOutcome = RetryOutcome.NONE
            )
        }
    }

    private fun startStatsMonitorLoop(pc: PeerConnection) {
        statsMonitorJob?.cancel()
        prevPacketsLost = 0L
        prevPacketsReceived = 0L
        consecutiveWeakSamples = 0
        consecutiveStrongSamples = 0
        currentQualityTier = QualityTier.HD_720P

        statsMonitorJob = scope.launch {
            var prevBytesSent = 0L
            var prevSampleTimeMs = System.currentTimeMillis()

            while (isActive && peerConnection === pc) {
                delay(2_200L)
                pc.getStats { report ->
                    var route = ConnectionRoute.UNKNOWN
                    var rttMs: Int? = null
                    var currentPacketsLost = 0L
                    var currentPacketsReceived = 0L
                    var videoBytesSent = 0L

                    val statsMap = report.statsMap
                    for (stat in statsMap.values) {
                        when (stat.type) {
                            "candidate-pair" -> {
                                val state = stat.members["state"] as? String
                                val nominated = stat.members["nominated"] as? Boolean ?: false
                                if (state == "succeeded" && nominated) {
                                    val rttSec = (stat.members["currentRoundTripTime"] as? Number)?.toDouble()
                                    if (rttSec != null) rttMs = (rttSec * 1000.0).toInt()
                                    val localId = stat.members["localCandidateId"] as? String
                                    val remoteId = stat.members["remoteCandidateId"] as? String
                                    val localType = localId?.let { statsMap[it]?.members?.get("candidateType") as? String }
                                    val remoteType = remoteId?.let { statsMap[it]?.members?.get("candidateType") as? String }
                                    route = if (localType == "relay" || remoteType == "relay") {
                                        ConnectionRoute.TURN
                                    } else {
                                        ConnectionRoute.DIRECT
                                    }
                                }
                            }
                            "inbound-rtp" -> {
                                val kind = stat.members["kind"] as? String
                                if (kind == "audio" || kind == "video") {
                                    currentPacketsLost += (stat.members["packetsLost"] as? Number)?.toLong() ?: 0L
                                    currentPacketsReceived += (stat.members["packetsReceived"] as? Number)?.toLong() ?: 0L
                                }
                            }
                            "outbound-rtp" -> {
                                val kind = stat.members["kind"] as? String
                                if (kind == "video") {
                                    videoBytesSent += (stat.members["bytesSent"] as? Number)?.toLong() ?: 0L
                                }
                            }
                        }
                    }

                    val now = System.currentTimeMillis()
                    val dtSec = ((now - prevSampleTimeMs).coerceAtLeast(500L)) / 1000.0
                    val deltaBytes = (videoBytesSent - prevBytesSent).coerceAtLeast(0L)
                    val videoKbps = if (prevBytesSent > 0L) ((deltaBytes * 8.0) / 1000.0 / dtSec).toInt() else null
                    prevBytesSent = videoBytesSent
                    prevSampleTimeMs = now

                    val deltaLost = (currentPacketsLost - prevPacketsLost).coerceAtLeast(0L)
                    val deltaRecv = (currentPacketsReceived - prevPacketsReceived).coerceAtLeast(0L)
                    val totalDelta = deltaLost + deltaRecv
                    val lossPct = if (totalDelta > 10L) {
                        ((deltaLost.toFloat() / totalDelta.toFloat()) * 100f).coerceIn(0f, 100f)
                    } else {
                        0f
                    }
                    prevPacketsLost = currentPacketsLost
                    prevPacketsReceived = currentPacketsReceived

                    adaptCameraQualityForVoicePriority(route, rttMs, lossPct, videoKbps)
                }
            }
        }
    }

    private fun adaptCameraQualityForVoicePriority(
        route: ConnectionRoute,
        rttMs: Int?,
        lossPct: Float,
        videoKbps: Int?
    ) {
        val isDegraded = (rttMs != null && rttMs > 360) || lossPct > 6.0f
        val isHealthy = (rttMs == null || rttMs < 200) && lossPct < 1.5f

        if (isDegraded) {
            consecutiveWeakSamples += 1
            consecutiveStrongSamples = 0
            if (consecutiveWeakSamples >= 2) {
                consecutiveWeakSamples = 0
                val nextTier = when (currentQualityTier) {
                    QualityTier.HD_720P -> QualityTier.SD_360P
                    QualityTier.SD_360P -> QualityTier.LOW_180P
                    QualityTier.LOW_180P -> QualityTier.AUDIO_ONLY
                    QualityTier.AUDIO_ONLY -> QualityTier.AUDIO_ONLY
                }
                if (nextTier != currentQualityTier) {
                    applyQualityTier(nextTier)
                    diagnosticsRepository.recordEventAsync(
                        category = DiagCategory.CONNECTION,
                        severity = DiagSeverity.WARN,
                        operation = "webrtc.weak_network_camera_stepdown",
                        errorCode = "WEAK_NETWORK_VOICE_PRIORITY",
                        cause = "Stepped camera down to ${nextTier.label} to keep voice conversation clear",
                        retryOutcome = RetryOutcome.RECOVERED,
                        routeType = route,
                        networkStats = NetworkStatsSnapshot(rttMs, lossPct, videoKbps, nextTier.name)
                    )
                }
            }
        } else if (isHealthy) {
            consecutiveStrongSamples += 1
            consecutiveWeakSamples = 0
            if (consecutiveStrongSamples >= 3 && currentQualityTier != QualityTier.HD_720P) {
                consecutiveStrongSamples = 0
                val prevTier = when (currentQualityTier) {
                    QualityTier.AUDIO_ONLY -> QualityTier.LOW_180P
                    QualityTier.LOW_180P -> QualityTier.SD_360P
                    QualityTier.SD_360P -> QualityTier.HD_720P
                    QualityTier.HD_720P -> QualityTier.HD_720P
                }
                applyQualityTier(prevTier)
                diagnosticsRepository.recordEventAsync(
                    category = DiagCategory.CONNECTION,
                    severity = DiagSeverity.RECOVERY,
                    operation = "webrtc.network_quality_restored",
                    cause = "Network recovered; restored camera to ${prevTier.label}",
                    retryOutcome = RetryOutcome.RECOVERED,
                    routeType = route,
                    networkStats = NetworkStatsSnapshot(rttMs, lossPct, videoKbps, prevTier.name)
                )
            }
        }

        listener?.onTelemetryUpdated(
            route = route,
            rttMs = rttMs,
            packetLossPct = lossPct,
            outboundVideoKbps = videoKbps,
            qualityTier = currentQualityTier,
            isWeakNetwork = currentQualityTier != QualityTier.HD_720P
        )
    }

    private fun applyQualityTier(tier: QualityTier) {
        currentQualityTier = tier
        val sender = cameraRtpSender ?: return
        try {
            val params = sender.parameters
            if (params.encodings.isNotEmpty()) {
                for (enc in params.encodings) {
                    enc.maxBitrateBps = tier.maxBitrateBps
                    enc.scaleResolutionDownBy = tier.scaleDownBy
                    enc.active = tier != QualityTier.AUDIO_ONLY
                }
                sender.parameters = params
            }
        } catch (ex: Exception) {
            diagnosticsRepository.recordEventAsync(
                category = DiagCategory.CONNECTION,
                severity = DiagSeverity.WARN,
                operation = "webrtc.apply_quality_tier",
                errorCode = "RTP_PARAMS_UPDATE_WARN",
                cause = DiagnosticsSanitizer.sanitizeThrowable(ex),
                retryOutcome = RetryOutcome.NONE
            )
        }
    }

    private fun computeSafeScreenCaptureDimensions(): Pair<Int, Int> {
        return try {
            val wm = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val bounds = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                wm.maximumWindowMetrics.bounds
            } else {
                android.graphics.Rect(0, 0, 1080, 1920)
            }
            val rawW = bounds.width().coerceAtLeast(360)
            val rawH = bounds.height().coerceAtLeast(640)
            val maxDim = maxOf(rawW, rawH)
            val scale = if (maxDim > 1280) 1280f / maxDim.toFloat() else 1f
            // Align dimensions to multiples of 16 for hardware H.264/VP8 encoders
            val evenW = (((rawW * scale).toInt() / 16) * 16).coerceAtLeast(320)
            val evenH = (((rawH * scale).toInt() / 16) * 16).coerceAtLeast(320)
            evenW to evenH
        } catch (dimErr: Exception) {
            diagnosticsRepository.recordEventAsync(
                category = DiagCategory.SCREEN_CAPTURE,
                severity = DiagSeverity.WARN,
                operation = "screen_share.compute_dimensions",
                errorCode = "WINDOW_METRICS_FALLBACK",
                cause = DiagnosticsSanitizer.sanitizeThrowable(dimErr),
                retryOutcome = RetryOutcome.RECOVERED
            )
            720 to 1280
        }
    }

    private fun createCameraCapturer(preferFront: Boolean): CameraVideoCapturer? {
        val enumerator = Camera2Enumerator(appContext)
        val deviceNames = enumerator.deviceNames
        val preferred = deviceNames.firstOrNull { name ->
            if (preferFront) enumerator.isFrontFacing(name) else enumerator.isBackFacing(name)
        } ?: deviceNames.firstOrNull()
        return preferred?.let { enumerator.createCapturer(it, null) }
    }

    private fun closePeerConnectionOnly() {
        statsMonitorJob?.cancel()
        statsMonitorJob = null
        _remoteCameraTrackFlow.value = null
        _remoteScreenTrackFlow.value = null
        remoteVoiceTrack = null
        remoteScreenAudioTrack = null
        cameraRtpSender = null
        screenAudioDataChannel = null
        screenAudioBridge.stopPlayback()

        peerConnection?.let {
            try {
                it.close()
                it.dispose()
            } catch (_: Exception) {
            }
        }
        peerConnection = null
    }

    fun releaseCallResources() {
        stopScreenShareInternal(notifyCallback = false)
        closePeerConnectionOnly()

        _localCameraTrackFlow.value = null
        cameraCapturer?.let {
            try {
                it.stopCapture()
            } catch (_: Exception) {
            }
            try {
                it.dispose()
            } catch (_: Exception) {
            }
        }
        cameraCapturer = null

        localCameraVideoTrack?.let { runCatching { it.dispose() } }
        localCameraVideoTrack = null
        cameraVideoSource?.let { runCatching { it.dispose() } }
        cameraVideoSource = null
        cameraSurfaceHelper?.let { runCatching { it.dispose() } }
        cameraSurfaceHelper = null

        localVoiceAudioTrack?.let { runCatching { it.dispose() } }
        localVoiceAudioTrack = null
        voiceAudioSource?.let { runCatching { it.dispose() } }
        voiceAudioSource = null

        try {
            val am = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            am?.mode = AudioManager.MODE_NORMAL
        } catch (_: Exception) {
        }
    }

    fun createScreenCapturePermissionIntent(): Intent? {
        val mpm = appContext.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        return mpm?.createScreenCaptureIntent()
    }

    private open inner class SimpleSdpObserver(private val opName: String) : SdpObserver {
        override fun onCreateSuccess(desc: SessionDescription?) {}
        override fun onSetSuccess() {}

        override fun onCreateFailure(error: String?) {
            diagnosticsRepository.recordEventAsync(
                category = DiagCategory.CONNECTION,
                severity = DiagSeverity.ERROR,
                operation = "webrtc.sdp_$opName",
                errorCode = "SDP_CREATE_FAILURE",
                cause = DiagnosticsSanitizer.redact(error),
                retryOutcome = RetryOutcome.RETRY_SCHEDULED
            )
        }

        override fun onSetFailure(error: String?) {
            diagnosticsRepository.recordEventAsync(
                category = DiagCategory.CONNECTION,
                severity = DiagSeverity.ERROR,
                operation = "webrtc.sdp_$opName",
                errorCode = "SDP_SET_FAILURE",
                cause = DiagnosticsSanitizer.redact(error),
                retryOutcome = RetryOutcome.RETRY_SCHEDULED
            )
        }
    }

    companion object {
        private const val SCREEN_AUDIO_DC_LABEL = "screen-audio-dc"
    }
}
