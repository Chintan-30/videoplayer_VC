package com.example.rtc

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.projection.MediaProjection
import android.os.Build
import com.example.data.repository.DiagnosticsRepository
import com.example.diagnostics.DiagnosticsSanitizer
import com.example.model.DiagCategory
import com.example.model.DiagSeverity
import com.example.model.RetryOutcome
import java.nio.ByteBuffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.webrtc.DataChannel

/**
 * Dedicated Android 10+ (API 29+) internal media audio capture and playback bridge
 * for Entire Phone Screen Sharing.
 *
 * Streams captured internal media playback audio on its own dedicated channel ("screen-audio-dc")
 * completely isolated from the WebRTC hardware voice microphone track so:
 * 1. Both participants' microphones and echo-cancellation stay 100% uninterrupted.
 * 2. The receiving listener's **Media Volume** slider controls shared screen audio independently
 *    of **Call Voice**!
 */
class ScreenAudioBridge(
    private val diagnosticsRepository: DiagnosticsRepository,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
) {
    private var captureJob: Job? = null
    private var audioRecord: AudioRecord? = null
    private var playbackTrack: AudioTrack? = null

    @Volatile
    private var localMediaGain: Float = 1.0f

    @SuppressLint("MissingPermission")
    fun startCapturingInternalAudio(
        mediaProjection: MediaProjection,
        sendFrame: (ByteBuffer) -> Unit
    ): Boolean {
        stopCapturing()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            diagnosticsRepository.recordEventAsync(
                category = DiagCategory.SCREEN_CAPTURE,
                severity = DiagSeverity.INFO,
                operation = "screen_audio.unsupported_sdk",
                errorCode = "API_BELOW_29",
                cause = "Device Android version is below Android 10; sharing screen video + mic voice only",
                retryOutcome = RetryOutcome.NOT_RETRYABLE
            )
            return false
        }

        return try {
            val config = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()

            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE_HZ)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build()

            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(FRAME_BYTES * 2)

            val record = AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(minBuf)
                .setAudioPlaybackCaptureConfig(config)
                .build()

            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                diagnosticsRepository.recordEventAsync(
                    category = DiagCategory.SCREEN_CAPTURE,
                    severity = DiagSeverity.WARN,
                    operation = "screen_audio.init_record",
                    errorCode = "AUDIO_CAPTURE_NOT_INITIALIZED",
                    cause = "AudioPlaybackCapture could not initialize; continuing with screen video and mic",
                    retryOutcome = RetryOutcome.NOT_RETRYABLE
                )
                return false
            }

            record.startRecording()
            audioRecord = record

            captureJob = scope.launch {
                val pcmBuf = ByteArray(FRAME_BYTES)
                try {
                    while (isActive) {
                        val bytesRead = record.read(pcmBuf, 0, pcmBuf.size)
                        if (bytesRead > 0) {
                            sendFrame(ByteBuffer.wrap(pcmBuf.copyOf(bytesRead)))
                        }
                    }
                } catch (readErr: Exception) {
                    diagnosticsRepository.recordEventAsync(
                        category = DiagCategory.SCREEN_CAPTURE,
                        severity = DiagSeverity.WARN,
                        operation = "screen_audio.capture_loop",
                        errorCode = "SCREEN_AUDIO_READ_STOPPED",
                        cause = DiagnosticsSanitizer.sanitizeThrowable(readErr),
                        retryOutcome = RetryOutcome.RECOVERED
                    )
                }
            }
            true
        } catch (ex: Exception) {
            diagnosticsRepository.recordEventAsync(
                category = DiagCategory.SCREEN_CAPTURE,
                severity = DiagSeverity.WARN,
                operation = "screen_audio.start_capture",
                errorCode = "SCREEN_AUDIO_PERMISSION_OR_SOURCE_BLOCKED",
                cause = DiagnosticsSanitizer.sanitizeThrowable(ex),
                retryOutcome = RetryOutcome.NOT_RETRYABLE
            )
            false
        }
    }

    fun stopCapturing() {
        captureJob?.cancel()
        captureJob = null
        val rec = audioRecord
        audioRecord = null
        if (rec != null) {
            try {
                if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    rec.stop()
                }
                rec.release()
            } catch (ex: Exception) {
                diagnosticsRepository.recordEventAsync(
                    category = DiagCategory.SCREEN_CAPTURE,
                    severity = DiagSeverity.WARN,
                    operation = "screen_audio.release_record",
                    errorCode = "SCREEN_AUDIO_RELEASE_WARN",
                    cause = DiagnosticsSanitizer.sanitizeThrowable(ex),
                    retryOutcome = RetryOutcome.NONE
                )
            }
        }
    }

    fun setLocalMediaPlaybackGain(gain: Float) {
        localMediaGain = gain.coerceIn(0f, 1f)
        try {
            playbackTrack?.setVolume(localMediaGain)
        } catch (ex: Exception) {
            diagnosticsRepository.recordEventAsync(
                category = DiagCategory.VIDEO_PLAYBACK,
                severity = DiagSeverity.WARN,
                operation = "screen_audio.set_volume",
                errorCode = "AUDIO_TRACK_VOLUME_WARN",
                cause = DiagnosticsSanitizer.sanitizeThrowable(ex),
                retryOutcome = RetryOutcome.NONE
            )
        }
    }

    fun onIncomingAudioChunk(buffer: DataChannel.Buffer) {
        if (!buffer.binary) return
        val data = ByteArray(buffer.data.remaining())
        buffer.data.get(data)
        if (localMediaGain <= 0.001f) return

        try {
            val track = ensurePlaybackTrack() ?: return
            track.write(data, 0, data.size)
        } catch (ex: Exception) {
            diagnosticsRepository.recordEventAsync(
                category = DiagCategory.VIDEO_PLAYBACK,
                severity = DiagSeverity.WARN,
                operation = "screen_audio.play_chunk",
                errorCode = "SCREEN_AUDIO_PLAYBACK_WARN",
                cause = DiagnosticsSanitizer.sanitizeThrowable(ex),
                retryOutcome = RetryOutcome.RECOVERED
            )
        }
    }

    private fun ensurePlaybackTrack(): AudioTrack? {
        playbackTrack?.let { return it }
        return try {
            val minBuf = AudioTrack.getMinBufferSize(
                SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(FRAME_BYTES * 3)

            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE_HZ)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minBuf)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            track.setVolume(localMediaGain)
            track.play()
            playbackTrack = track
            track
        } catch (ex: Exception) {
            diagnosticsRepository.recordEventAsync(
                category = DiagCategory.VIDEO_PLAYBACK,
                severity = DiagSeverity.WARN,
                operation = "screen_audio.init_playback_track",
                errorCode = "AUDIO_TRACK_INIT_FAILED",
                cause = DiagnosticsSanitizer.sanitizeThrowable(ex),
                retryOutcome = RetryOutcome.NOT_RETRYABLE
            )
            null
        }
    }

    fun stopPlayback() {
        val track = playbackTrack
        playbackTrack = null
        if (track != null) {
            try {
                track.stop()
                track.release()
            } catch (_: Exception) {
            }
        }
    }

    fun releaseAll() {
        stopCapturing()
        stopPlayback()
    }

    companion object {
        private const val SAMPLE_RATE_HZ = 16_000
        private const val FRAME_BYTES = 1280 // 40ms of 16kHz 16-bit mono PCM
    }
}
