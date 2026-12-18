package com.example.ui.screens

import android.content.Context
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.local.CallSessionEntity
import com.example.model.DiagSeverity
import com.example.model.SharedDiagnosticEvent
import com.example.model.VpsVideoItem
import com.example.rtc.SyncedVpsPlayerController
import com.example.rtc.VpsPlayerUiState
import com.example.ui.components.SyncedExoPlayerStage
import com.example.ui.theme.MonoFontFamily
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VideoLibraryScreen(
    videos: List<VpsVideoItem>,
    isLoading: Boolean,
    errorMessage: String?,
    pairToken: String,
    soloPreviewVideo: VpsVideoItem?,
    playerState: VpsPlayerUiState,
    syncedVpsPlayerController: SyncedVpsPlayerController,
    isSelectingForActiveCall: Boolean,
    onRefresh: () -> Unit,
    onSelectVideo: (VpsVideoItem) -> Unit,
    onCloseSoloPreview: () -> Unit,
    onOpenUploadSheet: () -> Unit,
    onNavigateBack: () -> Unit
) {
    BackHandler {
        if (soloPreviewVideo != null) {
            onCloseSoloPreview()
        } else {
            onNavigateBack()
        }
    }

    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing,
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = if (isSelectingForActiveCall) "Choose VPS Video to Watch Together"
                        else stringResource(R.string.action_vps_video_library)
                    )
                },
                navigationIcon = {
                    IconButton(
                        onClick = onNavigateBack,
                        modifier = Modifier.testTag("library_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back to Home"
                        )
                    }
                },
                actions = {
                    IconButton(
                        onClick = onRefresh,
                        modifier = Modifier.testTag("library_refresh_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Refresh,
                            contentDescription = "Refresh VPS Video Library"
                        )
                    }
                    IconButton(
                        onClick = onOpenUploadSheet,
                        modifier = Modifier.testTag("library_upload_action_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.CloudUpload,
                            contentDescription = stringResource(R.string.action_upload_video)
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        }
    ) { innerPadding ->
        Box(
            contentAlignment = Alignment.TopCenter,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 680.dp)
                    .padding(horizontal = 16.dp)
            ) {
                if (soloPreviewVideo != null) {
                    Card(
                        shape = RoundedCornerShape(20.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 14.dp)
                    ) {
                        Column {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 8.dp)
                            ) {
                                Text(
                                    text = "Playing: ${soloPreviewVideo.title}",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.weight(1f)
                                )
                                IconButton(onClick = onCloseSoloPreview) {
                                    Icon(
                                        imageVector = Icons.Filled.Close,
                                        contentDescription = "Close preview player"
                                    )
                                }
                            }
                            val exoPlayer = remember(pairToken) {
                                syncedVpsPlayerController.getOrCreatePlayer(pairToken, null)
                            }
                            SyncedExoPlayerStage(
                                exoPlayer = exoPlayer,
                                playerState = playerState,
                                controlsVisible = true,
                                onStageTap = {},
                                onPlayPauseToggle = { syncedVpsPlayerController.togglePlayPauseFromUser() },
                                onSeekTo = { syncedVpsPlayerController.seekToFromUser(it) },
                                onRetryError = { syncedVpsPlayerController.retryAfterPlaybackError() },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(230.dp)
                            )
                        }
                    }
                }

                when {
                    isLoading -> {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f)
                        ) {
                            CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                        }
                    }

                    !errorMessage.isNullOrBlank() -> {
                        Card(
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.errorContainer
                            ),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(18.dp)) {
                                Text(
                                    text = errorMessage,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onErrorContainer
                                )
                                Spacer(modifier = Modifier.height(10.dp))
                                OutlinedButton(onClick = onRefresh) {
                                    Text("Retry")
                                }
                            }
                        }
                    }

                    videos.isEmpty() -> {
                        Card(
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceContainer
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 24.dp)
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(28.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Movie,
                                    contentDescription = "Empty VPS video folder",
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(44.dp)
                                )
                                Spacer(modifier = Modifier.height(12.dp))
                                Text(
                                    text = "No Videos in VPS Folder Yet",
                                    style = MaterialTheme.typography.titleLarge,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = "Drop MP4, MKV, WebM, or MOV files into your Oracle VPS VIDEO_DIR or tap Upload Video.",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Spacer(modifier = Modifier.height(16.dp))
                                Button(onClick = onOpenUploadSheet) {
                                    Text(stringResource(R.string.action_upload_video))
                                }
                            }
                        }
                    }

                    else -> {
                        LazyColumn(
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            items(videos, key = { it.id }) { item ->
                                VpsVideoRowCard(
                                    video = item,
                                    actionLabel = if (isSelectingForActiveCall) "Watch Together" else "Play Directly",
                                    onSelect = { onSelectVideo(item) }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun VpsVideoRowCard(
    video: VpsVideoItem,
    actionLabel: String,
    onSelect: () -> Unit
) {
    val mb = video.sizeBytes.toDouble() / (1024.0 * 1024.0)
    Card(
        onClick = onSelect,
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer
        ),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("vps_video_card_${video.id}")
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(16.dp)
        ) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier.size(48.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Filled.Movie,
                        contentDescription = video.title,
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
            }
            Spacer(modifier = Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = video.title,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = "${video.format} · ${String.format(Locale.US, "%.1f MB", mb)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            Button(
                onClick = onSelect,
                modifier = Modifier.height(48.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.PlayArrow,
                    contentDescription = actionLabel,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(actionLabel)
            }
        }
    }
}

/**
 * Full Diagnostics Screen (accessible from Home) with per-call timeline,
 * Direct vs. TURN & network stats, source filters, and Export Diagnostics share sheet.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiagnosticsScreen(
    callSessions: List<CallSessionEntity>,
    events: List<SharedDiagnosticEvent>,
    activeCallId: String?,
    onBuildMergedExportReport: suspend (String?) -> String,
    onNavigateBack: () -> Unit
) {
    BackHandler(onBack = onNavigateBack)

    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing,
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.action_diagnostics)) },
                navigationIcon = {
                    IconButton(
                        onClick = onNavigateBack,
                        modifier = Modifier.testTag("diagnostics_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back to Home"
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        }
    ) { innerPadding ->
        Box(
            contentAlignment = Alignment.TopCenter,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            DiagnosticsTimelineContent(
                callSessions = callSessions,
                events = events,
                initialSelectedCallId = activeCallId,
                onBuildMergedExportReport = onBuildMergedExportReport,
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 720.dp)
                    .padding(horizontal = 16.dp)
            )
        }
    }
}

/**
 * In-Call Diagnostics Modal Sheet (opens over an active call without interrupting audio or video!).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InCallDiagnosticsSheet(
    callSessions: List<CallSessionEntity>,
    events: List<SharedDiagnosticEvent>,
    activeCallId: String?,
    onBuildMergedExportReport: suspend (String?) -> String,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        DiagnosticsTimelineContent(
            callSessions = callSessions,
            events = events,
            initialSelectedCallId = activeCallId,
            onBuildMergedExportReport = onBuildMergedExportReport,
            modifier = Modifier
                .fillMaxWidth()
                .height(540.dp)
                .padding(horizontal = 16.dp)
        )
    }
}

@Composable
fun DiagnosticsTimelineContent(
    callSessions: List<CallSessionEntity>,
    events: List<SharedDiagnosticEvent>,
    initialSelectedCallId: String?,
    onBuildMergedExportReport: suspend (String?) -> String,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var selectedCallId by remember(initialSelectedCallId) { mutableStateOf(initialSelectedCallId) }
    var sourceFilter by remember { mutableStateOf("ALL") }
    var isExporting by remember { mutableStateOf(false) }

    val filteredEvents = remember(events, selectedCallId, sourceFilter) {
        events
            .filter { ev ->
                val matchesCall = selectedCallId == null || ev.callId == selectedCallId
                val matchesSource = when (sourceFilter) {
                    "ERRORS" -> ev.severity == DiagSeverity.ERROR || ev.severity == DiagSeverity.WARN
                    "ALL" -> true
                    else -> ev.source.name == sourceFilter
                }
                matchesCall && matchesSource
            }
            .sortedByDescending { it.normalizedTimestampMs }
    }

    val selectedSession = remember(callSessions, selectedCallId) {
        callSessions.firstOrNull { it.callId == selectedCallId } ?: callSessions.firstOrNull()
    }

    Column(modifier = modifier) {
        // Export Merged Redacted Timeline CTA
        Button(
            onClick = {
                scope.launch {
                    isExporting = true
                    val reportText = onBuildMergedExportReport(selectedCallId)
                    isExporting = false
                    shareSanitizedDiagnosticsReport(context, selectedCallId, reportText)
                }
            },
            enabled = !isExporting,
            modifier = Modifier
                .fillMaxWidth()
                .height(50.dp)
                .testTag("export_diagnostics_button")
        ) {
            Icon(
                imageVector = Icons.Filled.Share,
                contentDescription = stringResource(R.string.action_export_diagnostics),
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                if (isExporting) "Merging & Redacting Timeline…"
                else stringResource(R.string.action_export_diagnostics)
            )
        }

        Spacer(modifier = Modifier.height(10.dp))

        // Call Session Selector Chips
        if (callSessions.isNotEmpty()) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
            ) {
                FilterChip(
                    selected = selectedCallId == null,
                    onClick = { selectedCallId = null },
                    label = { Text("All & Pre-Call") },
                    modifier = Modifier.height(48.dp)
                )
                callSessions.take(8).forEach { session ->
                    FilterChip(
                        selected = selectedCallId == session.callId,
                        onClick = { selectedCallId = session.callId },
                        label = { Text(session.callId.takeLast(12)) },
                        modifier = Modifier.height(48.dp)
                    )
                }
            }
        }

        // Source Filter Chips (ALL / ANDROID / PWA / VPS / ERRORS)
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
        ) {
            listOf("ALL", "ANDROID", "PWA", "VPS", "ERRORS").forEach { chip ->
                FilterChip(
                    selected = sourceFilter == chip,
                    onClick = { sourceFilter = chip },
                    label = { Text(chip) },
                    modifier = Modifier.height(48.dp)
                )
            }
        }

        // Direct vs TURN & Network Stats Summary Card
        if (selectedSession != null) {
            Spacer(modifier = Modifier.height(8.dp))
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Text(
                        text = "Call ID: ${selectedSession.callId}",
                        fontFamily = MonoFontFamily,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Route: ${selectedSession.routeType} · RTT: ${selectedSession.avgRttMs ?: "-"} ms · Peak Loss: ${selectedSession.peakPacketLossPct ?: 0f}% · Rejoins: ${selectedSession.rejoinCount}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        if (filteredEvents.isEmpty()) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            ) {
                Text(
                    text = "No diagnostic events recorded for this filter yet.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            val timeFormat = remember { SimpleDateFormat("HH:mm:ss.SSS", Locale.US) }
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .testTag("diagnostics_timeline_list")
            ) {
                items(filteredEvents, key = { it.eventId }) { ev ->
                    DiagnosticEventRowCard(event = ev, timeFormat = timeFormat)
                }
            }
        }
    }
}

@Composable
private fun DiagnosticEventRowCard(
    event: SharedDiagnosticEvent,
    timeFormat: SimpleDateFormat
) {
    val badgeColor = when (event.severity) {
        DiagSeverity.ERROR -> MaterialTheme.colorScheme.error
        DiagSeverity.WARN -> MaterialTheme.colorScheme.primary
        DiagSeverity.RECOVERY -> MaterialTheme.colorScheme.tertiary
        DiagSeverity.INFO -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer
        ),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = "[${event.source.name}] [${event.severity.name}] ${event.category.name}",
                    fontFamily = MonoFontFamily,
                    style = MaterialTheme.typography.labelSmall,
                    color = badgeColor
                )
                Text(
                    text = timeFormat.format(Date(event.normalizedTimestampMs)),
                    fontFamily = MonoFontFamily,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = buildString {
                    append("op=${event.operation}")
                    event.errorCode?.let { append(" · code=$it") }
                    if (event.retryOutcome.name != "NONE") {
                        append(" · retry=${event.retryOutcome.name}")
                    }
                },
                fontFamily = MonoFontFamily,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            if (event.sanitizedCause.isNotBlank()) {
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = event.sanitizedCause,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            val corr = listOfNotNull(
                event.callId?.let { "callId=$it" },
                event.requestId?.let { "reqId=$it" }
            ).joinToString(" · ")
            if (corr.isNotBlank()) {
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = corr,
                    fontFamily = MonoFontFamily,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.outline
                )
            }
        }
    }
}

private fun shareSanitizedDiagnosticsReport(
    context: Context,
    callId: String?,
    reportText: String
) {
    val shareIntent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(
            Intent.EXTRA_SUBJECT,
            "Watch Together Diagnostics (${callId ?: "Recent Session"})"
        )
        putExtra(Intent.EXTRA_TEXT, reportText)
    }
    context.startActivity(
        Intent.createChooser(shareIntent, "Export Redacted Diagnostics Report")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    )
}
