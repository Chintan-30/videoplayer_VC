package com.example.rtc

import com.example.data.repository.DiagnosticsRepository
import com.example.diagnostics.DiagnosticsSanitizer
import com.example.model.CorrelationIds
import com.example.model.DiagCategory
import com.example.model.DiagSeverity
import com.example.model.IceServerConfig
import com.example.model.PartnerInfo
import com.example.model.RetryOutcome
import kotlin.math.min
import kotlin.math.pow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject

data class RemoteSharedMediaSnapshot(
    val mode: String, // "SCREEN" or "VPS_VIDEO"
    val sharerRole: String?,
    val hasScreenAudio: Boolean = false,
    val videoId: String? = null,
    val videoTitle: String? = null,
    val isPlaying: Boolean = true,
    val positionMs: Long = 0L
)

sealed interface SignalingEvent {
    data class PresenceState(
        val partner: PartnerInfo?,
        val activeCallId: String?,
        val sharerRole: String?,
        val sharedMedia: RemoteSharedMediaSnapshot?
    ) : SignalingEvent

    data class PairCompleted(val partner: PartnerInfo) : SignalingEvent

    data class CallRinging(
        val callId: String,
        val partnerOnline: Boolean,
        val iceServers: List<IceServerConfig>
    ) : SignalingEvent

    data class CallIncoming(
        val callId: String,
        val callerName: String,
        val callerPlatform: String,
        val iceServers: List<IceServerConfig>
    ) : SignalingEvent

    data class CallAccepted(val callId: String, val calleeName: String) : SignalingEvent
    data class CallDeclined(val callId: String?) : SignalingEvent

    data class CallRejoinedState(
        val callId: String,
        val iceServers: List<IceServerConfig>,
        val sharerRole: String?,
        val sharedMedia: RemoteSharedMediaSnapshot?
    ) : SignalingEvent

    data class CallPartnerRejoined(val callId: String, val shouldCreateIceRestartOffer: Boolean) : SignalingEvent
    data class CallPartnerReconnecting(val callId: String) : SignalingEvent
    data class CallEnded(val callId: String?, val reason: String?) : SignalingEvent

    data class WebRtcOffer(val callId: String?, val sdp: String) : SignalingEvent
    data class WebRtcAnswer(val callId: String?, val sdp: String) : SignalingEvent
    data class WebRtcIce(
        val callId: String?,
        val sdpMid: String?,
        val sdpMLineIndex: Int,
        val candidate: String
    ) : SignalingEvent

    data class ShareStateUpdated(
        val callId: String?,
        val sharerRole: String?,
        val sharedMedia: RemoteSharedMediaSnapshot?
    ) : SignalingEvent

    data class ShareDenied(val errorCode: String, val message: String) : SignalingEvent

    data class PlaybackSync(
        val callId: String?,
        val action: String,
        val videoId: String,
        val positionMs: Long,
        val isPlaying: Boolean,
        val serverSentAtMs: Long
    ) : SignalingEvent

    data object LibraryUpdated : SignalingEvent
    data object SocketReconnected : SignalingEvent
    data class SocketDisconnected(val errorCode: String) : SignalingEvent
}

