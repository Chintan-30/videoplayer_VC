package com.example.data.network

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.example.diagnostics.DiagnosticsSanitizer
import com.example.model.ConnectionRoute
import com.example.model.CorrelationIds
import com.example.model.DiagCategory
import com.example.model.DiagSeverity
import com.example.model.DiagSource
import com.example.model.IceServerConfig
import com.example.model.NetworkStatsSnapshot
import com.example.model.PartnerInfo
import com.example.model.RetryOutcome
import com.example.model.SharedDiagnosticEvent
import com.example.model.VpsVideoItem
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import okio.source
import org.json.JSONArray
import org.json.JSONObject

data class PairCreateResponse(
    val requestId: String,
    val code: String,
    val pairId: String,
    val pairToken: String,
    val role: String,
    val expiresAtMs: Long
)

data class PairJoinResponse(
    val requestId: String,
    val pairId: String,
    val pairToken: String,
    val role: String,
    val partner: PartnerInfo
)

data class PairStatusResponse(
    val requestId: String,
    val pairId: String,
    val role: String,
    val isPaired: Boolean,
    val partner: PartnerInfo?,
    val activeCallId: String?
)

data class VpsLibraryResponse(
    val requestId: String,
    val streamTicket: String,
    val videos: List<VpsVideoItem>
)

sealed class ApiResult<out T> {
    data class Success<T>(val data: T, val requestId: String) : ApiResult<T>()
    data class Failure(
        val errorCode: String,
        val sanitizedMessage: String,
        val requestId: String,
        val httpStatus: Int? = null,
        val retryable: Boolean = false
    ) : ApiResult<Nothing>()
}

