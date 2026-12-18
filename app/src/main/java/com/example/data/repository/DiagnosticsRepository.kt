package com.example.data.repository

import com.example.data.local.CallSessionEntity
import com.example.data.local.DiagnosticEventEntity
import com.example.data.local.DiagnosticsDao
import com.example.data.local.PreferencesManager
import com.example.data.network.ApiResult
import com.example.data.network.VpsHttpClient
import com.example.diagnostics.DiagnosticsSanitizer
import com.example.diagnostics.ProcessExitAuditor
import com.example.model.ConnectionRoute
import com.example.model.DiagCategory
import com.example.model.DiagSeverity
import com.example.model.DiagSource
import com.example.model.NetworkStatsSnapshot
import com.example.model.RetryOutcome
import com.example.model.SharedDiagnosticEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Central repository enforcing the Shared Diagnostics Contract on Android:
 * - Persists every event immediately to Room (survives app reloads & OS kills)
 * - Queues events while offline and flushes them in batches on reconnect
 * - Audits previous process exit ("unexpected interruption" vs confirmed crash)
 * - Exports one merged, redacted timeline across Android + Companion PWA + VPS
 */
class DiagnosticsRepository(
    private val dao: DiagnosticsDao,
    private val preferencesManager: PreferencesManager,
    private val vpsHttpClient: VpsHttpClient,
    private val processExitAuditor: ProcessExitAuditor,
    private val externalScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
) {
    private val flushMutex = Mutex()

    @Volatile
    private var currentCallId: String? = null

    val recentCallsFlow: Flow<List<CallSessionEntity>> = dao.observeRecentCallSessions()

    val recentEventsFlow: Flow<List<SharedDiagnosticEvent>> =
        dao.observeRecentEvents().map { list -> list.map { it.toDomain() } }

    fun observeEventsForCall(callId: String): Flow<List<SharedDiagnosticEvent>> =
        dao.observeEventsForCall(callId).map { list -> list.map { it.toDomain() } }

    fun initializeLifecycleMonitoring() {
        processExitAuditor.installGlobalUncaughtExceptionHandler { crashEvent ->
            runBlocking(Dispatchers.IO) {
                dao.insertEvent(DiagnosticEventEntity.fromDomain(crashEvent))
            }
        }
        externalScope.launch {
            val previousExitEvent = processExitAuditor.auditPreviousExit()
            if (previousExitEvent != null) {
                dao.insertEvent(DiagnosticEventEntity.fromDomain(previousExitEvent))
            }
            processExitAuditor.markSessionActive(currentCallId)
            flushOfflineQueue()
        }
    }

    fun markCleanAppShutdown() {
        processExitAuditor.markSessionCleanExit()
    }

    fun setActiveCallId(callId: String?) {
        currentCallId = callId
        processExitAuditor.markSessionActive(callId)
    }

    fun getActiveCallId(): String? = currentCallId

    suspend fun startOrUpdateCallSession(
        callId: String,
        partnerLabel: String,
        routeType: ConnectionRoute = ConnectionRoute.UNKNOWN,
        incrementRejoin: Boolean = false
    ) {
        setActiveCallId(callId)
        val existing = dao.getCallSession(callId)
        val updated = if (existing == null) {
            CallSessionEntity(
                callId = callId,
                startedAtMs = System.currentTimeMillis(),
                partnerLabel = DiagnosticsSanitizer.redact(partnerLabel).ifBlank { "Partner" },
                routeType = routeType.name,
                rejoinCount = if (incrementRejoin) 1 else 0,
                outcomeSummary = "Active"
            )
        } else {
            existing.copy(
                partnerLabel = partnerLabel.ifBlank { existing.partnerLabel },
                routeType = if (routeType != ConnectionRoute.UNKNOWN) routeType.name else existing.routeType,
                rejoinCount = existing.rejoinCount + (if (incrementRejoin) 1 else 0),
                outcomeSummary = if (incrementRejoin) "Rejoined" else existing.outcomeSummary
            )
        }
        dao.upsertCallSession(updated)
    }

    suspend fun updateCallTelemetrySummary(
        callId: String,
        routeType: ConnectionRoute,
        rttMs: Int?,
        packetLossPct: Float?,
        qualityTier: String
    ) {
        val existing = dao.getCallSession(callId) ?: return
        val peakLoss = when {
            packetLossPct == null -> existing.peakPacketLossPct
            existing.peakPacketLossPct == null -> packetLossPct
            else -> maxOf(existing.peakPacketLossPct, packetLossPct)
        }
        dao.upsertCallSession(
            existing.copy(
                routeType = if (routeType != ConnectionRoute.UNKNOWN) routeType.name else existing.routeType,
                avgRttMs = rttMs ?: existing.avgRttMs,
                peakPacketLossPct = peakLoss,
                minQualityTier = qualityTier
            )
        )
    }

    suspend fun finishCallSession(callId: String, outcome: String) {
        val existing = dao.getCallSession(callId)
        if (existing != null) {
            dao.upsertCallSession(
                existing.copy(
                    endedAtMs = System.currentTimeMillis(),
                    outcomeSummary = DiagnosticsSanitizer.redact(outcome).take(64)
                )
            )
        }
        if (currentCallId == callId) {
            setActiveCallId(null)
        }
        flushOfflineQueueAsync()
    }

    suspend fun recordEvent(
        category: DiagCategory,
        severity: DiagSeverity,
        operation: String,
        callId: String? = currentCallId,
        requestId: String? = null,
        errorCode: String? = null,
        cause: String = "",
        retryOutcome: RetryOutcome = RetryOutcome.NONE,
        routeType: ConnectionRoute = ConnectionRoute.UNKNOWN,
        networkStats: NetworkStatsSnapshot? = null,
        attemptImmediateFlush: Boolean = true
    ): SharedDiagnosticEvent {
        val sanitized = DiagnosticsSanitizer.sanitizeEvent(
            SharedDiagnosticEvent(
                callId = callId,
                requestId = requestId,
                source = DiagSource.ANDROID,
                category = category,
                severity = severity,
                operation = operation,
                errorCode = errorCode,
                sanitizedCause = cause,
                retryOutcome = retryOutcome,
                routeType = routeType,
                networkStats = networkStats,
                syncedToVps = false
            )
        )
        dao.insertEvent(DiagnosticEventEntity.fromDomain(sanitized))
        if (attemptImmediateFlush) {
            flushOfflineQueueAsync()
        }
        return sanitized
    }

    fun recordEventAsync(
        category: DiagCategory,
        severity: DiagSeverity,
        operation: String,
        callId: String? = currentCallId,
        requestId: String? = null,
        errorCode: String? = null,
        cause: String = "",
        retryOutcome: RetryOutcome = RetryOutcome.NONE,
        routeType: ConnectionRoute = ConnectionRoute.UNKNOWN,
        networkStats: NetworkStatsSnapshot? = null
    ) {
        externalScope.launch {
            recordEvent(
                category = category,
                severity = severity,
                operation = operation,
                callId = callId,
                requestId = requestId,
                errorCode = errorCode,
                cause = cause,
                retryOutcome = retryOutcome,
                routeType = routeType,
                networkStats = networkStats
            )
        }
    }

    fun flushOfflineQueueAsync() {
        externalScope.launch {
            flushOfflineQueue()
        }
    }

    suspend fun flushOfflineQueue(): Int = flushMutex.withLock {
        try {
            val cfg = preferencesManager.pairingConfigFlow.first()
            if (!cfg.isVpsConfigured || !cfg.isPaired) return 0
            val unsynced = dao.getUnsyncedEvents()
            if (unsynced.isEmpty()) return 0

            when (val res = vpsHttpClient.postDiagnosticsBatch(
                baseUrl = cfg.vpsBaseUrl,
                pairToken = cfg.pairToken,
                events = unsynced.map { it.toDomain() }
            )) {
                is ApiResult.Success -> {
                    if (res.data.isNotEmpty()) {
                        dao.markEventsSynced(res.data)
                    }
                    dao.pruneOldEvents()
                    res.data.size
                }
                is ApiResult.Failure -> {
                    // Keep unsynced events safely persisted in Room for next reconnect flush
                    0
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // Never recursively crash diagnostics flusher while offline
            0
        }
    }

    /**
     * Builds one unified, chronologically sorted, redacted timeline across
     * Android + Companion PWA + VPS for [callId] (or recent pre-call + call logs if null).
     * Works both online (merging VPS + local Room) and offline after reopening the app!
     */
    suspend fun buildMergedRedactedTimeline(callId: String? = currentCallId): Pair<List<SharedDiagnosticEvent>, String> {
        flushOfflineQueue()

        val localEntities = if (!callId.isNullOrBlank()) {
            dao.getEventsForCall(callId)
        } else {
            dao.getAllEventsChronological()
        }
        val localEvents = localEntities.map { DiagnosticsSanitizer.sanitizeEvent(it.toDomain()) }

        var remoteMergedEvents: List<SharedDiagnosticEvent> = emptyList()
        val cfg = preferencesManager.pairingConfigFlow.first()
        if (cfg.isVpsConfigured && cfg.isPaired) {
            when (val res = vpsHttpClient.fetchMergedDiagnostics(cfg.vpsBaseUrl, cfg.pairToken, callId)) {
                is ApiResult.Success -> {
                    remoteMergedEvents = res.data
                    // Cache remote PWA/VPS events locally in Room so they remain exportable offline later!
                    if (remoteMergedEvents.isNotEmpty()) {
                        dao.insertEvents(
                            remoteMergedEvents.map {
                                DiagnosticEventEntity.fromDomain(it.copy(syncedToVps = true))
                            }
                        )
                    }
                }
                is ApiResult.Failure -> {
                    if (res.httpStatus != null && res.httpStatus >= 500) {
                        recordEvent(
                            category = DiagCategory.SERVER_HTTP,
                            severity = DiagSeverity.ERROR,
                            operation = "diagnostics.fetch_merged_vps",
                            callId = callId,
                            requestId = res.requestId,
                            errorCode = res.errorCode,
                            cause = res.sanitizedMessage,
                            retryOutcome = RetryOutcome.RETRY_SCHEDULED,
                            attemptImmediateFlush = false
                        )
                    }
                }
            }
        }

        val combinedMap = LinkedHashMap<String, SharedDiagnosticEvent>()
        for (ev in remoteMergedEvents) {
            combinedMap[ev.eventId] = DiagnosticsSanitizer.sanitizeEvent(ev)
        }
        for (ev in localEvents) {
            if (!combinedMap.containsKey(ev.eventId)) {
                combinedMap[ev.eventId] = DiagnosticsSanitizer.sanitizeEvent(ev)
            }
        }

        val mergedList = combinedMap.values.sortedBy { it.normalizedTimestampMs }
        val reportText = DiagnosticsSanitizer.formatMergedReport(callId, mergedList)
        return mergedList to reportText
    }
}