class SignalingClient(
    private val okHttpClient: OkHttpClient,
    private val diagnosticsRepository: DiagnosticsRepository,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
) {
    private val _isConnected = MutableStateFlow(false)
    val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

    private val _events = MutableSharedFlow<SignalingEvent>(extraBufferCapacity = 64)
    val events: SharedFlow<SignalingEvent> = _events.asSharedFlow()

    @Volatile
    var serverClockOffsetMs: Long = 0L
        private set

    private var webSocket: WebSocket? = null
    private var currentBaseUrl: String = ""
    private var currentToken: String = ""
    private var shouldStayConnected: Boolean = false
    private var reconnectAttempt: Int = 0
    private var reconnectJob: Job? = null
    private var clockPingJob: Job? = null

    fun connect(baseUrl: String, pairToken: String) {
        if (baseUrl.isBlank() || pairToken.isBlank()) {
            disconnect()
            return
        }
        val normalizedUrl = baseUrl.trimEnd('/')
        if (shouldStayConnected &&
            normalizedUrl == currentBaseUrl &&
            pairToken == currentToken &&
            _isConnected.value
        ) {
            return
        }
        currentBaseUrl = normalizedUrl
        currentToken = pairToken
        shouldStayConnected = true
        reconnectAttempt = 0
        openSocketInternal()
    }

    fun disconnect() {
        shouldStayConnected = false
        reconnectJob?.cancel()
        clockPingJob?.cancel()
        _isConnected.value = false
        try {
            webSocket?.close(1000, "Client closing")
        } catch (ex: Exception) {
            diagnosticsRepository.recordEventAsync(
                category = DiagCategory.CONNECTION,
                severity = DiagSeverity.WARN,
                operation = "signaling.ws_close",
                errorCode = "WS_CLOSE_EXCEPTION",
                cause = DiagnosticsSanitizer.sanitizeThrowable(ex),
                retryOutcome = RetryOutcome.NONE
            )
        }
        webSocket = null
    }

    /**
     * Simulates or triggers an abrupt transport drop (used both on network switching and
     * in acceptance testing) while preserving [shouldStayConnected] for automatic rejoin.
     */
    fun forceTransportDropForRecovery() {
        try {
            webSocket?.cancel()
        } catch (ex: Exception) {
            diagnosticsRepository.recordEventAsync(
                category = DiagCategory.CONNECTION,
                severity = DiagSeverity.WARN,
                operation = "signaling.force_transport_drop",
                errorCode = "WS_CANCEL_ERROR",
                cause = DiagnosticsSanitizer.sanitizeThrowable(ex),
                retryOutcome = RetryOutcome.RETRY_SCHEDULED
            )
        }
    }

    fun sendJson(type: String, builder: JSONObject.() -> Unit = {}): Boolean {
        val ws = webSocket ?: return false
        if (!_isConnected.value) return false
        return try {
            val payload = JSONObject()
                .put("type", type)
                .put("requestId", CorrelationIds.newRequestId())
            payload.builder()
            ws.send(payload.toString())
        } catch (ex: Exception) {
            diagnosticsRepository.recordEventAsync(
                category = DiagCategory.CONNECTION,
                severity = DiagSeverity.ERROR,
                operation = "signaling.ws_send_$type",
                errorCode = "WS_SEND_FAILED",
                cause = DiagnosticsSanitizer.sanitizeThrowable(ex),
                retryOutcome = RetryOutcome.RETRY_SCHEDULED
            )
            false
        }
    }

    private fun openSocketInternal() {
        if (!shouldStayConnected || currentBaseUrl.isBlank() || currentToken.isBlank()) return
        reconnectJob?.cancel()
        try {
            webSocket?.cancel()
        } catch (_: Exception) {
        }

        val wsSchemeUrl = when {
            currentBaseUrl.startsWith("https://", ignoreCase = true) ->
                "wss://" + currentBaseUrl.removePrefix("https://").removePrefix("HTTPS://")
            currentBaseUrl.startsWith("http://", ignoreCase = true) ->
                "ws://" + currentBaseUrl.removePrefix("http://").removePrefix("HTTP://")
            else -> "wss://$currentBaseUrl"
        }
        val reqId = CorrelationIds.newRequestId()
        val fullWsUrl = "$wsSchemeUrl/ws?token=$currentToken&requestId=$reqId"

        val request = try {
            Request.Builder()
                .url(fullWsUrl)
                .header("X-Request-Id", reqId)
                .build()
        } catch (urlErr: Exception) {
            diagnosticsRepository.recordEventAsync(
                category = DiagCategory.CONNECTION,
                severity = DiagSeverity.ERROR,
                operation = "signaling.ws_build_url",
                requestId = reqId,
                errorCode = "INVALID_VPS_WS_URL",
                cause = DiagnosticsSanitizer.sanitizeThrowable(urlErr),
                retryOutcome = RetryOutcome.NOT_RETRYABLE
            )
            return
        }

        webSocket = okHttpClient.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    val wasReconnect = reconnectAttempt > 0
                    reconnectAttempt = 0
                    _isConnected.value = true
                    startClockSyncLoop()
                    diagnosticsRepository.flushOfflineQueueAsync()

                    if (wasReconnect) {
                        diagnosticsRepository.recordEventAsync(
                            category = DiagCategory.CONNECTION,
                            severity = DiagSeverity.RECOVERY,
                            operation = "signaling.ws_reconnected",
                            requestId = reqId,
                            cause = "Signaling connection restored; flushing offline logs",
                            retryOutcome = RetryOutcome.RETRY_SUCCEEDED
                        )
                        _events.tryEmit(SignalingEvent.SocketReconnected)
                    }
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    handleIncomingFrame(text)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    _isConnected.value = false
                    if (code == 4001) {
                        // Auth token rejected — stop infinite retry loop
                        shouldStayConnected = false
                        diagnosticsRepository.recordEventAsync(
                            category = DiagCategory.CONNECTION,
                            severity = DiagSeverity.ERROR,
                            operation = "signaling.ws_auth_rejected",
                            requestId = reqId,
                            errorCode = "WS_AUTH_4001",
                            cause = "VPS rejected pair token; re-pairing required",
                            retryOutcome = RetryOutcome.NOT_RETRYABLE
                        )
                    }
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    _isConnected.value = false
                    if (shouldStayConnected && code != 4000 && code != 1000) {
                        scheduleReconnect("WS_CLOSED_$code", reason)
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    _isConnected.value = false
                    val statusCode = response?.code
                    val classified = com.example.data.network.VpsTlsPolicyController.classifyTransportException(t)
                    val errCode = when {
                        statusCode != null -> "WS_HTTP_$statusCode"
                        classified.isTlsFailure -> "WS_${classified.errorCode}"
                        else -> "WS_NETWORK_DROP"
                    }
                    val cleanCause = if (classified.isTlsFailure) {
                        DiagnosticsSanitizer.redact(classified.userFacingMessage)
                    } else {
                        DiagnosticsSanitizer.sanitizeThrowable(t)
                    }
                    if (shouldStayConnected) {
                        scheduleReconnect(errCode, cleanCause)
                    } else {
                        diagnosticsRepository.recordEventAsync(
                            category = DiagCategory.CONNECTION,
                            severity = DiagSeverity.ERROR,
                            operation = "signaling.ws_connect",
                            requestId = reqId,
                            errorCode = errCode,
                            cause = cleanCause,
                            retryOutcome = RetryOutcome.NOT_RETRYABLE
                        )
                    }
                }
            }
        )
    }

    private fun scheduleReconnect(errorCode: String, cause: String) {
        if (!shouldStayConnected) return
        reconnectAttempt += 1
        val delayMs = min(10_000L, (600.0 * 1.8.pow((reconnectAttempt - 1).coerceAtMost(6))).toLong())

        diagnosticsRepository.recordEventAsync(
            category = DiagCategory.CONNECTION,
            severity = DiagSeverity.WARN,
            operation = "signaling.ws_disconnect",
            errorCode = errorCode,
            cause = "Signaling dropped ($cause); retry #$reconnectAttempt in ${delayMs}ms",
            retryOutcome = RetryOutcome.RETRY_SCHEDULED
        )
        _events.tryEmit(SignalingEvent.SocketDisconnected(errorCode))

        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            delay(delayMs)
            if (shouldStayConnected) {
                openSocketInternal()
            }
        }
    }

    private fun startClockSyncLoop() {
        clockPingJob?.cancel()
        clockPingJob = scope.launch {
            while (isActive && _isConnected.value) {
                sendJson("clock:ping") {
                    put("clientSentAtMs", System.currentTimeMillis())
                }
                delay(25_000L)
            }
        }
    }

    private fun handleIncomingFrame(rawText: String) {
        val json = try {
            JSONObject(rawText)
        } catch (parseErr: Exception) {
            diagnosticsRepository.recordEventAsync(
                category = DiagCategory.CONNECTION,
                severity = DiagSeverity.WARN,
                operation = "signaling.ws_frame_parse",
                errorCode = "WS_JSON_PARSE_ERROR",
                cause = DiagnosticsSanitizer.sanitizeThrowable(parseErr),
                retryOutcome = RetryOutcome.NONE
            )
            return
        }

        when (json.optString("type")) {
            "clock:pong" -> {
                val sent = json.optLong("clientSentAtMs", 0L)
                val serverTime = json.optLong("serverTimeMs", 0L)
                if (sent > 0L && serverTime > 0L) {
                    val now = System.currentTimeMillis()
                    val midpoint = sent + (now - sent) / 2
                    serverClockOffsetMs = serverTime - midpoint
                }
            }

            "pair:completed" -> {
                val p = json.optJSONObject("partner") ?: return
                _events.tryEmit(
                    SignalingEvent.PairCompleted(
                        PartnerInfo(
                            displayName = p.optString("displayName", "Partner"),
                            platform = p.optString("platform", "PWA"),
                            online = p.optBoolean("online", true)
                        )
                    )
                )
            }

            "presence:state" -> {
                val pObj = json.optJSONObject("partner")
                val callObj = json.optJSONObject("activeCall")
                _events.tryEmit(
                    SignalingEvent.PresenceState(
                        partner = pObj?.let {
                            PartnerInfo(
                                displayName = it.optString("displayName", "Partner"),
                                platform = it.optString("platform", "PWA"),
                                online = it.optBoolean("online", false)
                            )
                        },
                        activeCallId = callObj?.optString("callId")?.ifBlank { null },
                        sharerRole = callObj?.optString("sharerRole")?.takeIf { it.isNotBlank() && it != "null" },
                        sharedMedia = parseSharedMedia(callObj?.optJSONObject("sharedMedia"))
                    )
                )
            }

            "call:ringing" -> {
                _events.tryEmit(
                    SignalingEvent.CallRinging(
                        callId = json.getString("callId"),
                        partnerOnline = json.optBoolean("partnerOnline", false),
                        iceServers = parseIceServers(json.optJSONArray("iceServers"))
                    )
                )
            }

            "call:incoming" -> {
                _events.tryEmit(
                    SignalingEvent.CallIncoming(
                        callId = json.getString("callId"),
                        callerName = json.optString("callerName", "Partner"),
                        callerPlatform = json.optString("callerPlatform", "PWA"),
                        iceServers = parseIceServers(json.optJSONArray("iceServers"))
                    )
                )
            }

            "call:accepted" -> {
                _events.tryEmit(
                    SignalingEvent.CallAccepted(
                        callId = json.getString("callId"),
                        calleeName = json.optString("calleeName", "Partner")
                    )
                )
            }

            "call:declined" -> {
                _events.tryEmit(SignalingEvent.CallDeclined(json.optString("callId").ifBlank { null }))
            }

            "call:rejoined_state" -> {
                _events.tryEmit(
                    SignalingEvent.CallRejoinedState(
                        callId = json.getString("callId"),
                        iceServers = parseIceServers(json.optJSONArray("iceServers")),
                        sharerRole = json.optString("sharerRole").takeIf { it.isNotBlank() && it != "null" },
                        sharedMedia = parseSharedMedia(json.optJSONObject("sharedMedia"))
                    )
                )
            }

            "call:partner_rejoined" -> {
                _events.tryEmit(
                    SignalingEvent.CallPartnerRejoined(
                        callId = json.getString("callId"),
                        shouldCreateIceRestartOffer = json.optBoolean("shouldCreateIceRestartOffer", true)
                    )
                )
            }

            "call:partner_reconnecting" -> {
                _events.tryEmit(SignalingEvent.CallPartnerReconnecting(json.optString("callId")))
            }

            "call:ended" -> {
                _events.tryEmit(
                    SignalingEvent.CallEnded(
                        callId = json.optString("callId").ifBlank { null },
                        reason = json.optString("reason").ifBlank { null }
                    )
                )
            }

            "webrtc:offer" -> {
                _events.tryEmit(
                    SignalingEvent.WebRtcOffer(
                        callId = json.optString("callId").ifBlank { null },
                        sdp = json.optString("sdp")
                    )
                )
            }

            "webrtc:answer" -> {
                _events.tryEmit(
                    SignalingEvent.WebRtcAnswer(
                        callId = json.optString("callId").ifBlank { null },
                        sdp = json.optString("sdp")
                    )
                )
            }

            "webrtc:ice" -> {
                val candObj = json.optJSONObject("candidate") ?: return
                _events.tryEmit(
                    SignalingEvent.WebRtcIce(
                        callId = json.optString("callId").ifBlank { null },
                        sdpMid = candObj.optString("sdpMid").ifBlank { null },
                        sdpMLineIndex = candObj.optInt("sdpMLineIndex", 0),
                        candidate = candObj.optString("candidate")
                    )
                )
            }

            "share:state" -> {
                _events.tryEmit(
                    SignalingEvent.ShareStateUpdated(
                        callId = json.optString("callId").ifBlank { null },
                        sharerRole = json.optString("sharerRole").takeIf { it.isNotBlank() && it != "null" },
                        sharedMedia = parseSharedMedia(json.optJSONObject("sharedMedia"))
                    )
                )
            }

            "share:denied" -> {
                _events.tryEmit(
                    SignalingEvent.ShareDenied(
                        errorCode = json.optString("errorCode", "SHARE_DENIED"),
                        message = json.optString("message", "Partner is currently sharing")
                    )
                )
            }

            "sync:playback" -> {
                _events.tryEmit(
                    SignalingEvent.PlaybackSync(
                        callId = json.optString("callId").ifBlank { null },
                        action = json.optString("action", "HEARTBEAT"),
                        videoId = json.optString("videoId"),
                        positionMs = json.optLong("positionMs", 0L),
                        isPlaying = json.optBoolean("isPlaying", false),
                        serverSentAtMs = json.optLong("serverSentAtMs", System.currentTimeMillis())
                    )
                )
            }

            "library:updated" -> {
                _events.tryEmit(SignalingEvent.LibraryUpdated)
            }
        }
    }

    private fun parseSharedMedia(obj: JSONObject?): RemoteSharedMediaSnapshot? {
        if (obj == null) return null
        val mode = obj.optString("mode")
        if (mode.isBlank() || mode == "null") return null
        return RemoteSharedMediaSnapshot(
            mode = mode,
            sharerRole = obj.optString("sharerRole").takeIf { it.isNotBlank() && it != "null" },
            hasScreenAudio = obj.optBoolean("hasScreenAudio", false),
            videoId = obj.optString("videoId").takeIf { it.isNotBlank() && it != "null" },
            videoTitle = obj.optString("videoTitle").takeIf { it.isNotBlank() && it != "null" },
            isPlaying = obj.optBoolean("isPlaying", true),
            positionMs = obj.optLong("positionMs", 0L)
        )
    }

    private fun parseIceServers(arr: JSONArray?): List<IceServerConfig> {
        if (arr == null) return emptyList()
        val out = mutableListOf<IceServerConfig>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val urlsArr = item.optJSONArray("urls")
            val urls = mutableListOf<String>()
            if (urlsArr != null) {
                for (j in 0 until urlsArr.length()) {
                    urlsArr.optString(j)?.takeIf { it.isNotBlank() }?.let { urls.add(it) }
                }
            } else {
                item.optString("urls").takeIf { it.isNotBlank() }?.let { urls.add(it) }
            }
            if (urls.isNotEmpty()) {
                out.add(
                    IceServerConfig(
                        urls = urls,
                        username = item.optString("username").takeIf { it.isNotBlank() && it != "null" },
                        credential = item.optString("credential").takeIf { it.isNotBlank() && it != "null" }
                    )
                )
            }
        }
        return out
    }
}
