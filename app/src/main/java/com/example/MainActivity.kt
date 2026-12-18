package com.example

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.di.AppContainer
import com.example.model.CallPhase
import com.example.ui.screens.CallScreen
import com.example.ui.screens.DiagnosticsScreen
import com.example.ui.screens.HomeScreen
import com.example.ui.screens.InCallDiagnosticsSheet
import com.example.ui.screens.VideoLibraryScreen
import com.example.ui.sheets.InCallShareSheet
import com.example.ui.sheets.IncomingCallOverlay
import com.example.ui.sheets.IndependentAudioMixerSheet
import com.example.ui.sheets.PairingAndVpsSheet
import com.example.ui.sheets.UploadVideoSheet
import com.example.ui.theme.WatchTogetherTheme
import com.example.viewmodel.ActiveScreenRoute
import com.example.viewmodel.WatchTogetherViewModel

class MainActivity : ComponentActivity() {

    private val appContainer: AppContainer by lazy { AppContainer.getInstance(applicationContext) }

    private val viewModel: WatchTogetherViewModel by viewModels {
        WatchTogetherViewModel.Factory(appContainer)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            WatchTogetherTheme {
                WatchTogetherAppRoot(
                    activity = this,
                    viewModel = viewModel
                )
            }
        }
    }

    override fun onStop() {
        super.onStop()
        if (isFinishing) {
            appContainer.diagnosticsRepository.markCleanAppShutdown()
        }
    }
}

private enum class PendingCallAction {
    NONE,
    START_OUTGOING,
    ACCEPT_INCOMING,
    REJOIN_EXISTING
}

