package com.example.data.local

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.model.LocalAudioMixState
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.watchTogetherDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "watch_together_prefs"
)

data class StoredPairingConfig(
    val vpsBaseUrl: String = PreferencesManager.DEFAULT_VPS_URL,
    val deviceId: String = "",
    val displayName: String = "Android Partner",
    val pairId: String = "",
    val pairToken: String = "",
    val role: String = "PARTICIPANT_A",
    val partnerName: String = "",
    val partnerPlatform: String = "PWA",
    val allowSelfSignedTls: Boolean = true,
    val pinnedTlsCertSha256: String = "",
    val pinnedTlsHost: String = ""
) {
    val isVpsConfigured: Boolean
        get() = vpsBaseUrl.isNotBlank()

    val isPaired: Boolean
        get() = pairToken.isNotBlank() && pairId.isNotBlank()
}

class PreferencesManager(private val context: Context) {

    private object Keys {
        val VPS_BASE_URL = stringPreferencesKey("vps_base_url")
        val DEVICE_ID = stringPreferencesKey("device_id")
        val DISPLAY_NAME = stringPreferencesKey("display_name")
        val PAIR_ID = stringPreferencesKey("pair_id")
        val PAIR_TOKEN = stringPreferencesKey("pair_token")
        val ROLE = stringPreferencesKey("role")
        val PARTNER_NAME = stringPreferencesKey("partner_name")
        val PARTNER_PLATFORM = stringPreferencesKey("partner_platform")

        val CALL_VOICE_VOL = floatPreferencesKey("call_voice_vol")
        val CALL_VOICE_MUTED = booleanPreferencesKey("call_voice_muted")
        val MEDIA_VOL = floatPreferencesKey("media_vol")
        val MEDIA_MUTED = booleanPreferencesKey("media_muted")

        val ALLOW_SELF_SIGNED_TLS = booleanPreferencesKey("allow_self_signed_tls")
        val PINNED_TLS_SHA256 = stringPreferencesKey("pinned_tls_sha256")
        val PINNED_TLS_HOST = stringPreferencesKey("pinned_tls_host")
    }

    val pairingConfigFlow: Flow<StoredPairingConfig> = context.watchTogetherDataStore.data.map { prefs ->
        val savedUrl = prefs[Keys.VPS_BASE_URL]?.takeIf { it.isNotBlank() } ?: DEFAULT_VPS_URL
        StoredPairingConfig(
            vpsBaseUrl = savedUrl,
            deviceId = prefs[Keys.DEVICE_ID] ?: UUID.randomUUID().toString().take(16),
            displayName = prefs[Keys.DISPLAY_NAME] ?: "Android Partner",
            pairId = prefs[Keys.PAIR_ID].orEmpty(),
            pairToken = prefs[Keys.PAIR_TOKEN].orEmpty(),
            role = prefs[Keys.ROLE] ?: "PARTICIPANT_A",
            partnerName = prefs[Keys.PARTNER_NAME].orEmpty(),
            partnerPlatform = prefs[Keys.PARTNER_PLATFORM] ?: "PWA",
            allowSelfSignedTls = prefs[Keys.ALLOW_SELF_SIGNED_TLS] ?: true,
            pinnedTlsCertSha256 = prefs[Keys.PINNED_TLS_SHA256].orEmpty(),
            pinnedTlsHost = prefs[Keys.PINNED_TLS_HOST].orEmpty()
        )
    }

    val audioMixFlow: Flow<LocalAudioMixState> = context.watchTogetherDataStore.data.map { prefs ->
        LocalAudioMixState(
            callVoiceVolume = prefs[Keys.CALL_VOICE_VOL] ?: 1.0f,
            isCallVoiceMuted = prefs[Keys.CALL_VOICE_MUTED] ?: false,
            mediaVolume = prefs[Keys.MEDIA_VOL] ?: 1.0f,
            isMediaMuted = prefs[Keys.MEDIA_MUTED] ?: false
        )
    }

