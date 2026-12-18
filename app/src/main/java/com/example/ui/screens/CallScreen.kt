package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Analytics
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.ScreenShare
import androidx.compose.material.icons.filled.StopScreenShare
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.VideocamOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.model.CallControlUiState
import com.example.model.CallPhase
import com.example.model.CallTelemetryUiState
import com.example.model.ConnectionRoute
import com.example.model.ShareMode
import com.example.rtc.SyncedVpsPlayerController
import com.example.rtc.VpsPlayerUiState
import com.example.rtc.WebRtcCallEngine
import com.example.ui.components.DraggableCornerSnapPipTile
import com.example.ui.components.SnapCorner
import com.example.ui.components.SyncedExoPlayerStage
import com.example.ui.components.WebRtcVideoSurface
import com.example.ui.components.formatTimecode
import org.webrtc.RendererCommon

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CallScreen(
    partnerName: String,
    pairToken: String,
    callState: CallControlUiState,
    telemetryState: CallTelemetryUiState,
    playerState: VpsPlayerUiState,
    webRtcCallEngine: WebRtcCallEngine,
    syncedVpsPlayerController: SyncedVpsPlayerController,
    onStageTap: () -> Unit,
    onSwapNormalCallTiles: () -> Unit,
    onToggleMic: () -> Unit,
    onToggleCamera: () -> Unit,
    onFlipCamera: () -> Unit,
    onOpenShareSheet: () -> Unit,
    onStopSharing: () -> Unit,
    onOpenAudioMixer: () -> Unit,
    onToggleFullScreen: () -> Unit,
    onOpenDiagnosticsInCall: () -> Unit,
    onEndCall: () -> Unit
) {
    BackHandler(enabled = callState.isFullScreen) {
        onToggleFullScreen()
    }

    val localCamTrack by webRtcCallEngine.localCameraTrackFlow.collectAsStateWithLifecycle()
    val remoteCamTrack by webRtcCallEngine.remoteCameraTrackFlow.collectAsStateWithLifecycle()
    val localScreenTrack by webRtcCallEngine.localScreenTrackFlow.collectAsStateWithLifecycle()
    val remoteScreenTrack by webRtcCallEngine.remoteScreenTrackFlow.collectAsStateWithLifecycle()

    val eglContext = remember(webRtcCallEngine) { webRtcCallEngine.eglBase.eglBaseContext }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surfaceContainerLowest)
            .testTag("active_call_screen")
    ) {
        val stageWidth = maxWidth
        val stageHeight = maxHeight
        val isLandscapeStage = stageWidth > stageHeight
        val pipW = if (isLandscapeStage) 144.dp else 112.dp
        val pipH = if (isLandscapeStage) 96.dp else 156.dp

        // 1. MAIN STAGE (Strictly NO empty movie player or unused share chrome during normal call!)
        when (val share = callState.shareMode) {
            is ShareMode.None -> {
                val showLocalLarge = callState.isSelfLargeInNormalCall
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = onStageTap
                        )
                        .testTag("normal_call_primary_video")
                ) {
                    WebRtcVideoSurface(
                        eglBaseContext = eglContext,
                        videoTrack = if (showLocalLarge) localCamTrack else remoteCamTrack,
                        mirror = showLocalLarge && callState.isFrontCamera,
                        isVideoEnabled = if (showLocalLarge) !callState.isCameraOff else (remoteCamTrack != null),
                        fallbackLabel = if (showLocalLarge) "You" else partnerName,
                        scalingType = RendererCommon.ScalingType.SCALE_ASPECT_FILL,
                        isOverlayZOrder = false,
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }

            is ShareMode.LocalScreenShare -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = onStageTap
                        )
                        .testTag("local_screen_share_stage")
                ) {
                    WebRtcVideoSurface(
                        eglBaseContext = eglContext,
                        videoTrack = localScreenTrack,
                        mirror = false,
                        isVideoEnabled = localScreenTrack != null,
                        fallbackLabel = "Sharing Your Entire Phone Screen",
                        scalingType = RendererCommon.ScalingType.SCALE_ASPECT_FIT,
                        isOverlayZOrder = false,
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }

            is ShareMode.RemoteScreenShare -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = onStageTap
                        )
                        .testTag("remote_screen_share_stage")
                ) {
                    WebRtcVideoSurface(
                        eglBaseContext = eglContext,
                        videoTrack = remoteScreenTrack,
                        mirror = false,
                        isVideoEnabled = remoteScreenTrack != null,
                        fallbackLabel = "$partnerName’s Shared Screen",
                        scalingType = RendererCommon.ScalingType.SCALE_ASPECT_FIT,
                        isOverlayZOrder = false,
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }

            is ShareMode.SharedVpsVideo -> {
                val exoPlayer = remember(pairToken, callState.callId) {
                    syncedVpsPlayerController.getOrCreatePlayer(pairToken, callState.callId)
                }
                SyncedExoPlayerStage(
                    exoPlayer = exoPlayer,
                    playerState = playerState,
                    controlsVisible = callState.controlsVisible,
                    onStageTap = onStageTap,
                    onPlayPauseToggle = { syncedVpsPlayerController.togglePlayPauseFromUser() },
                    onSeekTo = { targetMs -> syncedVpsPlayerController.seekToFromUser(targetMs) },
                    onRetryError = { syncedVpsPlayerController.retryAfterPlaybackError() },
                    modifier = Modifier.fillMaxSize()
                )
            }
        }

        // 2. FLOATING CAMERA TILES (WhatsApp/Samsung tap-to-swap in normal call; BOTH cameras floating during sharing!)
        if (callState.shareMode == ShareMode.None) {
            val showLocalInPip = !callState.isSelfLargeInNormalCall
            DraggableCornerSnapPipTile(
                containerWidth = stageWidth,
                containerHeight = stageHeight,
                initialCorner = SnapCorner.BOTTOM_END,
                tileWidth = pipW,
                tileHeight = pipH,
                label = if (showLocalInPip) "You · Tap" else "$partnerName · Tap",
                testTag = "normal_call_floating_pip_tile",
                onTap = onSwapNormalCallTiles
            ) {
                WebRtcVideoSurface(
                    eglBaseContext = eglContext,
                    videoTrack = if (showLocalInPip) localCamTrack else remoteCamTrack,
                    mirror = showLocalInPip && callState.isFrontCamera,
                    isVideoEnabled = if (showLocalInPip) !callState.isCameraOff else (remoteCamTrack != null),
                    fallbackLabel = if (showLocalInPip) "You" else partnerName,
                    scalingType = RendererCommon.ScalingType.SCALE_ASPECT_FILL,
                    isOverlayZOrder = true,
                    modifier = Modifier.fillMaxSize()
                )
            }
        } else {
            // Shared viewing: keep BOTH people's camera tiles floating above the shared content!
            DraggableCornerSnapPipTile(
                containerWidth = stageWidth,
                containerHeight = stageHeight,
                initialCorner = SnapCorner.TOP_END,
                tileWidth = pipW,
                tileHeight = pipH,
                label = "You",
                testTag = "shared_mode_local_pip_tile",
                onTap = onStageTap
            ) {
                WebRtcVideoSurface(
                    eglBaseContext = eglContext,
                    videoTrack = localCamTrack,
                    mirror = callState.isFrontCamera,
                    isVideoEnabled = !callState.isCameraOff,
                    fallbackLabel = "You",
                    scalingType = RendererCommon.ScalingType.SCALE_ASPECT_FILL,
                    isOverlayZOrder = true,
                    modifier = Modifier.fillMaxSize()
                )
            }

            DraggableCornerSnapPipTile(
                containerWidth = stageWidth,
                containerHeight = stageHeight,
                initialCorner = SnapCorner.TOP_START,
                tileWidth = pipW,
                tileHeight = pipH,
                label = partnerName,
                testTag = "shared_mode_partner_pip_tile",
                onTap = onStageTap
            ) {
                WebRtcVideoSurface(
                    eglBaseContext = eglContext,
                    videoTrack = remoteCamTrack,
                    mirror = false,
                    isVideoEnabled = remoteCamTrack != null,
                    fallbackLabel = partnerName,
                    scalingType = RendererCommon.ScalingType.SCALE_ASPECT_FILL,
                    isOverlayZOrder = true,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }

        // 3. TOP CALL BAR (Status, Direct/TURN badge, Stop Sharing, and In-Call Diagnostics)
        AnimatedVisibility(
            visible = callState.controlsVisible || callState.phase == CallPhase.RECONNECTING,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.statusBars)
                .padding(horizontal = 14.dp, vertical = 10.dp)
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.86f)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(
                                        when (callState.phase) {
                                            CallPhase.ACTIVE -> MaterialTheme.colorScheme.tertiary
                                            CallPhase.RECONNECTING -> MaterialTheme.colorScheme.primary
                                            else -> MaterialTheme.colorScheme.secondary
                                        }
                                    )
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            val routeLabel = when (telemetryState.routeType) {
                                ConnectionRoute.DIRECT -> "Direct"
                                ConnectionRoute.TURN -> "TURN"
                                ConnectionRoute.UNKNOWN -> ""
                            }
                            val statusText = when (callState.phase) {
                                CallPhase.OUTGOING_RINGING -> "Ringing $partnerName…"
                                CallPhase.CONNECTING -> "Connecting…"
                                CallPhase.RECONNECTING -> "Rejoining…"
                                else -> buildString {
                                    append(partnerName)
                                    append(" · ")
                                    append(formatTimecode(telemetryState.callDurationSec * 1000L))
                                    if (routeLabel.isNotBlank()) append(" · $routeLabel")
                                }
                            }
                            Text(
                                text = statusText,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (callState.shareMode is ShareMode.LocalScreenShare ||
                            callState.shareMode is ShareMode.SharedVpsVideo
                        ) {
                            Button(
                                onClick = onStopSharing,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.primary,
                                    contentColor = MaterialTheme.colorScheme.onPrimary
                                ),
                                modifier = Modifier
                                    .height(48.dp)
                                    .testTag("stop_sharing_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.StopScreenShare,
                                    contentDescription = stringResource(R.string.control_stop_sharing),
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(stringResource(R.string.control_stop_sharing))
                            }
                        }

                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.86f)
                        ) {
                            IconButton(
                                onClick = onFlipCamera,
                                modifier = Modifier.testTag("call_flip_camera_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Cameraswitch,
                                    contentDescription = stringResource(R.string.control_flip_camera),
                                    tint = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }

                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.86f)
                        ) {
                            IconButton(
                                onClick = onOpenDiagnosticsInCall,
                                modifier = Modifier.testTag("in_call_diagnostics_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Analytics,
                                    contentDescription = stringResource(R.string.action_diagnostics),
                                    tint = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                    }
                }

                // Weak Network / Reconnect Non-Intrusive Banner
                val bannerText = callState.statusBanner ?: if (telemetryState.isWeakNetworkActive) {
                    "${stringResource(R.string.weak_network_voice_priority)} (${telemetryState.qualityTier.label})"
                } else {
                    null
                }
                if (!bannerText.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.92f),
                        modifier = Modifier.testTag("call_network_status_banner")
                    ) {
                        Text(
                            text = bannerText,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
                        )
                    }
                }
            }
        }

        // 4. BOTTOM CALL CONTROL DOCK (Mic, Camera, Share, Audio, Full Screen, End Call)
        AnimatedVisibility(
            visible = callState.controlsVisible,
            enter = fadeIn() + slideInVertically { it / 2 },
            exit = fadeOut() + slideOutVertically { it / 2 },
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(horizontal = 12.dp, vertical = 14.dp)
        ) {
            Surface(
                shape = RoundedCornerShape(26.dp),
                color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.88f),
                tonalElevation = 6.dp,
                modifier = Modifier.widthIn(max = 620.dp)
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
                ) {
                    CallControlPillButton(
                        label = stringResource(R.string.control_mic),
                        icon = if (callState.isMicMuted) Icons.Filled.MicOff else Icons.Filled.Mic,
                        isMutedOrAlert = callState.isMicMuted,
                        isHighlighted = false,
                        enabled = true,
                        testTag = "call_mic_button",
                        onClick = onToggleMic
                    )

                    CallControlPillButton(
                        label = stringResource(R.string.control_camera),
                        icon = if (callState.isCameraOff) Icons.Filled.VideocamOff else Icons.Filled.Videocam,
                        isMutedOrAlert = callState.isCameraOff,
                        isHighlighted = false,
                        enabled = true,
                        testTag = "call_camera_button",
                        onClick = onToggleCamera
                    )

                    // Steady Share Button: never tied to stats ticks!
                    CallControlPillButton(
                        label = stringResource(R.string.control_share),
                        icon = Icons.Filled.ScreenShare,
                        isMutedOrAlert = false,
                        isHighlighted = callState.shareMode !is ShareMode.None,
                        enabled = callState.isShareButtonEnabled,
                        testTag = "call_share_button",
                        onClick = onOpenShareSheet
                    )

                    CallControlPillButton(
                        label = stringResource(R.string.control_audio),
                        icon = Icons.Filled.Tune,
                        isMutedOrAlert = false,
                        isHighlighted = false,
                        enabled = true,
                        testTag = "call_audio_button",
                        onClick = onOpenAudioMixer
                    )

                    CallControlPillButton(
                        label = if (callState.isFullScreen) {
                            stringResource(R.string.control_exit_full_screen)
                        } else {
                            stringResource(R.string.control_full_screen)
                        },
                        icon = if (callState.isFullScreen) Icons.Filled.FullscreenExit else Icons.Filled.Fullscreen,
                        isMutedOrAlert = false,
                        isHighlighted = callState.isFullScreen,
                        enabled = true,
                        testTag = "call_fullscreen_button",
                        onClick = onToggleFullScreen
                    )

                    // End Call Button
                    Surface(
                        onClick = onEndCall,
                        shape = RoundedCornerShape(18.dp),
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.testTag("call_end_button")
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.CallEnd,
                                contentDescription = stringResource(R.string.control_end_call),
                                tint = MaterialTheme.colorScheme.onError,
                                modifier = Modifier.size(22.dp)
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = stringResource(R.string.control_end_call),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onError
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CallControlPillButton(
    label: String,
    icon: ImageVector,
    isMutedOrAlert: Boolean,
    isHighlighted: Boolean,
    enabled: Boolean,
    testTag: String,
    onClick: () -> Unit
) {
    val containerColor: Color = when {
        !enabled -> MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.45f)
        isMutedOrAlert -> MaterialTheme.colorScheme.errorContainer
        isHighlighted -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val contentColor: Color = when {
        !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
        isMutedOrAlert -> MaterialTheme.colorScheme.onErrorContainer
        isHighlighted -> MaterialTheme.colorScheme.onPrimary
        else -> MaterialTheme.colorScheme.onSurface
    }

    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(18.dp),
        color = containerColor,
        modifier = Modifier.testTag(testTag)
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = contentColor,
                modifier = Modifier.size(22.dp)
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = contentColor
            )
        }
    }
}
