package com.example.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.example.MainActivity
import com.example.R

/**
 * Android 14+ (API 34+) compliant Foreground Service for active Watch Together video calls
 * and entire-phone MediaProjection screen sharing.
 *
 * Important Android 14+ rule:
 * - During a normal call, runs with CAMERA | MICROPHONE foreground service types.
 * - Immediately AFTER the user approves MediaProjectionManager's consent dialog (and BEFORE
 *   calling getMediaProjection()), promotes foregroundServiceType to include MEDIA_PROJECTION.
 */
class CallForegroundService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_PROMOTE_MEDIA_PROJECTION -> {
                promoteForeground(includeMediaProjection = true)
            }
            else -> {
                promoteForeground(includeMediaProjection = false)
            }
        }
        return START_STICKY
    }

    private fun promoteForeground(includeMediaProjection: Boolean) {
        val notification = buildNotification(includeMediaProjection)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                var fgsTypes = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                if (includeMediaProjection) {
                    fgsTypes = fgsTypes or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                }
                startForeground(NOTIFICATION_ID, notification, fgsTypes)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                var fgsTypes = ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST
                if (!includeMediaProjection && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    fgsTypes = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                } else if (includeMediaProjection) {
                    fgsTypes = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        fgsTypes = fgsTypes or
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    }
                }
                startForeground(NOTIFICATION_ID, notification, fgsTypes)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (secEx: SecurityException) {
            // Fallback when only subset of runtime permissions (e.g. mic-only or projection-only) was granted
            val diagRepo = runCatching {
                com.example.di.AppContainer.getInstance(applicationContext).diagnosticsRepository
            }.getOrNull()
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && includeMediaProjection) {
                    startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                    )
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
                diagRepo?.recordEventAsync(
                    category = com.example.model.DiagCategory.CAMERA_MIC,
                    severity = com.example.model.DiagSeverity.WARN,
                    operation = "fgs.promote_foreground_fallback",
                    errorCode = "FGS_TYPE_SUBSET_FALLBACK",
                    cause = com.example.diagnostics.DiagnosticsSanitizer.sanitizeThrowable(secEx),
                    retryOutcome = com.example.model.RetryOutcome.RECOVERED
                )
            } catch (fallbackEx: Exception) {
                diagRepo?.recordEventAsync(
                    category = com.example.model.DiagCategory.SCREEN_CAPTURE,
                    severity = com.example.model.DiagSeverity.ERROR,
                    operation = "fgs.promote_foreground_failed",
                    errorCode = "FGS_START_FAILED",
                    cause = com.example.diagnostics.DiagnosticsSanitizer.sanitizeThrowable(fallbackEx),
                    retryOutcome = com.example.model.RetryOutcome.NOT_RETRYABLE
                )
            }
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.fgs_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.fgs_notification_body)
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(isSharingScreen: Boolean): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val body = if (isSharingScreen) {
            "Sharing entire phone screen — cameras & audio active"
        } else {
            getString(R.string.fgs_notification_body)
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle(getString(R.string.fgs_notification_title))
            .setContentText(body)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "watch_together_active_call"
        private const val NOTIFICATION_ID = 4201
        const val ACTION_START_CALL = "com.example.action.START_CALL"
        const val ACTION_PROMOTE_MEDIA_PROJECTION = "com.example.action.PROMOTE_MEDIA_PROJECTION"
        const val ACTION_STOP = "com.example.action.STOP_CALL"

        fun startForCall(context: Context) {
            val intent = Intent(context, CallForegroundService::class.java).apply {
                action = ACTION_START_CALL
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun promoteForScreenShare(context: Context) {
            val intent = Intent(context, CallForegroundService::class.java).apply {
                action = ACTION_PROMOTE_MEDIA_PROJECTION
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, CallForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }
}
