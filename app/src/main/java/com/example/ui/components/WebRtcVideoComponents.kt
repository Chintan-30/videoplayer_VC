package com.example.ui.components

import android.view.ViewGroup
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.VideocamOff
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.example.rtc.VpsPlayerUiState
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import org.webrtc.EglBase
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack

private class BoundRendererHolder {
    var currentTrack: VideoTrack? = null
    var renderer: SurfaceViewRenderer? = null
}

/**
 * Flicker-free WebRTC video surface:
 * Keeps a single initialized SurfaceViewRenderer alive across recompositions and cleanly swaps
 * track sinks only when [videoTrack] identity changes — eliminating video blinking.
 */
@Composable
fun WebRtcVideoSurface(
    eglBaseContext: EglBase.Context,
    videoTrack: VideoTrack?,
    mirror: Boolean,
    isVideoEnabled: Boolean,
    fallbackLabel: String,
    scalingType: RendererCommon.ScalingType = RendererCommon.ScalingType.SCALE_ASPECT_FILL,
    isOverlayZOrder: Boolean = false,
    modifier: Modifier = Modifier
) {
    val holder = remember { BoundRendererHolder() }

    Box(
        modifier = modifier.background(MaterialTheme.colorScheme.surfaceContainerLowest),
        contentAlignment = Alignment.Center
    ) {
        if (videoTrack != null && isVideoEnabled) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    SurfaceViewRenderer(ctx).apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                        init(eglBaseContext, null)
                        setEnableHardwareScaler(true)
                        setZOrderMediaOverlay(isOverlayZOrder)
                        setMirror(mirror)
                        setScalingType(scalingType)
                        holder.renderer = this
                    }
                },
                update = { view ->
                    view.setMirror(mirror)
                    view.setScalingType(scalingType)
                    if (holder.currentTrack !== videoTrack) {
                        try {
                            holder.currentTrack?.removeSink(view)
                        } catch (_: Exception) {
                        }
                        try {
                            videoTrack.addSink(view)
                            holder.currentTrack = videoTrack
                        } catch (_: Exception) {
                        }
                    }
                }
            )
        } else {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
                modifier = Modifier.padding(12.dp)
            ) {
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.size(56.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Filled.VideocamOff,
                            contentDescription = "$fallbackLabel camera off",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(26.dp)
                        )
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = fallbackLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            val view = holder.renderer
            try {
                if (view != null) {
                    holder.currentTrack?.removeSink(view)
                    view.release()
                }
            } catch (_: Exception) {
            }
            holder.currentTrack = null
            holder.renderer = null
        }
    }
}

enum class SnapCorner {
    TOP_START,
    TOP_END,
    BOTTOM_START,
    BOTTOM_END
}

/**
 * Draggable corner-snap floating camera tile using container dimensions (no hardcoded screen sizes)
 * and spring physics, plus 48.dp+ touch area for instant WhatsApp/Samsung tap-to-swap.
 */
@Composable
fun BoxScope.DraggableCornerSnapPipTile(
    containerWidth: Dp,
    containerHeight: Dp,
    initialCorner: SnapCorner,
    tileWidth: Dp = 114.dp,
    tileHeight: Dp = 160.dp,
    label: String,
    testTag: String,
    onTap: () -> Unit,
    content: @Composable () -> Unit
) {
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()

    val horizontalMarginPx = with(density) { 16.dp.toPx() }
    val topMarginPx = with(density) { 78.dp.toPx() }
    val bottomMarginPx = with(density) { 116.dp.toPx() }
    val maxX = with(density) { (containerWidth - tileWidth).coerceAtLeast(16.dp).toPx() } - horizontalMarginPx
    val maxY = with(density) { (containerHeight - tileHeight).coerceAtLeast(16.dp).toPx() } - bottomMarginPx

    fun cornerOffset(corner: SnapCorner): Offset {
        val x = when (corner) {
            SnapCorner.TOP_START, SnapCorner.BOTTOM_START -> horizontalMarginPx
            SnapCorner.TOP_END, SnapCorner.BOTTOM_END -> maxX.coerceAtLeast(horizontalMarginPx)
        }
        val y = when (corner) {
            SnapCorner.TOP_START, SnapCorner.TOP_END -> topMarginPx
            SnapCorner.BOTTOM_START, SnapCorner.BOTTOM_END -> maxY.coerceAtLeast(topMarginPx)
        }
        return Offset(x, y)
    }

    var activeCorner by remember(initialCorner) { mutableStateOf(initialCorner) }
    val offsetAnim = remember {
        Animatable(cornerOffset(initialCorner), Offset.VectorConverter)
    }

    LaunchedEffect(containerWidth, containerHeight) {
        offsetAnim.animateTo(
            targetValue = cornerOffset(activeCorner),
            animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMediumLow)
        )
    }

    Box(
        modifier = Modifier
            .offset {
                IntOffset(
                    offsetAnim.value.x.roundToInt(),
                    offsetAnim.value.y.roundToInt()
                )
            }
            .size(width = tileWidth, height = tileHeight)
            .clip(RoundedCornerShape(18.dp))
            .border(
                width = 1.5.dp,
                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.8f),
                shape = RoundedCornerShape(18.dp)
            )
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .pointerInput(containerWidth, containerHeight) {
                detectDragGestures(
                    onDragEnd = {
                        val cur = offsetAnim.value
                        val midX = (horizontalMarginPx + maxX.coerceAtLeast(horizontalMarginPx)) / 2f
                        val midY = (topMarginPx + maxY.coerceAtLeast(topMarginPx)) / 2f
                        val nearest = when {
                            cur.x < midX && cur.y < midY -> SnapCorner.TOP_START
                            cur.x >= midX && cur.y < midY -> SnapCorner.TOP_END
                            cur.x < midX && cur.y >= midY -> SnapCorner.BOTTOM_START
                            else -> SnapCorner.BOTTOM_END
                        }
                        activeCorner = nearest
                        scope.launch {
                            offsetAnim.animateTo(
                                targetValue = cornerOffset(nearest),
                                animationSpec = spring(
                                    dampingRatio = Spring.DampingRatioMediumBouncy,
                                    stiffness = Spring.StiffnessMedium
                                )
                            )
                        }
                    },
                    onDrag = { change, dragAmount ->
                        change.consume()
                        val nextX = (offsetAnim.value.x + dragAmount.x)
                            .coerceIn(horizontalMarginPx, maxX.coerceAtLeast(horizontalMarginPx))
                        val nextY = (offsetAnim.value.y + dragAmount.y)
                            .coerceIn(topMarginPx, maxY.coerceAtLeast(topMarginPx))
                        scope.launch {
                            offsetAnim.snapTo(Offset(nextX, nextY))
                        }
                    }
                )
            }
            .clickable(onClick = onTap)
            .testTag(testTag)
    ) {
        content()
        Surface(
            color = MaterialTheme.colorScheme.background.copy(alpha = 0.72f),
            shape = RoundedCornerShape(8.dp),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(6.dp)
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
            )
        }
    }
}

