package com.example.data.local

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import com.example.model.ConnectionRoute
import com.example.model.DiagCategory
import com.example.model.DiagSeverity
import com.example.model.DiagSource
import com.example.model.NetworkStatsSnapshot
import com.example.model.RetryOutcome
import com.example.model.SharedDiagnosticEvent
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "call_sessions")
data class CallSessionEntity(
    @PrimaryKey val callId: String,
    val startedAtMs: Long,
    val endedAtMs: Long? = null,
    val partnerLabel: String = "Partner",
    val routeType: String = ConnectionRoute.UNKNOWN.name,
    val avgRttMs: Int? = null,
    val peakPacketLossPct: Float? = null,
    val minQualityTier: String = "HD_720P",
    val rejoinCount: Int = 0,
    val outcomeSummary: String = "In Progress"
)

@Entity(tableName = "diagnostic_events")
data class DiagnosticEventEntity(
    @PrimaryKey val eventId: String,
    val callId: String?,
    val requestId: String?,
    val source: String,
    val category: String,
    val severity: String,
    val operation: String,
    val timestampMs: Long,
    val normalizedTimestampMs: Long,
    val errorCode: String?,
    val sanitizedCause: String,
    val retryOutcome: String,
    val routeType: String,
    val rttMs: Int?,
    val packetLossPct: Float?,
    val bitrateKbps: Int?,
    val qualityTier: String?,
    val syncedToVps: Boolean
) {
    fun toDomain(): SharedDiagnosticEvent =
        SharedDiagnosticEvent(
            eventId = eventId,
            callId = callId,
            requestId = requestId,
            source = runCatching { DiagSource.valueOf(source) }.getOrDefault(DiagSource.ANDROID),
            category = runCatching { DiagCategory.valueOf(category) }.getOrDefault(DiagCategory.CONNECTION),
            severity = runCatching { DiagSeverity.valueOf(severity) }.getOrDefault(DiagSeverity.INFO),
            operation = operation,
            timestampMs = timestampMs,
            normalizedTimestampMs = normalizedTimestampMs,
            errorCode = errorCode,
            sanitizedCause = sanitizedCause,
            retryOutcome = runCatching { RetryOutcome.valueOf(retryOutcome) }.getOrDefault(RetryOutcome.NONE),
            routeType = runCatching { ConnectionRoute.valueOf(routeType) }.getOrDefault(ConnectionRoute.UNKNOWN),
            networkStats = if (rttMs != null || packetLossPct != null || bitrateKbps != null || qualityTier != null) {
                NetworkStatsSnapshot(rttMs, packetLossPct, bitrateKbps, qualityTier)
            } else {
                null
            },
            syncedToVps = syncedToVps
        )

    companion object {
        fun fromDomain(ev: SharedDiagnosticEvent): DiagnosticEventEntity =
            DiagnosticEventEntity(
                eventId = ev.eventId,
                callId = ev.callId,
                requestId = ev.requestId,
                source = ev.source.name,
                category = ev.category.name,
                severity = ev.severity.name,
                operation = ev.operation,
                timestampMs = ev.timestampMs,
                normalizedTimestampMs = ev.normalizedTimestampMs,
                errorCode = ev.errorCode,
                sanitizedCause = ev.sanitizedCause,
                retryOutcome = ev.retryOutcome.name,
                routeType = ev.routeType.name,
                rttMs = ev.networkStats?.rttMs,
                packetLossPct = ev.networkStats?.packetLossPct,
                bitrateKbps = ev.networkStats?.bitrateKbps,
                qualityTier = ev.networkStats?.qualityTier,
                syncedToVps = ev.syncedToVps
            )
    }
}

@Dao
interface DiagnosticsDao {
    @Query("SELECT * FROM call_sessions ORDER BY startedAtMs DESC LIMIT 50")
    fun observeRecentCallSessions(): Flow<List<CallSessionEntity>>

    @Query("SELECT * FROM call_sessions WHERE callId = :callId LIMIT 1")
    suspend fun getCallSession(callId: String): CallSessionEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertCallSession(session: CallSessionEntity)

    @Query("SELECT * FROM diagnostic_events ORDER BY normalizedTimestampMs DESC LIMIT 400")
    fun observeRecentEvents(): Flow<List<DiagnosticEventEntity>>

    @Query("SELECT * FROM diagnostic_events WHERE callId = :callId OR callId IS NULL ORDER BY normalizedTimestampMs ASC")
    fun observeEventsForCall(callId: String): Flow<List<DiagnosticEventEntity>>

    @Query("SELECT * FROM diagnostic_events WHERE callId = :callId OR callId IS NULL ORDER BY normalizedTimestampMs ASC")
    suspend fun getEventsForCall(callId: String): List<DiagnosticEventEntity>

    @Query("SELECT * FROM diagnostic_events ORDER BY normalizedTimestampMs ASC")
    suspend fun getAllEventsChronological(): List<DiagnosticEventEntity>

    @Query("SELECT * FROM diagnostic_events WHERE syncedToVps = 0 ORDER BY timestampMs ASC LIMIT 200")
    suspend fun getUnsyncedEvents(): List<DiagnosticEventEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertEvent(event: DiagnosticEventEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertEvents(events: List<DiagnosticEventEntity>)

    @Query("UPDATE diagnostic_events SET syncedToVps = 1 WHERE eventId IN (:eventIds)")
    suspend fun markEventsSynced(eventIds: List<String>)

    @Query(
        "DELETE FROM diagnostic_events WHERE eventId NOT IN " +
            "(SELECT eventId FROM diagnostic_events ORDER BY timestampMs DESC LIMIT 2000)"
    )
    suspend fun pruneOldEvents()
}

@Database(
    entities = [CallSessionEntity::class, DiagnosticEventEntity::class],
    version = 1,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun diagnosticsDao(): DiagnosticsDao
}
