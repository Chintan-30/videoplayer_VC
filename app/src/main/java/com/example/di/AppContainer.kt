package com.example.di

import android.content.Context
import androidx.room.Room
import com.example.data.local.AppDatabase
import com.example.data.local.PreferencesManager
import com.example.data.network.VpsHttpClient
import com.example.data.repository.DiagnosticsRepository
import com.example.diagnostics.ProcessExitAuditor
import com.example.rtc.SignalingClient
import com.example.rtc.SyncedVpsPlayerController
import com.example.rtc.WebRtcCallEngine
import kotlinx.coroutines.launch

/**
 * Simple Constructor-Injection Dependency Container (per Android MVVM guidelines).
 */
class AppContainer(context: Context) {
    val appContext: Context = context.applicationContext

    val database: AppDatabase by lazy {
        Room.databaseBuilder(
            appContext,
            AppDatabase::class.java,
            "watch_together_diagnostics.db"
        ).fallbackToDestructiveMigration(true).build()
    }

    private val containerScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO
    )

    val preferencesManager: PreferencesManager by lazy {
        PreferencesManager(appContext)
    }

    val tlsPolicyController: com.example.data.network.VpsTlsPolicyController by lazy {
        com.example.data.network.VpsTlsPolicyController { host, sha256Fingerprint ->
            containerScope.launch {
                preferencesManager.savePinnedTlsCertificate(host, sha256Fingerprint)
            }
        }
    }

    val vpsHttpClient: VpsHttpClient by lazy {
        VpsHttpClient(
            okHttpClient = VpsHttpClient.buildDefaultOkHttpClient(tlsPolicyController)
        )
    }

    val processExitAuditor: ProcessExitAuditor by lazy {
        ProcessExitAuditor(appContext)
    }

    val diagnosticsRepository: DiagnosticsRepository by lazy {
        DiagnosticsRepository(
            dao = database.diagnosticsDao(),
            preferencesManager = preferencesManager,
            vpsHttpClient = vpsHttpClient,
            processExitAuditor = processExitAuditor
        ).also { it.initializeLifecycleMonitoring() }
    }

    val signalingClient: SignalingClient by lazy {
        SignalingClient(
            okHttpClient = vpsHttpClient.okHttpClient,
            diagnosticsRepository = diagnosticsRepository
        )
    }

    val webRtcCallEngine: WebRtcCallEngine by lazy {
        WebRtcCallEngine(
            appContext = appContext,
            diagnosticsRepository = diagnosticsRepository
        )
    }

    val syncedVpsPlayerController: SyncedVpsPlayerController by lazy {
        SyncedVpsPlayerController(
            appContext = appContext,
            diagnosticsRepository = diagnosticsRepository,
            okHttpCallFactory = vpsHttpClient.okHttpClient
        )
    }

    companion object {
        @Volatile
        private var instance: AppContainer? = null

        fun getInstance(context: Context): AppContainer {
            return instance ?: synchronized(this) {
                instance ?: AppContainer(context).also { instance = it }
            }
        }
    }
}
