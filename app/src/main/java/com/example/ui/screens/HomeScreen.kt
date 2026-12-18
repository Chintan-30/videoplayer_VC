package com.example.ui.screens

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Analytics
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material.icons.filled.SettingsEthernet
import androidx.compose.material.icons.filled.VideoCall
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.local.StoredPairingConfig
import com.example.model.PartnerInfo

@Composable
fun HomeScreen(
    pairingConfig: StoredPairingConfig,
    isSignalingConnected: Boolean,
    partnerInfo: PartnerInfo?,
    rejoinableCallId: String?,
    onOpenPairingSheet: () -> Unit,
    onStartDirectVideoCall: () -> Unit,
    onRejoinActiveCall: (String) -> Unit,
    onOpenVpsLibrary: () -> Unit,
    onOpenUploadVideo: () -> Unit,
    onOpenDiagnostics: () -> Unit
) {
    val bgGlow = Brush.radialGradient(
        colors = listOf(
            MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
            MaterialTheme.colorScheme.background
        )
    )

    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing,
        containerColor = MaterialTheme.colorScheme.background
    ) { innerPadding ->
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .background(bgGlow)
                .padding(innerPadding)
        ) {
            val isExpandedScreen = maxWidth >= 700.dp

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 14.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = if (isExpandedScreen) 860.dp else 580.dp)
                ) {
                    // Top Header + VPS Status Pill
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.app_name),
                                style = MaterialTheme.typography.headlineMedium,
                                color = MaterialTheme.colorScheme.onBackground
                            )
                            Text(
                                text = stringResource(R.string.tagline_private_cinema),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        Surface(
                            onClick = onOpenPairingSheet,
                            shape = RoundedCornerShape(999.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier.testTag("vps_settings_button")
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(8.dp)
                                        .clip(CircleShape)
                                        .background(
                                            when {
                                                isSignalingConnected -> MaterialTheme.colorScheme.tertiary
                                                pairingConfig.isVpsConfigured -> MaterialTheme.colorScheme.primary
                                                else -> MaterialTheme.colorScheme.outline
                                            }
                                        )
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = when {
                                        isSignalingConnected -> stringResource(R.string.status_vps_connected)
                                        pairingConfig.isVpsConfigured -> stringResource(R.string.status_vps_disconnected)
                                        else -> stringResource(R.string.status_vps_not_configured)
                                    },
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Icon(
                                    imageVector = Icons.Filled.SettingsEthernet,
                                    contentDescription = stringResource(R.string.action_vps_settings),
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(18.dp))

                    // Cinema Hero Banner Card
                    Card(
                        shape = RoundedCornerShape(24.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainer
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(168.dp)
                        ) {
                            Image(
                                painter = painterResource(id = R.drawable.img_cinema_hero_1797514754222),
                                contentDescription = "Watch Together private cinema lounge",
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize()
                            )
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .background(
                                        Brush.verticalGradient(
                                            colors = listOf(
                                                MaterialTheme.colorScheme.background.copy(alpha = 0.2f),
                                                MaterialTheme.colorScheme.background.copy(alpha = 0.88f)
                                            )
                                        )
                                    )
                            )
                            Column(
                                modifier = Modifier
                                    .align(Alignment.BottomStart)
                                    .padding(18.dp)
                            ) {
                                Text(
                                    text = "ANDROID + COMPANION PWA",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = "Pair once. Call directly. Watch in sync.",
                                    style = MaterialTheme.typography.titleLarge,
                                    color = MaterialTheme.colorScheme.onBackground
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(16.dp))

                    // Partner Presence & Direct Calling Hero Card
                    PartnerCallingCard(
                        pairingConfig = pairingConfig,
                        partnerInfo = partnerInfo,
                        isSignalingConnected = isSignalingConnected,
                        rejoinableCallId = rejoinableCallId,
                        onOpenPairingSheet = onOpenPairingSheet,
                        onStartDirectVideoCall = onStartDirectVideoCall,
                        onRejoinActiveCall = onRejoinActiveCall
                    )

                    Spacer(modifier = Modifier.height(18.dp))

                    // Primary Home Feature Cards: VPS Video Library, Upload Video, Diagnostics
                    if (isExpandedScreen) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            HomeFeatureActionCard(
                                title = stringResource(R.string.action_vps_video_library),
                                subtitle = stringResource(R.string.desc_vps_video_library),
                                icon = Icons.Filled.VideoLibrary,
                                testTag = "home_vps_library_card",
                                onClick = onOpenVpsLibrary,
                                modifier = Modifier.weight(1f)
                            )
                            HomeFeatureActionCard(
                                title = stringResource(R.string.action_upload_video),
                                subtitle = stringResource(R.string.desc_upload_video),
                                icon = Icons.Filled.CloudUpload,
                                testTag = "home_upload_video_card",
                                onClick = onOpenUploadVideo,
                                modifier = Modifier.weight(1f)
                            )
                        }
                        Spacer(modifier = Modifier.height(14.dp))
                        HomeFeatureActionCard(
                            title = stringResource(R.string.action_diagnostics),
                            subtitle = stringResource(R.string.desc_diagnostics),
                            icon = Icons.Filled.Analytics,
                            testTag = "home_diagnostics_card",
                            onClick = onOpenDiagnostics,
                            modifier = Modifier.fillMaxWidth()
                        )
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            HomeFeatureActionCard(
                                title = stringResource(R.string.action_vps_video_library),
                                subtitle = stringResource(R.string.desc_vps_video_library),
                                icon = Icons.Filled.VideoLibrary,
                                testTag = "home_vps_library_card",
                                onClick = onOpenVpsLibrary,
                                modifier = Modifier.fillMaxWidth()
                            )
                            HomeFeatureActionCard(
                                title = stringResource(R.string.action_upload_video),
                                subtitle = stringResource(R.string.desc_upload_video),
                                icon = Icons.Filled.CloudUpload,
                                testTag = "home_upload_video_card",
                                onClick = onOpenUploadVideo,
                                modifier = Modifier.fillMaxWidth()
                            )
                            HomeFeatureActionCard(
                                title = stringResource(R.string.action_diagnostics),
                                subtitle = stringResource(R.string.desc_diagnostics),
                                icon = Icons.Filled.Analytics,
                                testTag = "home_diagnostics_card",
                                onClick = onOpenDiagnostics,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(24.dp))
                }
            }
        }
    }
}