class VpsHttpClient(
    val okHttpClient: OkHttpClient = buildDefaultOkHttpClient(null)
) {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    suspend fun checkHealth(baseUrl: String): ApiResult<Boolean> = withContext(Dispatchers.IO) {
        val reqId = CorrelationIds.newRequestId()
        if (baseUrl.isBlank()) {
            return@withContext ApiResult.Failure("VPS_URL_EMPTY", "VPS server URL is not configured", reqId)
        }
        val req = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/health")
            .header("X-Request-Id", reqId)
            .get()
            .build()
        executeJson(req, reqId) { json, echoedReqId ->
            ApiResult.Success(json.optString("status") == "ok", echoedReqId)
        }
    }

    /**
     * Probes whether the same VPS host is currently serving Watch Together over plain `http://`
     * (e.g. Coolify/Traefik `sslip.io` router before HTTPS TLS termination is enabled on port 443).
     */
    suspend fun probePlainHttpReachability(httpsOrBaseUrl: String): Boolean = withContext(Dispatchers.IO) {
        val trimmed = httpsOrBaseUrl.trim().trimEnd('/')
        if (!trimmed.startsWith("https://", ignoreCase = true)) return@withContext false
        val httpCandidate = "http://" + trimmed.substring("https://".length)
        val reqId = CorrelationIds.newRequestId()
        try {
            val req = Request.Builder()
                .url("$httpCandidate/api/health")
                .header("X-Request-Id", reqId)
                .get()
                .build()
            okHttpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use false
                val body = resp.body?.string().orEmpty()
                runCatching { JSONObject(body).optString("status") == "ok" }.getOrDefault(false)
            }
        } catch (_: Exception) {
            false
        }
    }

    suspend fun createPairCode(
        baseUrl: String,
        displayName: String,
        deviceId: String
    ): ApiResult<PairCreateResponse> = withContext(Dispatchers.IO) {
        val reqId = CorrelationIds.newRequestId()
        val payload = JSONObject()
            .put("displayName", displayName)
            .put("deviceId", deviceId)
            .put("platform", "ANDROID")
        val req = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/pair/create")
            .header("X-Request-Id", reqId)
            .post(payload.toString().toRequestBody(jsonMediaType))
            .build()
        executeJson(req, reqId) { json, echoedReqId ->
            ApiResult.Success(
                PairCreateResponse(
                    requestId = echoedReqId,
                    code = json.getString("code"),
                    pairId = json.getString("pairId"),
                    pairToken = json.getString("pairToken"),
                    role = json.optString("role", "PARTICIPANT_A"),
                    expiresAtMs = json.optLong("expiresAtMs", System.currentTimeMillis() + 900_000L)
                ),
                echoedReqId
            )
        }
    }

    suspend fun joinPairCode(
        baseUrl: String,
        code: String,
        displayName: String,
        deviceId: String
    ): ApiResult<PairJoinResponse> = withContext(Dispatchers.IO) {
        val reqId = CorrelationIds.newRequestId()
        val payload = JSONObject()
            .put("code", code)
            .put("displayName", displayName)
            .put("deviceId", deviceId)
            .put("platform", "ANDROID")
        val req = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/pair/join")
            .header("X-Request-Id", reqId)
            .post(payload.toString().toRequestBody(jsonMediaType))
            .build()
        executeJson(req, reqId) { json, echoedReqId ->
            val pObj = json.optJSONObject("partner")
            ApiResult.Success(
                PairJoinResponse(
                    requestId = echoedReqId,
                    pairId = json.getString("pairId"),
                    pairToken = json.getString("pairToken"),
                    role = json.optString("role", "PARTICIPANT_B"),
                    partner = PartnerInfo(
                        displayName = pObj?.optString("displayName", "Partner") ?: "Partner",
                        platform = pObj?.optString("platform", "PWA") ?: "PWA",
                        online = pObj?.optBoolean("online", false) ?: false
                    )
                ),
                echoedReqId
            )
        }
    }

    suspend fun fetchPairStatus(baseUrl: String, pairToken: String): ApiResult<PairStatusResponse> =
        withContext(Dispatchers.IO) {
            val reqId = CorrelationIds.newRequestId()
            val req = Request.Builder()
                .url("${baseUrl.trimEnd('/')}/api/pair/status")
                .header("Authorization", "Bearer $pairToken")
                .header("X-Request-Id", reqId)
                .get()
                .build()
            executeJson(req, reqId) { json, echoedReqId ->
                val pObj = json.optJSONObject("partner")
                val activeCallObj = json.optJSONObject("activeCall")
                ApiResult.Success(
                    PairStatusResponse(
                        requestId = echoedReqId,
                        pairId = json.optString("pairId"),
                        role = json.optString("role", "PARTICIPANT_A"),
                        isPaired = json.optBoolean("isPaired", false),
                        partner = pObj?.let {
                            PartnerInfo(
                                displayName = it.optString("displayName", "Partner"),
                                platform = it.optString("platform", "PWA"),
                                online = it.optBoolean("online", false)
                            )
                        },
                        activeCallId = activeCallObj?.optString("callId")?.ifBlank { null }
                    ),
                    echoedReqId
                )
            }
        }

    suspend fun fetchIceServers(
        baseUrl: String,
        pairToken: String,
        callId: String?
    ): ApiResult<List<IceServerConfig>> = withContext(Dispatchers.IO) {
        val reqId = CorrelationIds.newRequestId()
        val builder = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/webrtc/config")
            .header("Authorization", "Bearer $pairToken")
            .header("X-Request-Id", reqId)
        if (!callId.isNullOrBlank()) builder.header("X-Call-Id", callId)
        executeJson(builder.get().build(), reqId) { json, echoedReqId ->
            val arr = json.optJSONArray("iceServers") ?: JSONArray()
            val list = mutableListOf<IceServerConfig>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val urlsArr = obj.optJSONArray("urls")
                val urls = mutableListOf<String>()
                if (urlsArr != null) {
                    for (j in 0 until urlsArr.length()) {
                        urlsArr.optString(j)?.takeIf { it.isNotBlank() }?.let { urls.add(it) }
                    }
                } else {
                    obj.optString("urls").takeIf { it.isNotBlank() }?.let { urls.add(it) }
                }
                if (urls.isNotEmpty()) {
                    list.add(
                        IceServerConfig(
                            urls = urls,
                            username = obj.optString("username").ifBlank { null },
                            credential = obj.optString("credential").ifBlank { null }
                        )
                    )
                }
            }
            ApiResult.Success(list, echoedReqId)
        }
    }

    suspend fun fetchVideoLibrary(
        baseUrl: String,
        pairToken: String,
        callId: String? = null
    ): ApiResult<VpsLibraryResponse> = withContext(Dispatchers.IO) {
        val reqId = CorrelationIds.newRequestId()
        val builder = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/videos")
            .header("Authorization", "Bearer $pairToken")
            .header("X-Request-Id", reqId)
        if (!callId.isNullOrBlank()) builder.header("X-Call-Id", callId)
        executeJson(builder.get().build(), reqId) { json, echoedReqId ->
            val arr = json.optJSONArray("videos") ?: JSONArray()
            val items = mutableListOf<VpsVideoItem>()
            for (i in 0 until arr.length()) {
                val v = arr.optJSONObject(i) ?: continue
                items.add(
                    VpsVideoItem(
                        id = v.getString("id"),
                        title = v.optString("title", "Video"),
                        format = v.optString("format", "MP4"),
                        sizeBytes = v.optLong("sizeBytes", 0L),
                        updatedAtMs = v.optLong("updatedAtMs", 0L),
                        streamPath = v.optString("streamPath", "/api/videos/${v.getString("id")}/stream")
                    )
                )
            }
            ApiResult.Success(
                VpsLibraryResponse(
                    requestId = echoedReqId,
                    streamTicket = json.optString("streamTicket"),
                    videos = items
                ),
                echoedReqId
            )
        }
    }

    /**
     * Streams a picked video URI directly to the VPS without buffering into heap memory.
     * The upload password is sent in X-Upload-Password and verified strictly on the VPS.
     */
    suspend fun uploadVideoToVps(
        context: Context,
        baseUrl: String,
        pairToken: String,
        videoUri: Uri,
        uploadPassword: String,
        activeCallId: String? = null,
        requestId: String = CorrelationIds.newRequestId(),
        onProgress: (Float) -> Unit
    ): ApiResult<String> = withContext(Dispatchers.IO) {
        if (baseUrl.isBlank()) {
            return@withContext ApiResult.Failure(
                errorCode = "VPS_URL_NOT_CONFIGURED",
                sanitizedMessage = "Configure your VPS URL before uploading",
                requestId = requestId
            )
        }
        if (uploadPassword.isBlank()) {
            return@withContext ApiResult.Failure(
                errorCode = "UPLOAD_PASSWORD_EMPTY",
                sanitizedMessage = "VPS upload password is required",
                requestId = requestId
            )
        }

        val resolver = context.contentResolver
        var fileName = "video_${System.currentTimeMillis()}.mp4"
        var contentLength = -1L

        try {
            resolver.query(videoUri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) {
                        cursor.getString(nameIdx)?.takeIf { it.isNotBlank() }?.let { fileName = it }
                    }
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        contentLength = cursor.getLong(sizeIdx)
                    }
                }
            }
        } catch (metaErr: Exception) {
            if (metaErr is CancellationException) throw metaErr
            return@withContext ApiResult.Failure(
                errorCode = "LOCAL_URI_METADATA_ERROR",
                sanitizedMessage = DiagnosticsSanitizer.sanitizeThrowable(metaErr),
                requestId = requestId
            )
        }

        val mimeType = (resolver.getType(videoUri) ?: "video/mp4").toMediaType()

        val streamingBody = object : RequestBody() {
            override fun contentType() = mimeType
            override fun contentLength(): Long = contentLength

            override fun writeTo(sink: BufferedSink) {
                val inputStream = resolver.openInputStream(videoUri)
                    ?: throw IOException("Unable to open selected video stream")
                inputStream.source().use { source ->
                    var totalBytesWritten = 0L
                    var read: Long
                    val chunkSize = 64L * 1024L
                    while (source.read(sink.buffer, chunkSize).also { read = it } != -1L) {
                        sink.flush()
                        totalBytesWritten += read
                        if (contentLength > 0) {
                            onProgress((totalBytesWritten.toFloat() / contentLength.toFloat()).coerceIn(0f, 1f))
                        }
                    }
                }
            }
        }

        val multipart = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("video", fileName, streamingBody)
            .build()

        val reqBuilder = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/videos/upload")
            .header("Authorization", "Bearer $pairToken")
            .header("X-Upload-Password", uploadPassword)
            .header("X-Request-Id", requestId)
            .post(multipart)

        if (!activeCallId.isNullOrBlank()) {
            reqBuilder.header("X-Call-Id", activeCallId)
        }

        executeJson(reqBuilder.build(), requestId) { json, echoedReqId ->
            ApiResult.Success(json.optString("videoId", "uploaded"), echoedReqId)
        }
    }

    suspend fun postDiagnosticsBatch(
        baseUrl: String,
        pairToken: String,
        events: List<SharedDiagnosticEvent>
    ): ApiResult<List<String>> = withContext(Dispatchers.IO) {
        val reqId = CorrelationIds.newRequestId()
        if (baseUrl.isBlank() || pairToken.isBlank() || events.isEmpty()) {
            return@withContext ApiResult.Success(emptyList(), reqId)
        }

        val arr = JSONArray()
        for (ev in events) {
            val clean = DiagnosticsSanitizer.sanitizeEvent(ev)
            val obj = JSONObject()
                .put("eventId", clean.eventId)
                .put("callId", clean.callId ?: JSONObject.NULL)
                .put("requestId", clean.requestId ?: JSONObject.NULL)
                .put("source", clean.source.name)
                .put("category", clean.category.name)
                .put("severity", clean.severity.name)
                .put("operation", clean.operation)
                .put("timestampMs", clean.timestampMs)
                .put("errorCode", clean.errorCode ?: JSONObject.NULL)
                .put("sanitizedCause", clean.sanitizedCause)
                .put("retryOutcome", clean.retryOutcome.name)
                .put("routeType", clean.routeType.name)
            clean.networkStats?.let { st ->
                obj.put(
                    "networkStats",
                    JSONObject()
                        .put("rttMs", st.rttMs ?: JSONObject.NULL)
                        .put("packetLossPct", st.packetLossPct ?: JSONObject.NULL)
                        .put("bitrateKbps", st.bitrateKbps ?: JSONObject.NULL)
                        .put("qualityTier", st.qualityTier ?: JSONObject.NULL)
                )
            }
            arr.put(obj)
        }

        val body = JSONObject()
            .put("clientSentAtMs", System.currentTimeMillis())
            .put("events", arr)

        val req = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/diagnostics/batch")
            .header("Authorization", "Bearer $pairToken")
            .header("X-Request-Id", reqId)
            .post(body.toString().toRequestBody(jsonMediaType))
            .build()

        executeJson(req, reqId) { json, echoedReqId ->
            val idsJson = json.optJSONArray("acceptedEventIds") ?: JSONArray()
            val accepted = buildList {
                for (i in 0 until idsJson.length()) {
                    idsJson.optString(i)?.takeIf { it.isNotBlank() }?.let { add(it) }
                }
            }
            ApiResult.Success(accepted, echoedReqId)
        }
    }

    suspend fun fetchMergedDiagnostics(
        baseUrl: String,
        pairToken: String,
        callId: String?
    ): ApiResult<List<SharedDiagnosticEvent>> = withContext(Dispatchers.IO) {
        val reqId = CorrelationIds.newRequestId()
        if (baseUrl.isBlank() || pairToken.isBlank()) {
            return@withContext ApiResult.Failure("NOT_PAIRED", "VPS not paired", reqId)
        }
        val query = if (!callId.isNullOrBlank()) "?callId=$callId&includePreCall=true" else ""
        val req = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/api/diagnostics/merged$query")
            .header("Authorization", "Bearer $pairToken")
            .header("X-Request-Id", reqId)
            .get()
            .build()

        executeJson(req, reqId) { json, echoedReqId ->
            val arr = json.optJSONArray("events") ?: JSONArray()
            val parsed = mutableListOf<SharedDiagnosticEvent>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val statsObj = obj.optJSONObject("networkStats")
                parsed.add(
                    DiagnosticsSanitizer.sanitizeEvent(
                        SharedDiagnosticEvent(
                            eventId = obj.optString("eventId", "evt_srv_$i"),
                            callId = obj.optString("callId").takeIf { it.isNotBlank() && it != "null" },
                            requestId = obj.optString("requestId").takeIf { it.isNotBlank() && it != "null" },
                            source = runCatching { DiagSource.valueOf(obj.optString("source", "VPS")) }
                                .getOrDefault(DiagSource.VPS),
                            category = runCatching { DiagCategory.valueOf(obj.optString("category", "CONNECTION")) }
                                .getOrDefault(DiagCategory.CONNECTION),
                            severity = runCatching { DiagSeverity.valueOf(obj.optString("severity", "INFO")) }
                                .getOrDefault(DiagSeverity.INFO),
                            operation = obj.optString("operation", "server_event"),
                            timestampMs = obj.optLong("timestampMs", System.currentTimeMillis()),
                            normalizedTimestampMs = obj.optLong(
                                "normalizedTimestampMs",
                                obj.optLong("timestampMs", System.currentTimeMillis())
                            ),
                            errorCode = obj.optString("errorCode").takeIf { it.isNotBlank() && it != "null" },
                            sanitizedCause = obj.optString("sanitizedCause", ""),
                            retryOutcome = runCatching {
                                RetryOutcome.valueOf(obj.optString("retryOutcome", "NONE"))
                            }.getOrDefault(RetryOutcome.NONE),
                            routeType = runCatching {
                                ConnectionRoute.valueOf(obj.optString("routeType", "UNKNOWN"))
                            }.getOrDefault(ConnectionRoute.UNKNOWN),
                            networkStats = statsObj?.let { st ->
                                NetworkStatsSnapshot(
                                    rttMs = if (st.isNull("rttMs")) null else st.optInt("rttMs"),
                                    packetLossPct = if (st.isNull("packetLossPct")) null else st.optDouble("packetLossPct").toFloat(),
                                    bitrateKbps = if (st.isNull("bitrateKbps")) null else st.optInt("bitrateKbps"),
                                    qualityTier = st.optString("qualityTier").takeIf { it.isNotBlank() && it != "null" }
                                )
                            },
                            syncedToVps = true
                        )
                    )
                )
            }
            ApiResult.Success(parsed, echoedReqId)
        }
    }

    private inline fun <T> executeJson(
        request: Request,
        fallbackRequestId: String,
        parseBlock: (JSONObject, String) -> ApiResult<T>
    ): ApiResult<T> {
        return try {
            okHttpClient.newCall(request).execute().use { response ->
                val echoedReqId = response.header("X-Request-Id") ?: fallbackRequestId
                val rawBody = response.body?.string().orEmpty()
                val json = runCatching { JSONObject(rawBody) }.getOrNull()

                if (!response.isSuccessful) {
                    val code = json?.optString("errorCode")?.takeIf { it.isNotBlank() }
                        ?: "HTTP_${response.code}"
                    val errMsg = json?.optString("error")?.takeIf { it.isNotBlank() }
                        ?: "Server returned HTTP ${response.code}"
                    return ApiResult.Failure(
                        errorCode = DiagnosticsSanitizer.sanitizeErrorCode(code) ?: "HTTP_${response.code}",
                        sanitizedMessage = DiagnosticsSanitizer.redact(errMsg),
                        requestId = echoedReqId,
                        httpStatus = response.code,
                        retryable = response.code >= 500
                    )
                }

                parseBlock(json ?: JSONObject(), echoedReqId)
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (io: IOException) {
            val classified = VpsTlsPolicyController.classifyTransportException(io)
            ApiResult.Failure(
                errorCode = classified.errorCode,
                sanitizedMessage = DiagnosticsSanitizer.redact(classified.userFacingMessage),
                requestId = fallbackRequestId,
                retryable = classified.retryable
            )
        } catch (ex: Exception) {
            val classified = VpsTlsPolicyController.classifyTransportException(ex)
            ApiResult.Failure(
                errorCode = if (classified.isTlsFailure) classified.errorCode else "UNEXPECTED_CLIENT_HTTP_ERROR",
                sanitizedMessage = DiagnosticsSanitizer.redact(classified.userFacingMessage),
                requestId = fallbackRequestId,
                retryable = false
            )
        }
    }

    companion object {
        fun buildDefaultOkHttpClient(tlsPolicyController: VpsTlsPolicyController?): OkHttpClient {
            val builder = OkHttpClient.Builder()
                .connectTimeout(12, TimeUnit.SECONDS)
                .readTimeout(45, TimeUnit.SECONDS)
                .writeTimeout(120, TimeUnit.SECONDS)
                .pingInterval(20, TimeUnit.SECONDS)
            if (tlsPolicyController != null) {
                tlsPolicyController.applyToOkHttpBuilder(builder)
            }
            return builder.build()
        }
    }
}
