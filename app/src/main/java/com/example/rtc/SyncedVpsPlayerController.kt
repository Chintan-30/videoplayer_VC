package com.example.rtc

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.example.data.network.OkHttpMedia3DataSource
import com.example.data.repository.DiagnosticsRepository
import okhttp3.Call
import okhttp3.OkHttpClient
import com.example.diagnostics.DiagnosticsSanitizer
import com.example.model.CorrelationIds
import com.example.model.DiagCategory
import com.example.model.DiagSeverity
import com.example.model.RetryOutcome
import kotlin.math.abs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class VpsPlayerUiState(
    val activeVideoId: String? = null,
    val videoTitle: String = "",
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val playbackError: String? = null
)

/**
 * Media3 ExoPlayer controller for VPS videos (both solo Home preview and in-call Watch Together):
 * - Authenticates HTTP Range video streams directly with Authorization: Bearer + X-Request-Id.
 * - Isolates Media Volume strictly to ExoPlayer.volume (never alters voice call or partner's volume).
 * - Suppresses sync feedback loops while correcting >350ms drift and keeping the call alive on buffering/errors.
 */
@OptIn(UnstableApi::class)
class SyncedVpsPlayerController(
    private val appContext: Context,
    private val diagnosticsRepository: DiagnosticsRepository,
    private val okHttpCallFactory: Call.Factory = OkHttpClient()
) {
    private var exoPlayer: ExoPlayer? = null

    @Volatile
    private var currentRequestHeaders: Map<String, String> = emptyMap()

    private val _playerState = MutableStateFlow(VpsPlayerUiState())
    val playerState: StateFlow<VpsPlayerUiState> = _playerState.asStateFlow()

    private var suppressOutgoingSyncUntilMs: Long = 0L
    private var wasBufferingStallLogged: Boolean = false
    private var localMediaGain: Float = 1.0f

    var onLocalSyncCommand: ((action: String, positionMs: Long, isPlaying: Boolean) -> Unit)? = null

    fun getOrCreatePlayer(pairToken: String, activeCallId: String?): ExoPlayer {
        val headers = buildMap {
            if (pairToken.isNotBlank()) put("Authorization", "Bearer $pairToken")
            put("X-Request-Id", CorrelationIds.newRequestId())
            if (!activeCallId.isNullOrBlank()) put("X-Call-Id", activeCallId)
        }
        currentRequestHeaders = headers

        exoPlayer?.let { return it }

        val dataSourceFactory = OkHttpMedia3DataSource.Factory(okHttpCallFactory) {
            currentRequestHeaders
        }

        val player = ExoPlayer.Builder(appContext)
            .setMediaSourceFactory(DefaultMediaSourceFactory(appContext).setDataSourceFactory(dataSourceFactory))
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                /* handleAudioFocus = */ false // False so movie playback NEVER steals focus from WebRTC voice call!
            )
            .build()

        player.volume = localMediaGain
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                val isBuf = playbackState == Player.STATE_BUFFERING
                if (isBuf && !wasBufferingStallLogged && _playerState.value.activeVideoId != null) {
                    wasBufferingStallLogged = true
                    val pos = player.currentPosition.coerceAtLeast(0L)
                    diagnosticsRepository.recordEventAsync(
                        category = DiagCategory.BUFFERING,
                        severity = DiagSeverity.WARN,
                        operation = "player.buffering_stall",
                        cause = "VPS video buffering at ${pos}ms while voice call remains active",
                        retryOutcome = RetryOutcome.RETRY_SCHEDULED
                    )
                    if (System.currentTimeMillis() > suppressOutgoingSyncUntilMs) {
                        onLocalSyncCommand?.invoke("BUFFERING", pos, player.playWhenReady)
                    }
                } else if (playbackState == Player.STATE_READY && wasBufferingStallLogged) {
                    wasBufferingStallLogged = false
                    diagnosticsRepository.recordEventAsync(
                        category = DiagCategory.BUFFERING,
                        severity = DiagSeverity.RECOVERY,
                        operation = "player.buffering_recovered",
                        cause = "VPS video buffering resolved; playback resumed smoothly",
                        retryOutcome = RetryOutcome.RECOVERED
                    )
                }

                _playerState.value = _playerState.value.copy(
                    isBuffering = isBuf,
                    durationMs = player.duration.takeIf { it > 0 } ?: _playerState.value.durationMs,
                    positionMs = player.currentPosition.coerceAtLeast(0L),
                    playbackError = if (playbackState == Player.STATE_READY) null else _playerState.value.playbackError
                )
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                val pos = player.currentPosition.coerceAtLeast(0L)
                _playerState.value = _playerState.value.copy(
                    isPlaying = isPlaying,
                    positionMs = pos
                )
                if (System.currentTimeMillis() > suppressOutgoingSyncUntilMs &&
                    _playerState.value.activeVideoId != null
                ) {
                    onLocalSyncCommand?.invoke(if (isPlaying) "PLAY" else "PAUSE", pos, isPlaying)
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                val safeMsg = DiagnosticsSanitizer.sanitizeThrowable(error)
                _playerState.value = _playerState.value.copy(
                    isBuffering = false,
                    playbackError = "Video stream issue (${error.errorCodeName}). Tap Retry while continuing your call."
                )
                diagnosticsRepository.recordEventAsync(
                    category = DiagCategory.VIDEO_PLAYBACK,
                    severity = DiagSeverity.ERROR,
                    operation = "player.playback_exception",
                    errorCode = error.errorCodeName,
                    cause = safeMsg,
                    retryOutcome = RetryOutcome.RETRY_SCHEDULED
                )
            }
        })

        exoPlayer = player
        return player
    }

    fun loadAndSyncVideo(
        baseUrl: String,
        pairToken: String,
        activeCallId: String?,
        videoId: String,
        videoTitle: String,
        startPositionMs: Long,
        shouldPlay: Boolean
    ) {
        val player = getOrCreatePlayer(pairToken, activeCallId)
        val streamUrl = "${baseUrl.trimEnd('/')}/api/videos/$videoId/stream"

        suppressOutgoingSyncUntilMs = System.currentTimeMillis() + 1_100L
        if (_playerState.value.activeVideoId != videoId) {
            wasBufferingStallLogged = false
            _playerState.value = VpsPlayerUiState(
                activeVideoId = videoId,
                videoTitle = videoTitle,
                isPlaying = shouldPlay,
                isBuffering = true,
                positionMs = startPositionMs
            )
            player.setMediaItem(MediaItem.fromUri(streamUrl), startPositionMs.coerceAtLeast(0L))
            player.prepare()
        } else {
            val drift = abs(player.currentPosition - startPositionMs)
            if (drift > 350L) {
                player.seekTo(startPositionMs.coerceAtLeast(0L))
            }
        }
        player.volume = localMediaGain
        player.playWhenReady = shouldPlay
    }

    fun applyRemotePlaybackSync(
        positionMs: Long,
        isPlaying: Boolean,
        serverSentAtMs: Long,
        serverClockOffsetMs: Long
    ) {
        val player = exoPlayer ?: return
        if (_playerState.value.activeVideoId == null) return

        val estimatedServerNow = System.currentTimeMillis() + serverClockOffsetMs
        val transitMs = (estimatedServerNow - serverSentAtMs).coerceIn(0L, 2_500L)
        val expectedPositionMs = if (isPlaying) positionMs + transitMs else positionMs
        val driftMs = abs(player.currentPosition - expectedPositionMs)

        suppressOutgoingSyncUntilMs = System.currentTimeMillis() + 850L
        if (driftMs > 350L) {
            player.seekTo(expectedPositionMs.coerceAtLeast(0L))
            if (driftMs > 1_500L) {
                diagnosticsRepository.recordEventAsync(
                    category = DiagCategory.SYNC,
                    severity = DiagSeverity.INFO,
                    operation = "player.drift_resync",
                    cause = "Corrected ${driftMs}ms playback drift to keep both devices synchronized",
                    retryOutcome = RetryOutcome.RECOVERED
                )
            }
        }
        if (player.playWhenReady != isPlaying) {
            player.playWhenReady = isPlaying
        }
        _playerState.value = _playerState.value.copy(
            isPlaying = isPlaying,
            positionMs = expectedPositionMs
        )
    }

    fun togglePlayPauseFromUser() {
        val player = exoPlayer ?: return
        val nextPlay = !player.playWhenReady
        val pos = player.currentPosition.coerceAtLeast(0L)
        player.playWhenReady = nextPlay
        onLocalSyncCommand?.invoke(if (nextPlay) "PLAY" else "PAUSE", pos, nextPlay)
    }

    fun seekToFromUser(positionMs: Long) {
        val player = exoPlayer ?: return
        val clamped = positionMs.coerceAtLeast(0L)
        suppressOutgoingSyncUntilMs = System.currentTimeMillis() + 600L
        player.seekTo(clamped)
        _playerState.value = _playerState.value.copy(positionMs = clamped)
        onLocalSyncCommand?.invoke("SEEK", clamped, player.playWhenReady)
    }

    fun retryAfterPlaybackError() {
        val player = exoPlayer ?: return
        val resumePos = player.currentPosition.coerceAtLeast(0L)
        _playerState.value = _playerState.value.copy(playbackError = null, isBuffering = true)
        player.prepare()
        player.seekTo(resumePos)
        player.playWhenReady = true
        diagnosticsRepository.recordEventAsync(
            category = DiagCategory.VIDEO_PLAYBACK,
            severity = DiagSeverity.INFO,
            operation = "player.manual_retry",
            cause = "Retried VPS stream from ${resumePos}ms",
            retryOutcome = RetryOutcome.RETRY_SCHEDULED
        )
    }

    fun refreshProgressSnapshot() {
        val player = exoPlayer ?: return
        if (_playerState.value.activeVideoId == null) return
        _playerState.value = _playerState.value.copy(
            positionMs = player.currentPosition.coerceAtLeast(0L),
            durationMs = player.duration.takeIf { it > 0 } ?: _playerState.value.durationMs
        )
    }

    fun setLocalMediaVolume(gain: Float) {
        localMediaGain = gain.coerceIn(0f, 1f)
        exoPlayer?.volume = localMediaGain
    }

    fun stopSharedVideo() {
        suppressOutgoingSyncUntilMs = System.currentTimeMillis() + 500L
        wasBufferingStallLogged = false
        exoPlayer?.stop()
        exoPlayer?.clearMediaItems()
        _playerState.value = VpsPlayerUiState()
    }

    fun release() {
        stopSharedVideo()
        exoPlayer?.release()
        exoPlayer = null
    }
}