@Composable
private fun PartnerCallingCard(
    pairingConfig: StoredPairingConfig,
    partnerInfo: PartnerInfo?,
    isSignalingConnected: Boolean,
    rejoinableCallId: String?,
    onOpenPairingSheet: () -> Unit,
    onStartDirectVideoCall: () -> Unit,
    onRejoinActiveCall: (String) -> Unit
) {
    Card(
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
        ),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("partner_presence_card")
    ) {
        Column(modifier = Modifier.padding(20.dp)) {
            if (!pairingConfig.isPaired) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.primaryContainer,
                        modifier = Modifier.size(50.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Filled.QrCode2,
                                contentDescription = "Pair two devices once",
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                    Spacer(modifier = Modifier.width(14.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Pair Two Devices Once",
                            style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "Connect with a second Android phone or Companion PWA browser—no links needed after pairing.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Spacer(modifier = Modifier.height(16.dp))
                Button(
                    onClick = onOpenPairingSheet,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp)
                        .testTag("pair_device_primary_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Link,
                        contentDescription = stringResource(R.string.action_pair_device),
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.action_pair_device))
                }
            } else {
                val isPartnerOnline = partnerInfo?.online == true && isSignalingConnected
                val partnerDisplayName = partnerInfo?.displayName?.ifBlank { null }
                    ?: pairingConfig.partnerName.ifBlank { "Waiting for Partner to Join…" }
                val partnerPlatform = partnerInfo?.platform ?: pairingConfig.partnerPlatform

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = partnerDisplayName,
                            style = MaterialTheme.typography.headlineSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "Paired Device · $partnerPlatform",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    // Explicit Online / Offline Badge
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = if (isPartnerOnline) {
                            MaterialTheme.colorScheme.tertiaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceContainer
                        },
                        modifier = Modifier.testTag("partner_online_status_badge")
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(9.dp)
                                    .clip(CircleShape)
                                    .background(
                                        if (isPartnerOnline) MaterialTheme.colorScheme.tertiary
                                        else MaterialTheme.colorScheme.outline
                                    )
                            )
                            Spacer(modifier = Modifier.width(7.dp))
                            Text(
                                text = if (isPartnerOnline) {
                                    stringResource(R.string.status_online)
                                } else {
                                    stringResource(R.string.status_offline)
                                },
                                style = MaterialTheme.typography.labelLarge,
                                color = if (isPartnerOnline) {
                                    MaterialTheme.colorScheme.tertiary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(18.dp))

                Button(
                    onClick = onStartDirectVideoCall,
                    enabled = isPartnerOnline,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp)
                        .testTag("video_call_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.VideoCall,
                        contentDescription = stringResource(R.string.action_video_call),
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Text(
                        text = if (isPartnerOnline) {
                            stringResource(R.string.action_video_call)
                        } else {
                            "Video Call (Partner Offline)"
                        },
                        style = MaterialTheme.typography.titleMedium
                    )
                }

                if (!rejoinableCallId.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(10.dp))
                    OutlinedButton(
                        onClick = { onRejoinActiveCall(rejoinableCallId) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(50.dp)
                            .testTag("rejoin_active_call_button")
                    ) {
                        Text("Rejoin Ongoing Call & Resume Playback")
                    }
                }
            }
        }
    }
}

@Composable
private fun HomeFeatureActionCard(
    title: String,
    subtitle: String,
    icon: ImageVector,
    testTag: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Card(
        onClick = onClick,
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer
        ),
        modifier = modifier.testTag(testTag)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(18.dp)
        ) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier.size(48.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = icon,
                        contentDescription = title,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(24.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.width(16.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            Icon(
                imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                contentDescription = "Open $title",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}