    suspend fun saveVpsUrlAndName(vpsUrl: String, displayName: String) {
        val normalized = normalizeVpsUrl(vpsUrl)
        val nextHost = com.example.data.network.VpsTlsPolicyController.extractHost(normalized)
        context.watchTogetherDataStore.edit { prefs ->
            val prevHost = prefs[Keys.PINNED_TLS_HOST].orEmpty()
            if (prevHost.isNotBlank() && !prevHost.equals(nextHost, ignoreCase = true)) {
                prefs.remove(Keys.PINNED_TLS_SHA256)
                prefs.remove(Keys.PINNED_TLS_HOST)
            }
            prefs[Keys.VPS_BASE_URL] = normalized
            if (displayName.isNotBlank()) {
                prefs[Keys.DISPLAY_NAME] = displayName.trim().take(32)
            }
            if (prefs[Keys.DEVICE_ID].isNullOrBlank()) {
                prefs[Keys.DEVICE_ID] = "and_${UUID.randomUUID().toString().replace("-", "").take(12)}"
            }
        }
    }

    suspend fun setAllowSelfSignedTls(allow: Boolean) {
        context.watchTogetherDataStore.edit { prefs ->
            prefs[Keys.ALLOW_SELF_SIGNED_TLS] = allow
        }
    }

    suspend fun savePinnedTlsCertificate(host: String, sha256Fingerprint: String) {
        context.watchTogetherDataStore.edit { prefs ->
            prefs[Keys.PINNED_TLS_HOST] = host
            prefs[Keys.PINNED_TLS_SHA256] = sha256Fingerprint
        }
    }

    suspend fun clearPinnedTlsCertificate() {
        context.watchTogetherDataStore.edit { prefs ->
            prefs.remove(Keys.PINNED_TLS_SHA256)
            prefs.remove(Keys.PINNED_TLS_HOST)
        }
    }

    suspend fun savePairingCredentials(
        pairId: String,
        pairToken: String,
        role: String,
        partnerName: String = "",
        partnerPlatform: String = "PWA"
    ) {
        context.watchTogetherDataStore.edit { prefs ->
            prefs[Keys.PAIR_ID] = pairId
            prefs[Keys.PAIR_TOKEN] = pairToken
            prefs[Keys.ROLE] = role
            if (partnerName.isNotBlank()) prefs[Keys.PARTNER_NAME] = partnerName
            if (partnerPlatform.isNotBlank()) prefs[Keys.PARTNER_PLATFORM] = partnerPlatform
        }
    }

    suspend fun updatePartnerMetadata(partnerName: String, partnerPlatform: String) {
        context.watchTogetherDataStore.edit { prefs ->
            if (partnerName.isNotBlank()) prefs[Keys.PARTNER_NAME] = partnerName
            if (partnerPlatform.isNotBlank()) prefs[Keys.PARTNER_PLATFORM] = partnerPlatform
        }
    }

    suspend fun unpairDevice() {
        context.watchTogetherDataStore.edit { prefs ->
            prefs.remove(Keys.PAIR_ID)
            prefs.remove(Keys.PAIR_TOKEN)
            prefs.remove(Keys.PARTNER_NAME)
        }
    }

    suspend fun saveLocalAudioMix(mix: LocalAudioMixState) {
        context.watchTogetherDataStore.edit { prefs ->
            prefs[Keys.CALL_VOICE_VOL] = mix.callVoiceVolume.coerceIn(0f, 1f)
            prefs[Keys.CALL_VOICE_MUTED] = mix.isCallVoiceMuted
            prefs[Keys.MEDIA_VOL] = mix.mediaVolume.coerceIn(0f, 1f)
            prefs[Keys.MEDIA_MUTED] = mix.isMediaMuted
        }
    }

    companion object {
        const val DEFAULT_VPS_URL = "https://watch-together-ai.132-226-187-22.sslip.io"

        fun normalizeVpsUrl(raw: String): String {
            val trimmed = raw.trim().trimEnd('/')
            if (trimmed.isBlank()) return ""
            return if (trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true)
            ) {
                trimmed
            } else {
                "https://$trimmed"
            }
        }
    }
}