@Composable
private fun WatchTogetherAppRoot(
    activity: ComponentActivity,
    viewModel: WatchTogetherViewModel
) {
    val context = LocalContext.current
    val view = LocalView.current

    val currentRoute by viewModel.currentRoute.collectAsStateWithLifecycle()
    val pairingConfig by viewModel.pairingConfig.collectAsStateWithLifecycle()
    val isSignalingConnected by viewModel.isSignalingConnected.collectAsStateWithLifecycle()
    val partnerPresence by viewModel.partnerPresence.collectAsStateWithLifecycle()
    val rejoinableCallId by viewModel.rejoinableCallIdOnHome.collectAsStateWithLifecycle()
    val generatedPairCode by viewModel.generatedPairCode.collectAsStateWithLifecycle()
    val pairingFeedback by viewModel.pairingFeedback.collectAsStateWithLifecycle()
    val isPairingBusy by viewModel.isPairingBusy.collectAsStateWithLifecycle()

    val callState by viewModel.callControlState.collectAsStateWithLifecycle()
    val telemetryState by viewModel.callTelemetryState.collectAsStateWithLifecycle()
    val audioMix by viewModel.audioMixState.collectAsStateWithLifecycle()
    val vpsVideos by viewModel.vpsVideos.collectAsStateWithLifecycle()
    val isLibraryLoading by viewModel.isLibraryLoading.collectAsStateWithLifecycle()
    val libraryError by viewModel.libraryError.collectAsStateWithLifecycle()
    val soloPreviewVideo by viewModel.soloPreviewVideo.collectAsStateWithLifecycle()
    val playerUiState by viewModel.playerUiState.collectAsStateWithLifecycle()
    val uploadState by viewModel.uploadState.collectAsStateWithLifecycle()
    val callSessions by viewModel.recentCallSessions.collectAsStateWithLifecycle()
    val diagnosticEvents by viewModel.recentDiagnosticEvents.collectAsStateWithLifecycle()

    var showPairingSheet by remember { mutableStateOf(false) }
    var showUploadSheet by remember { mutableStateOf(false) }
    var showInCallShareSheet by remember { mutableStateOf(false) }
    var showAudioMixerSheet by remember { mutableStateOf(false) }
    var showInCallDiagnosticsSheet by remember { mutableStateOf(false) }
    var showInCallVpsPicker by remember { mutableStateOf(false) }

    var pendingCallAction by remember { mutableStateOf(PendingCallAction.NONE) }
    var pendingRejoinCallId by remember { mutableStateOf<String?>(null) }

    // Keep screen awake during active calls & movies, and handle Full Screen system bars cleanly
    DisposableEffect(callState.isInCallScreenVisible, callState.isFullScreen) {
        val window = activity.window
        if (callState.isInCallScreenVisible) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        val insetsController = WindowCompat.getInsetsController(window, view)
        if (callState.isInCallScreenVisible && callState.isFullScreen) {
            insetsController.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            insetsController.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            insetsController.show(WindowInsetsCompat.Type.systemBars())
        }

        onDispose {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            insetsController.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    // Runtime Camera + Microphone + Android 13+ Notification permission launcher
    val callPermissionsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val camGranted = grants[Manifest.permission.CAMERA] == true ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val micGranted = grants[Manifest.permission.RECORD_AUDIO] == true ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

        when (pendingCallAction) {
            PendingCallAction.START_OUTGOING -> viewModel.startOutgoingDirectCall(camGranted, micGranted)
            PendingCallAction.ACCEPT_INCOMING -> viewModel.acceptIncomingCall(camGranted, micGranted)
            PendingCallAction.REJOIN_EXISTING -> {
                pendingRejoinCallId?.let { cid ->
                    viewModel.rejoinActiveCallFromHome(cid, camGranted, micGranted)
                }
            }
            PendingCallAction.NONE -> Unit
        }
        pendingCallAction = PendingCallAction.NONE
    }

    fun executeWithCallPermissions(action: PendingCallAction, rejoinId: String? = null) {
        val camGranted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        val micGranted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        val notifGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

        if (camGranted && micGranted && notifGranted) {
            when (action) {
                PendingCallAction.START_OUTGOING -> viewModel.startOutgoingDirectCall(true, true)
                PendingCallAction.ACCEPT_INCOMING -> viewModel.acceptIncomingCall(true, true)
                PendingCallAction.REJOIN_EXISTING -> {
                    rejoinId?.let { viewModel.rejoinActiveCallFromHome(it, true, true) }
                }
                PendingCallAction.NONE -> Unit
            }
        } else {
            pendingCallAction = action
            pendingRejoinCallId = rejoinId
            val perms = buildList {
                add(Manifest.permission.CAMERA)
                add(Manifest.permission.RECORD_AUDIO)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    add(Manifest.permission.POST_NOTIFICATIONS)
                }
            }.toTypedArray()
            callPermissionsLauncher.launch(perms)
        }
    }

    // Entire Phone Screen Share MediaProjection consent launcher
    val screenSharePermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { activityResult ->
        viewModel.onScreenSharePermissionResult(activityResult.resultCode, activityResult.data)
    }

    val partnerDisplayName = partnerPresence?.displayName?.ifBlank { null }
        ?: pairingConfig.partnerName.ifBlank { "Partner" }

    // Primary Screen Routing
    when {
        showInCallVpsPicker && callState.isInCallScreenVisible -> {
            LaunchedEffect(Unit) {
                viewModel.refreshVpsVideoLibrary()
            }
            VideoLibraryScreen(
                videos = vpsVideos,
                isLoading = isLibraryLoading,
                errorMessage = libraryError,
                pairToken = pairingConfig.pairToken,
                soloPreviewVideo = null,
                playerState = playerUiState,
                syncedVpsPlayerController = viewModel.syncedVpsPlayerController,
                isSelectingForActiveCall = true,
                onRefresh = { viewModel.refreshVpsVideoLibrary() },
                onSelectVideo = { selected ->
                    showInCallVpsPicker = false
                    viewModel.startSharedVpsVideoInCall(selected)
                },
                onCloseSoloPreview = {},
                onOpenUploadSheet = { showUploadSheet = true },
                onNavigateBack = { showInCallVpsPicker = false }
            )
        }

        callState.isInCallScreenVisible -> {
            CallScreen(
                partnerName = partnerDisplayName,
                pairToken = pairingConfig.pairToken,
                callState = callState,
                telemetryState = telemetryState,
                playerState = playerUiState,
                webRtcCallEngine = viewModel.webRtcCallEngine,
                syncedVpsPlayerController = viewModel.syncedVpsPlayerController,
                onStageTap = { viewModel.onCallStageTapped() },
                onSwapNormalCallTiles = { viewModel.toggleNormalCallPrimaryTile() },
                onToggleMic = { viewModel.toggleMicMute() },
                onToggleCamera = { viewModel.toggleCameraMute() },
                onFlipCamera = { viewModel.flipCamera() },
                onOpenShareSheet = { showInCallShareSheet = true },
                onStopSharing = { viewModel.stopActiveSharing() },
                onOpenAudioMixer = { showAudioMixerSheet = true },
                onToggleFullScreen = { viewModel.toggleFullScreen() },
                onOpenDiagnosticsInCall = { showInCallDiagnosticsSheet = true },
                onEndCall = {
                    showInCallVpsPicker = false
                    viewModel.endCallByUser()
                }
            )
        }

        currentRoute == ActiveScreenRoute.VPS_LIBRARY -> {
            VideoLibraryScreen(
                videos = vpsVideos,
                isLoading = isLibraryLoading,
                errorMessage = libraryError,
                pairToken = pairingConfig.pairToken,
                soloPreviewVideo = soloPreviewVideo,
                playerState = playerUiState,
                syncedVpsPlayerController = viewModel.syncedVpsPlayerController,
                isSelectingForActiveCall = false,
                onRefresh = { viewModel.refreshVpsVideoLibrary() },
                onSelectVideo = { viewModel.startSoloVideoPreview(it) },
                onCloseSoloPreview = { viewModel.stopSoloPreview() },
                onOpenUploadSheet = {
                    viewModel.resetUploadState()
                    showUploadSheet = true
                },
                onNavigateBack = { viewModel.navigateBackToHome() }
            )
        }

        currentRoute == ActiveScreenRoute.DIAGNOSTICS -> {
            DiagnosticsScreen(
                callSessions = callSessions,
                events = diagnosticEvents,
                activeCallId = callState.callId,
                onBuildMergedExportReport = { cid -> viewModel.buildMergedDiagnosticsReport(cid) },
                onNavigateBack = { viewModel.navigateBackToHome() }
            )
        }

        else -> {
            HomeScreen(
                pairingConfig = pairingConfig,
                isSignalingConnected = isSignalingConnected,
                partnerInfo = partnerPresence,
                rejoinableCallId = rejoinableCallId,
                onOpenPairingSheet = { showPairingSheet = true },
                onStartDirectVideoCall = {
                    executeWithCallPermissions(PendingCallAction.START_OUTGOING)
                },
                onRejoinActiveCall = { cid ->
                    executeWithCallPermissions(PendingCallAction.REJOIN_EXISTING, cid)
                },
                onOpenVpsLibrary = { viewModel.navigateTo(ActiveScreenRoute.VPS_LIBRARY) },
                onOpenUploadVideo = {
                    if (!pairingConfig.isPaired) {
                        showPairingSheet = true
                    } else {
                        viewModel.resetUploadState()
                        showUploadSheet = true
                    }
                },
                onOpenDiagnostics = { viewModel.navigateTo(ActiveScreenRoute.DIAGNOSTICS) }
            )
        }
    }

    // Incoming Call Full-Screen Ring Overlay (Accept / Decline)
    if (callState.phase == CallPhase.INCOMING_RINGING) {
        IncomingCallOverlay(
            callerName = callState.incomingCallerName ?: partnerDisplayName,
            callerPlatform = callState.incomingCallerPlatform ?: "Companion PWA",
            onAccept = { executeWithCallPermissions(PendingCallAction.ACCEPT_INCOMING) },
            onDecline = { viewModel.declineIncomingCall() }
        )
    }

    // Modal Bottom Sheets
    if (showPairingSheet) {
        PairingAndVpsSheet(
            pairingConfig = pairingConfig,
            generatedPairCode = generatedPairCode,
            feedbackMessage = pairingFeedback,
            isBusy = isPairingBusy,
            onSaveVpsSettings = { url, name -> viewModel.saveVpsServerSettings(url, name) },
            onToggleAllowSelfSignedTls = { allow -> viewModel.setAllowSelfSignedTls(allow) },
            onResetPinnedTlsCert = { viewModel.resetPinnedTlsCertificate() },
            onGeneratePairCode = { url, name -> viewModel.generateOneTimePairCode(url, name) },
            onJoinPairCode = { url, name, code -> viewModel.joinWithSixDigitCode(url, name, code) },
            onUnpair = { viewModel.unpairDevice() },
            onDismiss = { showPairingSheet = false }
        )
    }

    if (showUploadSheet) {
        UploadVideoSheet(
            uploadState = uploadState,
            isPairedWithVps = pairingConfig.isPaired,
            onStartUpload = { uri, transientPw ->
                viewModel.uploadVideoToVps(uri, transientPw)
            },
            onCancelUpload = { viewModel.cancelActiveUpload() },
            onDismiss = { showUploadSheet = false }
        )
    }

    if (showInCallShareSheet) {
        InCallShareSheet(
            onShareEntirePhoneScreen = {
                showInCallShareSheet = false
                val captureIntent = viewModel.webRtcCallEngine.createScreenCapturePermissionIntent()
                if (captureIntent != null) {
                    screenSharePermissionLauncher.launch(captureIntent)
                } else {
                    viewModel.onScreenSharePermissionResult(Activity.RESULT_CANCELED, null)
                }
            },
            onPlayVideoFromVps = {
                showInCallShareSheet = false
                showInCallVpsPicker = true
            },
            onDismiss = { showInCallShareSheet = false }
        )
    }

    if (showAudioMixerSheet) {
        IndependentAudioMixerSheet(
            audioMix = audioMix,
            onCallVoiceVolumeChange = { viewModel.setCallVoiceVolume(it) },
            onToggleCallVoiceMute = { viewModel.toggleCallVoiceMute() },
            onMediaVolumeChange = { viewModel.setMediaVolume(it) },
            onToggleMediaMute = { viewModel.toggleMediaMute() },
            onOutputRouteChange = { viewModel.setAudioOutputRoute(it) },
            onDismiss = { showAudioMixerSheet = false }
        )
    }

    if (showInCallDiagnosticsSheet) {
        InCallDiagnosticsSheet(
            callSessions = callSessions,
            events = diagnosticEvents,
            activeCallId = callState.callId,
            onBuildMergedExportReport = { cid -> viewModel.buildMergedDiagnosticsReport(cid) },
            onDismiss = { showInCallDiagnosticsSheet = false }
        )
    }
}