/**
 * Media3 ExoPlayer Compose Stage for synchronized VPS movies (with inline buffering & retry UI).
 */
@OptIn(UnstableApi::class)
@Composable
fun SyncedExoPlayerStage(
    exoPlayer: ExoPlayer,
    playerState: VpsPlayerUiState,
    controlsVisible: Boolean,
    onStageTap: () -> Unit,
    onPlayPauseToggle: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onRetryError: () -> Unit,
    modifier: Modifier = Modifier
) {
    var sliderDragFraction by remember { mutableFloatStateOf(0f) }
    var isScrubbing by remember { mutableStateOf(false) }

    val duration = playerState.durationMs.coerceAtLeast(1L)
    val liveFraction = (playerState.positionMs.toFloat() / duration.toFloat()).coerceIn(0f, 1f)

    Box(
        modifier = modifier
            .background(MaterialTheme.colorScheme.surfaceContainerLowest)
            .clickable(onClick = onStageTap)
            .testTag("synced_vps_player_stage"),
        contentAlignment = Alignment.Center
    ) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                PlayerView(ctx).apply {
                    useController = false
                    resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                    player = exoPlayer
                }
            },
            update = { view ->
                if (view.player !== exoPlayer) {
                    view.player = exoPlayer
                }
            }
        )

        // Inline buffering indicator (keeps voice & cameras running!)
        if (playerState.isBuffering && playerState.playbackError == null) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.9f)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
                ) {
                    CircularProgressIndicator(
                        color = MaterialTheme.colorScheme.primary,
                        strokeWidth = 2.5.dp,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Text(
                        text = "Buffering movie — voice call active…",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }

        // Non-crashing inline stream error card
        if (playerState.playbackError != null) {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.94f),
                modifier = Modifier.padding(24.dp)
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.padding(20.dp)
                ) {
                    Text(
                        text = playerState.playbackError,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onErrorContainer
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Button(
                        onClick = onRetryError,
                        modifier = Modifier.testTag("retry_vps_playback_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Refresh,
                            contentDescription = "Retry video playback",
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(text = "Retry Stream")
                    }
                }
            }
        }

        // Auto-hiding synced cinema playback bar
        AnimatedVisibility(
            visible = controlsVisible,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(start = 16.dp, end = 16.dp, bottom = 104.dp)
        ) {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.88f),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = playerState.videoTitle.ifBlank { "Shared VPS Movie" },
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = "SYNCED",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        FilledIconButton(
                            onClick = onPlayPauseToggle,
                            colors = IconButtonDefaults.filledIconButtonColors(
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary
                            ),
                            modifier = Modifier.testTag("synced_play_pause_button")
                        ) {
                            Icon(
                                imageVector = if (playerState.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                                contentDescription = if (playerState.isPlaying) "Pause movie for both" else "Play movie for both"
                            )
                        }
                        Spacer(modifier = Modifier.width(10.dp))
                        Slider(
                            value = if (isScrubbing) sliderDragFraction else liveFraction,
                            onValueChange = {
                                isScrubbing = true
                                sliderDragFraction = it
                            },
                            onValueChangeFinished = {
                                val targetMs = (sliderDragFraction * duration.toFloat()).toLong()
                                isScrubbing = false
                                onSeekTo(targetMs)
                            },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("synced_seek_slider")
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "${formatTimecode(playerState.positionMs)} / ${formatTimecode(playerState.durationMs)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

fun formatTimecode(ms: Long): String {
    val totalSec = (ms.coerceAtLeast(0L) / 1000L)
    val hrs = totalSec / 3600L
    val mins = (totalSec % 3600L) / 60L
    val secs = totalSec % 60L
    return if (hrs > 0) {
        String.format(java.util.Locale.US, "%d:%02d:%02d", hrs, mins, secs)
    } else {
        String.format(java.util.Locale.US, "%02d:%02d", mins, secs)
    }
}
