package com.example.ui.sheets

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Hearing
import androidx.compose.material.icons.filled.LinkOff
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material.icons.filled.ScreenShare
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.data.local.StoredPairingConfig
import com.example.model.AudioOutputRoute
import com.example.model.LocalAudioMixState
import com.example.model.UploadUiState
import com.example.ui.theme.MonoFontFamily
import com.example.util.QrCodeGenerator

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PairingAndVpsSheet(
    pairingConfig: StoredPairingConfig,
    generatedPairCode: String?,
    feedbackMessage: String?,
    isBusy: Boolean,
    onSaveVpsSettings: (String, String) -> Unit,
    onToggleAllowSelfSignedTls: (Boolean) -> Unit,
    onResetPinnedTlsCert: () -> Unit,
    onGeneratePairCode: (String, String) -> Unit,
    onJoinPairCode: (String, String, String) -> Unit,
    onUnpair: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var vpsUrlInput by remember(pairingConfig.vpsBaseUrl) { mutableStateOf(pairingConfig.vpsBaseUrl) }
    var displayNameInput by remember(pairingConfig.displayName) { mutableStateOf(pairingConfig.displayName) }
    var joinCodeInput by remember { mutableStateOf("") }

    val pwaPairUrl = remember(vpsUrlInput, generatedPairCode) {
        val base = vpsUrlInput.trim().trimEnd('/')
        if (base.isNotBlank() && !generatedPairCode.isNullOrBlank()) {
            val normalized = if (base.startsWith("http")) base else "https://$base"
            "$normalized/?pair=$generatedPairCode"
        } else {
            ""
        }
    }
    val qrBitmap = remember(pwaPairUrl) { QrCodeGenerator.generateQrBitmap(pwaPairUrl) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp)
                .padding(bottom = 28.dp)
        ) {
            Text(
                text = stringResource(R.string.pairing_title),
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = stringResource(R.string.pairing_pwa_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(16.dp))

            OutlinedTextField(
                value = vpsUrlInput,
                onValueChange = { vpsUrlInput = it },
                label = { Text("Oracle VPS Server URL (sslip.io or domain)") },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("vps_url_input")
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val isHttpOnly = vpsUrlInput.trim().startsWith("http://", ignoreCase = true)
                FilterChip(
                    selected = !isHttpOnly,
                    onClick = {
                        val stripped = vpsUrlInput.trim()
                            .removePrefix("https://")
                            .removePrefix("http://")
                            .removePrefix("HTTPS://")
                            .removePrefix("HTTP://")
                        vpsUrlInput = "https://$stripped"
                    },
                    label = { Text("https:// (TLS)") },
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("scheme_https_chip")
                )
                FilterChip(
                    selected = isHttpOnly,
                    onClick = {
                        val stripped = vpsUrlInput.trim()
                            .removePrefix("https://")
                            .removePrefix("http://")
                            .removePrefix("HTTPS://")
                            .removePrefix("HTTP://")
                        vpsUrlInput = "http://$stripped"
                    },
                    label = { Text("http:// (No TLS)") },
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("scheme_http_chip")
                )
            }

            Spacer(modifier = Modifier.height(10.dp))
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainer
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Lock,
                                contentDescription = "TLS certificate pinning",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Column {
                                Text(
                                    text = "Trust Self-Signed / sslip.io Certificate",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = "Pins SHA-256 fingerprint on first connect when sslip.io uses a proxy/self-signed cert",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Switch(
                            checked = pairingConfig.allowSelfSignedTls,
                            onCheckedChange = onToggleAllowSelfSignedTls,
                            modifier = Modifier.testTag("self_signed_tls_switch")
                        )
                    }

                    if (pairingConfig.pinnedTlsCertSha256.isNotBlank()) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = "Pinned SHA-256: ${pairingConfig.pinnedTlsCertSha256.take(35)}…",
                            fontFamily = MonoFontFamily,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.tertiary
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        OutlinedButton(
                            onClick = onResetPinnedTlsCert,
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("reset_tls_pin_button")
                        ) {
                            Text("Reset Certificate Pin")
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))
            OutlinedTextField(
                value = displayNameInput,
                onValueChange = { displayNameInput = it },
                label = { Text("Your Display Name") },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("display_name_input")
            )
            Spacer(modifier = Modifier.height(12.dp))

            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                OutlinedButton(
                    onClick = { onSaveVpsSettings(vpsUrlInput, displayNameInput) },
                    enabled = !isBusy,
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("save_vps_url_button")
                ) {
                    Text("Test & Save VPS")
                }
                Button(
                    onClick = { onGeneratePairCode(vpsUrlInput, displayNameInput) },
                    enabled = !isBusy,
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("generate_pair_code_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.QrCode2,
                        contentDescription = "Generate pairing QR code",
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Create Code")
                }
            }

            if (!generatedPairCode.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(16.dp))
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp)
                    ) {
                        Text(
                            text = "ONE-TIME 6-DIGIT PAIR CODE",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = generatedPairCode,
                            fontFamily = MonoFontFamily,
                            fontSize = 32.sp,
                            color = MaterialTheme.colorScheme.primary,
                            letterSpacing = 6.sp,
                            modifier = Modifier.testTag("generated_pair_code_text")
                        )
                        if (qrBitmap != null) {
                            Spacer(modifier = Modifier.height(12.dp))
                            Image(
                                bitmap = qrBitmap,
                                contentDescription = "QR code to open and pair Companion PWA",
                                modifier = Modifier
                                    .size(184.dp)
                                    .clip(RoundedCornerShape(14.dp))
                            )
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                        OutlinedButton(
                            onClick = {
                                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                                    type = "text/plain"
                                    putExtra(
                                        Intent.EXTRA_TEXT,
                                        "Pair once on Watch Together (opens Companion PWA in browser — no app install needed): $pwaPairUrl"
                                    )
                                }
                                context.startActivity(Intent.createChooser(sendIntent, "Share One-Time PWA Pair Link"))
                            },
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("share_pwa_pair_link_button")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Share,
                                contentDescription = "Share Companion PWA setup link",
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Send One-Time PWA Setup Link")
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(18.dp))
            Text(
                text = "Or Enter Partner’s 6-Digit Code",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                OutlinedTextField(
                    value = joinCodeInput,
                    onValueChange = { joinCodeInput = it.filter { ch -> ch.isDigit() }.take(6) },
                    label = { Text("6-Digit Code") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier
                        .weight(1f)
                        .testTag("join_pair_code_input")
                )
                Button(
                    onClick = { onJoinPairCode(vpsUrlInput, displayNameInput, joinCodeInput) },
                    enabled = !isBusy && joinCodeInput.length == 6,
                    modifier = Modifier
                        .height(54.dp)
                        .testTag("join_pair_code_button")
                ) {
                    Text("Pair")
                }
            }

            if (!feedbackMessage.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = feedbackMessage,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            if (pairingConfig.isPaired) {
                Spacer(modifier = Modifier.height(18.dp))
                OutlinedButton(
                    onClick = onUnpair,
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = MaterialTheme.colorScheme.error
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("unpair_device_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.LinkOff,
                        contentDescription = "Unpair device",
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Unpair Current Partner")
                }
            }
        }
    }
}

/**
 * In-Call Share Menu Bottom Sheet:
 * Strictly provides ONLY:
 * 1. Share Entire Phone Screen
 * 2. Play Video from VPS
 * (All legacy local-MP4 share options are removed per requirements.)
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InCallShareSheet(
    onShareEntirePhoneScreen: () -> Unit,
    onPlayVideoFromVps: () -> Unit,
    onDismiss: () -> Unit
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 8.dp)
                .padding(bottom = 28.dp)
        ) {
            Text(
                text = stringResource(R.string.share_menu_title),
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "Both cameras and microphones remain active while sharing.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(18.dp))

            Card(
                onClick = onShareEntirePhoneScreen,
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("share_option_entire_phone_screen")
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(18.dp)
                ) {
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.primaryContainer,
                        modifier = Modifier.size(48.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Filled.ScreenShare,
                                contentDescription = stringResource(R.string.share_entire_phone_screen),
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                    Spacer(modifier = Modifier.width(16.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.share_entire_phone_screen),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = stringResource(R.string.share_entire_phone_screen_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            Card(
                onClick = onPlayVideoFromVps,
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("share_option_play_video_from_vps")
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(18.dp)
                ) {
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        modifier = Modifier.size(48.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Filled.Movie,
                                contentDescription = stringResource(R.string.share_play_video_from_vps),
                                tint = MaterialTheme.colorScheme.secondary
                            )
                        }
                    }
                    Spacer(modifier = Modifier.width(16.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.share_play_video_from_vps),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = stringResource(R.string.share_play_video_from_vps_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

/**
 * Independent Local Audio Controls Bottom Sheet:
 * - Call Voice: partner's spoken voice on your phone
 * - Media Volume: shared movie or screen audio on your phone
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun IndependentAudioMixerSheet(
    audioMix: LocalAudioMixState,
    onCallVoiceVolumeChange: (Float) -> Unit,
    onToggleCallVoiceMute: () -> Unit,
    onMediaVolumeChange: (Float) -> Unit,
    onToggleMediaMute: () -> Unit,
    onOutputRouteChange: (AudioOutputRoute) -> Unit,
    onDismiss: () -> Unit
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 8.dp)
                .padding(bottom = 28.dp)
        ) {
            Text(
                text = stringResource(R.string.audio_mixer_title),
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Controls only what you hear on your phone. Changing or muting media never affects the other person or your microphone.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(18.dp))

            // 1. Call Voice Control
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainer
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "${stringResource(R.string.audio_call_voice)} (${(audioMix.effectiveVoiceGain * 100).toInt()}%)",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = stringResource(R.string.audio_call_voice_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        OutlinedButton(
                            onClick = onToggleCallVoiceMute,
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("mute_call_voice_button")
                        ) {
                            Icon(
                                imageVector = if (audioMix.isCallVoiceMuted) Icons.Filled.VolumeOff else Icons.Filled.VolumeUp,
                                contentDescription = "Toggle partner voice mute",
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(if (audioMix.isCallVoiceMuted) "Unmute" else "Mute")
                        }
                    }
                    Slider(
                        value = audioMix.callVoiceVolume,
                        onValueChange = onCallVoiceVolumeChange,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("call_voice_volume_slider")
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            // 2. Media Volume Control
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainer
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "${stringResource(R.string.audio_media_volume)} (${(audioMix.effectiveMediaGain * 100).toInt()}%)",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = stringResource(R.string.audio_media_volume_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        OutlinedButton(
                            onClick = onToggleMediaMute,
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("mute_media_volume_button")
                        ) {
                            Icon(
                                imageVector = if (audioMix.isMediaMuted) Icons.Filled.VolumeOff else Icons.Filled.VolumeUp,
                                contentDescription = "Toggle shared media mute",
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(if (audioMix.isMediaMuted) "Unmute" else "Mute")
                        }
                    }
                    Slider(
                        value = audioMix.mediaVolume,
                        onValueChange = onMediaVolumeChange,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("media_volume_slider")
                    )
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                AudioOutputRoute.entries.forEach { route ->
                    FilterChip(
                        selected = audioMix.outputRoute == route,
                        onClick = { onOutputRouteChange(route) },
                        label = { Text(route.label) },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Filled.Hearing,
                                contentDescription = route.label,
                                modifier = Modifier.size(18.dp)
                            )
                        },
                        modifier = Modifier.height(48.dp)
                    )
                }
            }
        }
    }
}

/**
 * Password-protected VPS Video Upload Sheet using Android's zero-permission system document picker.
 * The upload password is wiped from UI memory immediately on upload or dismissal.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UploadVideoSheet(
    uploadState: UploadUiState,
    isPairedWithVps: Boolean,
    onStartUpload: (Uri, String) -> Unit,
    onCancelUpload: () -> Unit,
    onDismiss: () -> Unit
) {
    var selectedVideoUri by remember { mutableStateOf<Uri?>(null) }
    var transientPassword by remember { mutableStateOf("") }

    // Zero-permission Android system document picker (Google Play policy compliant!)
    val videoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            selectedVideoUri = uri
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            transientPassword = ""
        }
    }

    ModalBottomSheet(
        onDismissRequest = {
            transientPassword = ""
            onDismiss()
        },
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 8.dp)
                .padding(bottom = 28.dp)
        ) {
            Text(
                text = stringResource(R.string.action_upload_video),
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = stringResource(R.string.upload_password_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(16.dp))

            OutlinedButton(
                onClick = { videoPickerLauncher.launch(arrayOf("video/*")) },
                enabled = uploadState !is UploadUiState.Uploading,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp)
                    .testTag("select_video_to_upload_button")
            ) {
                Icon(
                    imageVector = Icons.Filled.CloudUpload,
                    contentDescription = "Choose video file",
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    if (selectedVideoUri != null) "Video Selected — Tap to Change"
                    else "Choose Video from Device"
                )
            }

            Spacer(modifier = Modifier.height(12.dp))

            OutlinedTextField(
                value = transientPassword,
                onValueChange = { transientPassword = it },
                label = { Text(stringResource(R.string.upload_password_label)) },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                enabled = uploadState !is UploadUiState.Uploading,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("vps_upload_password_input")
            )

            Spacer(modifier = Modifier.height(16.dp))

            when (uploadState) {
                is UploadUiState.Uploading -> {
                    LinearProgressIndicator(
                        progress = { uploadState.progressFraction },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "Uploading… ${(uploadState.progressFraction * 100).toInt()}%",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                        OutlinedButton(
                            onClick = onCancelUpload,
                            modifier = Modifier.height(48.dp)
                        ) {
                            Text("Cancel")
                        }
                    }
                }

                is UploadUiState.Success -> {
                    Text(
                        text = "Upload complete! Video (${uploadState.videoId}) is now ready in your VPS Video Library.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.tertiary
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                }

                is UploadUiState.Error -> {
                    Text(
                        text = "Upload failed (${uploadState.errorCode}): ${uploadState.message}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                }

                UploadUiState.Idle -> Unit
            }

            if (uploadState !is UploadUiState.Uploading) {
                Button(
                    onClick = {
                        val uri = selectedVideoUri ?: return@Button
                        val pw = transientPassword
                        transientPassword = "" // Wipe password from UI state immediately
                        onStartUpload(uri, pw)
                    },
                    enabled = isPairedWithVps && selectedVideoUri != null && transientPassword.isNotBlank(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp)
                        .testTag("start_vps_upload_button")
                ) {
                    Text("Upload to Oracle VPS")
                }
            }
        }
    }
}

/**
 * Full-Screen Incoming Call Overlay with Accept and Decline actions.
 */
@Composable
fun IncomingCallOverlay(
    callerName: String,
    callerPlatform: String,
    onAccept: () -> Unit,
    onDecline: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background.copy(alpha = 0.96f))
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Card(
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
            ),
            shape = RoundedCornerShape(28.dp),
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 420.dp)
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(28.dp)
            ) {
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primaryContainer,
                    modifier = Modifier.size(84.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Filled.Call,
                            contentDescription = "Incoming video call",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(38.dp)
                        )
                    }
                }
                Spacer(modifier = Modifier.height(18.dp))
                Text(
                    text = stringResource(R.string.incoming_call_title),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = callerName,
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center
                )
                Text(
                    text = "Calling from $callerPlatform",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(28.dp))

                Row(
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Button(
                        onClick = onDecline,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .height(54.dp)
                            .testTag("decline_call_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.CallEnd,
                            contentDescription = stringResource(R.string.action_decline),
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(stringResource(R.string.action_decline))
                    }

                    Button(
                        onClick = onAccept,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.tertiary,
                            contentColor = MaterialTheme.colorScheme.onTertiary
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .height(54.dp)
                            .testTag("accept_call_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Call,
                            contentDescription = stringResource(R.string.action_accept),
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(stringResource(R.string.action_accept))
                    }
                }
            }
        }
    }
}
