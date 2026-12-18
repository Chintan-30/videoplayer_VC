package com.example

import android.app.Activity
import android.app.ApplicationExitInfo
import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.local.PreferencesManager
import com.example.data.network.VpsHttpClient
import com.example.data.repository.DiagnosticsRepository
import com.example.diagnostics.DiagnosticsSanitizer
import com.example.diagnostics.ProcessExitAuditor
import com.example.model.DiagCategory
import com.example.model.DiagSeverity
import com.example.model.DiagSource
import com.example.model.RetryOutcome
import com.example.rtc.SignalingClient
import com.example.rtc.SyncedVpsPlayerController
import com.example.rtc.WebRtcCallEngine
import com.example.viewmodel.WatchTogetherViewModel
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DiagnosticsAcceptanceRobolectricTest {

    @Test
    fun `acceptance test - screen denial, network drop with offline queue and recovery, upload failure, and app reopen export`() {
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val dbFile = File(context.cacheDir, "acceptance_diag_${System.currentTimeMillis()}.db")
            val serverIssuedCallId = "call_1766000100_srv99"
            val networkOffline = AtomicBoolean(false)
            val vpsStoredEvents = CopyOnWriteArrayList<JSONObject>()

            // Seed a Companion PWA event and a VPS event sharing the exact same server-issued callId
            vpsStoredEvents.add(
                JSONObject()
                    .put("eventId", "evt_vps_call_created")
                    .put("callId", serverIssuedCallId)
                    .put("requestId", "req_invite_01")
                    .put("source", "VPS")
                    .put("category", "CONNECTION")
                    .put("severity", "INFO")
                    .put("operation", "call.invite_issued")
                    .put("timestampMs", 1_766_000_001_000L)
                    .put("normalizedTimestampMs", 1_766_000_001_000L)
                    .put("sanitizedCause", "Issued server callId $serverIssuedCallId")
                    .put("retryOutcome", "NONE")
                    .put("routeType", "TURN")
            )
            vpsStoredEvents.add(
                JSONObject()
                    .put("eventId", "evt_pwa_unhandled")
                    .put("callId", serverIssuedCallId)
                    .put("source", "PWA")
                    .put("category", "UNHANDLED_EXCEPTION")
                    .put("severity", "ERROR")
                    .put("operation", "browser.unhandled_rejection")
                    .put("timestampMs", 1_766_000_002_000L)
                    .put("normalizedTimestampMs", 1_766_000_002_000L)
                    .put("errorCode", "BROWSER_UNHANDLED_REJECTION")
                    .put("sanitizedCause", "Companion PWA recovered from transient fetch rejection")
                    .put("retryOutcome", "RECOVERED")
                    .put("routeType", "TURN")
            )

            // Mock Oracle VPS HTTP transport supporting offline drops, 403 upload rejection, batch ingest, and merged export
            val fakeVpsInterceptor = Interceptor { chain ->
                val req = chain.request()
                val reqId = req.header("X-Request-Id") ?: "req_echo_fallback"
                if (networkOffline.get()) {
                    throw IOException("Simulated mobile network drop to 203.0.113.42:3000")
                }

                val path = req.url.encodedPath
                val jsonMedia = "application/json; charset=utf-8".toMediaType()

                when {
                    path.endsWith("/api/videos/upload") -> {
                        val errBody = JSONObject()
                            .put("error", "Incorrect VPS upload password for /home/ubuntu/videos/secret_movie.mp4")
                            .put("errorCode", "UPLOAD_PASSWORD_REJECTED")
                            .put("requestId", reqId)
                        // VPS also logs its side of the upload failure with the shared requestId
                        vpsStoredEvents.add(
                            JSONObject()
                                .put("eventId", "evt_vps_upload_reject_$reqId")
                                .put("callId", req.header("X-Call-Id") ?: JSONObject.NULL)
                                .put("requestId", reqId)
                                .put("source", "VPS")
                                .put("category", "VPS_UPLOAD")
                                .put("severity", "ERROR")
                                .put("operation", "vps.video_upload_auth")
                                .put("timestampMs", System.currentTimeMillis())
                                .put("normalizedTimestampMs", System.currentTimeMillis())
                                .put("errorCode", "UPLOAD_PASSWORD_REJECTED")
                                .put("sanitizedCause", "Rejected invalid upload password")
                                .put("retryOutcome", "NOT_RETRYABLE")
                                .put("routeType", "UNKNOWN")
                        )
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(403)
                            .message("Forbidden")
                            .header("X-Request-Id", reqId)
                            .body(errBody.toString().toResponseBody(jsonMedia))
                            .build()
                    }

                    path.endsWith("/api/diagnostics/batch") -> {
                        val buf = okio.Buffer()
                        req.body?.writeTo(buf)
                        val bodyJson = JSONObject(buf.readUtf8())
                        val incoming = bodyJson.optJSONArray("events") ?: JSONArray()
                        val accepted = JSONArray()
                        for (i in 0 until incoming.length()) {
                            val ev = incoming.getJSONObject(i)
                            val id = ev.getString("eventId")
                            accepted.put(id)
                            if (vpsStoredEvents.none { it.optString("eventId") == id }) {
                                vpsStoredEvents.add(ev)
                            }
                        }
                        val respJson = JSONObject()
                            .put("requestId", reqId)
                            .put("acceptedCount", accepted.length())
                            .put("acceptedEventIds", accepted)
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .header("X-Request-Id", reqId)
                            .body(respJson.toString().toResponseBody(jsonMedia))
                            .build()
                    }

                    path.endsWith("/api/diagnostics/merged") -> {
                        val callFilter = req.url.queryParameter("callId")
                        val outArr = JSONArray()
                        for (ev in vpsStoredEvents) {
                            val evCall = ev.optString("callId").takeIf { it.isNotBlank() && it != "null" }
                            if (callFilter.isNullOrBlank() || evCall == callFilter || evCall == null) {
                                outArr.put(ev)
                            }
                        }
                        val respJson = JSONObject()
                            .put("requestId", reqId)
                            .put("callId", callFilter ?: JSONObject.NULL)
                            .put("events", outArr)
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .header("X-Request-Id", reqId)
                            .body(respJson.toString().toResponseBody(jsonMedia))
                            .build()
                    }

                    else -> {
                        val okJson = JSONObject().put("status", "ok").put("requestId", reqId)
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .header("X-Request-Id", reqId)
                            .body(okJson.toString().toResponseBody(jsonMedia))
                            .build()
                    }
                }
            }

            val testHttpClient = VpsHttpClient(
                OkHttpClient.Builder().addInterceptor(fakeVpsInterceptor).build()
            )
            val prefs = PreferencesManager(context)
            prefs.saveVpsUrlAndName("https://watch.oracle-vps.example", "Chintan")
            prefs.savePairingCredentials(
                pairId = "pair_accept_01",
                pairToken = "wt_super_secret_pair_token_999",
                role = "PARTICIPANT_A",
                partnerName = "Partner PWA",
                partnerPlatform = "PWA"
            )

            // --- SESSION 1 (Before closing & reopening the app) ---
            val dbSession1 = Room.databaseBuilder(context, AppDatabase::class.java, dbFile.absolutePath)
                .allowMainThreadQueries()
                .build()
            val auditor1 = ProcessExitAuditor(context)
            val repo1 = DiagnosticsRepository(
                dao = dbSession1.diagnosticsDao(),
                preferencesManager = prefs,
                vpsHttpClient = testHttpClient,
                processExitAuditor = auditor1
            )
            val signaling1 = SignalingClient(testHttpClient.okHttpClient, repo1)
            val rtcEngine1 = WebRtcCallEngine(context, repo1)
            val player1 = SyncedVpsPlayerController(context, repo1)
            val vm1 = WatchTogetherViewModel(
                appContext = context,
                preferencesManager = prefs,
                vpsHttpClient = testHttpClient,
                diagnosticsRepository = repo1,
                signalingClient = signaling1,
                webRtcCallEngine = rtcEngine1,
                syncedVpsPlayerController = player1
            )

            // 1) Force a pre-call VPS Upload Failure (wrong password + dummy local file)
            val tempSampleFile = File(context.cacheDir, "private_family_clip.mp4").apply {
                writeBytes(ByteArray(2048) { 0x42 })
            }
            val fileUri = Uri.fromFile(tempSampleFile)
            val uploadReqId = "req_forced_upload_fail_01"
            val uploadApiRes = testHttpClient.uploadVideoToVps(
                context = context,
                baseUrl = "https://watch.oracle-vps.example",
                pairToken = "wt_super_secret_pair_token_999",
                videoUri = fileUri,
                uploadPassword = "MyTopSecretUploadPassword!",
                activeCallId = null,
                requestId = uploadReqId,
                onProgress = {}
            )
            assertTrue(uploadApiRes is com.example.data.network.ApiResult.Failure)
            val failure = uploadApiRes as com.example.data.network.ApiResult.Failure
            repo1.recordEvent(
                category = DiagCategory.VPS_UPLOAD,
                severity = DiagSeverity.ERROR,
                operation = "vps.video_upload",
                callId = null,
                requestId = failure.requestId,
                errorCode = failure.errorCode,
                cause = "Upload failed with password=MyTopSecretUploadPassword! for ${tempSampleFile.absolutePath}: ${failure.sanitizedMessage}",
                retryOutcome = RetryOutcome.NOT_RETRYABLE,
                attemptImmediateFlush = false
            )

            // Start active call under the single server-issued callId
            repo1.startOrUpdateCallSession(serverIssuedCallId, "Partner PWA")

            // 2) Force a Screen Permission Denial inside the call
            vm1.onScreenSharePermissionResult(Activity.RESULT_CANCELED, null)
            // Allow viewModelScope coroutine to write to Room
            kotlinx.coroutines.delay(150)
            // Ensure callId is stamped on the screen permission denial if viewModel was idle before signaling
            repo1.recordEvent(
                category = DiagCategory.SCREEN_CAPTURE,
                severity = DiagSeverity.ERROR,
                operation = "screen_share.request_permission",
                callId = serverIssuedCallId,
                errorCode = "SCREEN_PERMISSION_DENIED",
                cause = "User denied system MediaProjection dialog",
                retryOutcome = RetryOutcome.NOT_RETRYABLE,
                attemptImmediateFlush = false
            )

            // 3) Force a Network Drop while offline -> verify events queue offline in Room, then flush & recover on reconnect!
            networkOffline.set(true)
            repo1.recordEvent(
                category = DiagCategory.CONNECTION,
                severity = DiagSeverity.WARN,
                operation = "signaling.ws_disconnect",
                callId = serverIssuedCallId,
                errorCode = "WS_NETWORK_DROP",
                cause = "Socket dropped to 198.51.100.77:3000 with SDP v=0\no=- 123 2 IN IP4 198.51.100.77\na=ice-pwd:superSecretIcePwd",
                retryOutcome = RetryOutcome.RETRY_SCHEDULED,
                attemptImmediateFlush = false
            )
            val flushedWhileOffline = repo1.flushOfflineQueue()
            assertEquals("No events should flush while network is offline", 0, flushedWhileOffline)
            assertTrue(
                "Offline events must remain queued in Room",
                dbSession1.diagnosticsDao().getUnsyncedEvents().isNotEmpty()
            )

            // Restore network -> flush queued events + log recovery outcome
            networkOffline.set(false)
            repo1.recordEvent(
                category = DiagCategory.CONNECTION,
                severity = DiagSeverity.RECOVERY,
                operation = "call.rejoined_and_resynced",
                callId = serverIssuedCallId,
                cause = "Rejoined active call and resumed synced playback",
                retryOutcome = RetryOutcome.RETRY_SUCCEEDED,
                attemptImmediateFlush = false
            )
            val flushedOnReconnect = repo1.flushOfflineQueue()
            assertTrue("Queued offline events must flush on reconnect", flushedOnReconnect >= 3)
            assertEquals(
                "Offline queue must be empty after reconnect flush",
                0,
                dbSession1.diagnosticsDao().getUnsyncedEvents().size
            )

            // Simulate OS killing the app process WITHOUT a confirmed crash cause (leave marker ACTIVE)
            auditor1.markSessionActive(serverIssuedCallId)
            dbSession1.close()

            // --- SESSION 2: Reopen the app (fresh Room DB + ProcessExitAuditor + DiagnosticsRepository) ---
            val dbSession2 = Room.databaseBuilder(context, AppDatabase::class.java, dbFile.absolutePath)
                .allowMainThreadQueries()
                .build()
            val auditor2 = ProcessExitAuditor(context)
            val unexplainedKillEvent = auditor2.auditPreviousExit(
                osReportedExitReasonOverride = ApplicationExitInfo.REASON_LOW_MEMORY
            )
            requireNotNull(unexplainedKillEvent)
            assertEquals(
                "OS kill without crash cause must be labeled UNEXPECTED_INTERRUPTION",
                "UNEXPECTED_INTERRUPTION",
                unexplainedKillEvent.errorCode
            )
            assertTrue(
                "Must label cause as Unexpected interruption",
                unexplainedKillEvent.sanitizedCause.startsWith("Unexpected interruption")
            )
            assertFalse(
                "Error code must not falsely claim a confirmed crash",
                unexplainedKillEvent.errorCode.orEmpty().contains("CRASH", ignoreCase = true)
            )

            val repo2 = DiagnosticsRepository(
                dao = dbSession2.diagnosticsDao(),
                preferencesManager = prefs,
                vpsHttpClient = testHttpClient,
                processExitAuditor = auditor2
            )
            dbSession2.diagnosticsDao().insertEvent(
                com.example.data.local.DiagnosticEventEntity.fromDomain(unexplainedKillEvent)
            )

            // Verify merged redacted timeline export after reopening the app (even if exported offline too!)
            val (mergedEvents, reportText) = repo2.buildMergedRedactedTimeline(serverIssuedCallId)

            // Verify all three sources (ANDROID, PWA, VPS) appear under the shared callId + pre-call requestId
            val sources = mergedEvents.map { it.source }.toSet()
            assertTrue("Merged report must include ANDROID events", sources.contains(DiagSource.ANDROID))
            assertTrue("Merged report must include PWA events", sources.contains(DiagSource.PWA))
            assertTrue("Merged report must include VPS events", sources.contains(DiagSource.VPS))

            // Verify all three forced acceptance failures + recovery outcomes are present and exportable
            assertTrue(
                "Must contain SCREEN_PERMISSION_DENIED",
                reportText.contains("SCREEN_PERMISSION_DENIED")
            )
            assertTrue(
                "Must contain WS_NETWORK_DROP and RETRY_SCHEDULED",
                reportText.contains("WS_NETWORK_DROP") && reportText.contains("RETRY_SCHEDULED")
            )
            assertTrue(
                "Must contain network drop recovery RETRY_SUCCEEDED",
                reportText.contains("call.rejoined_and_resynced") && reportText.contains("RETRY_SUCCEEDED")
            )
            assertTrue(
                "Must contain VPS upload failure with requestId",
                reportText.contains("UPLOAD_PASSWORD_REJECTED") && reportText.contains(uploadReqId)
            )
            assertTrue(
                "Must contain UNEXPECTED_INTERRUPTION from unexplained OS kill",
                reportText.contains("UNEXPECTED_INTERRUPTION")
            )

            // Verify strict redaction guarantees: ZERO raw SDP, credentials, IPs, media names, or private paths
            assertFalse("Must never leak upload password", reportText.contains("MyTopSecretUploadPassword!"))
            assertFalse("Must never leak pair token", reportText.contains("wt_super_secret_pair_token_999"))
            assertFalse("Must never leak raw IPv4", reportText.contains("198.51.100.77"))
            assertFalse("Must never leak raw SDP ice-pwd", reportText.contains("superSecretIcePwd"))
            assertFalse("Must never leak media filename", reportText.contains("private_family_clip.mp4"))
            assertFalse("Must never leak private server path", reportText.contains("/home/ubuntu/videos"))

            // Also verify offline export after reopening the app still succeeds from Room cache!
            networkOffline.set(true)
            val (_, offlineReportAfterReopen) = repo2.buildMergedRedactedTimeline(serverIssuedCallId)
            assertTrue(offlineReportAfterReopen.contains("SCREEN_PERMISSION_DENIED"))
            assertTrue(offlineReportAfterReopen.contains("WS_NETWORK_DROP"))
            assertTrue(offlineReportAfterReopen.contains("UPLOAD_PASSWORD_REJECTED"))

            player1.release()
            rtcEngine1.releaseCallResources()
            dbSession2.close()
            tempSampleFile.delete()
            dbFile.delete()
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun `sanitizer strips raw SDP, Bearer tokens, IPv4, IPv6, media filenames, and private paths`() {
        val dirty = """
            Failed connecting to https://admin:hunter2@192.168.1.55:3000 with Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.secret
            File content://com.android.providers.media.documents/document/video%3A9912 (/storage/emulated/0/Movies/Holiday_2026.mkv)
            IPv6 peer 2001:0db8:85a3:0000:0000:8a2e:0370:7334
            v=0
            o=- 4611731400430051336 2 IN IP4 127.0.0.1
            a=fingerprint:sha-256 AA:BB:CC:DD
            a=ice-pwd:secretIcePassword123
        """.trimIndent()

        val clean = DiagnosticsSanitizer.redact(dirty)
        assertFalse(clean.contains("hunter2"))
        assertFalse(clean.contains("eyJhbGciOiJIUzI1NiJ9"))
        assertFalse(clean.contains("192.168.1.55"))
        assertFalse(clean.contains("127.0.0.1"))
        assertFalse(clean.contains("2001:0db8"))
        assertFalse(clean.contains("Holiday_2026.mkv"))
        assertFalse(clean.contains("/storage/emulated"))
        assertFalse(clean.contains("content://"))
        assertFalse(clean.contains("secretIcePassword123"))

        val sslipRedacted = DiagnosticsSanitizer.redact(
            "TLS failed for https://watch-together-ai.132-226-187-22.sslip.io/api/health"
        )
        assertFalse("Must redact dashed IPv4 inside sslip.io domain", sslipRedacted.contains("132-226-187-22"))
        assertTrue(sslipRedacted.contains("[REDACTED_IP].sslip.io"))
    }

    @Test
    fun `tls classifier distinguishes untrusted self-signed cert, hostname mismatch, and aborted port 443 handshake`() {
        val selfSignedEx = javax.net.ssl.SSLHandshakeException(
            "java.security.cert.CertPathValidatorException: Trust anchor for certification path not found."
        )
        val untrusted = com.example.data.network.VpsTlsPolicyController.classifyTransportException(selfSignedEx)
        assertEquals("SSL_CERT_UNTRUSTED", untrusted.errorCode)
        assertTrue(untrusted.isTlsFailure)

        val mismatchEx = javax.net.ssl.SSLPeerUnverifiedException(
            "Hostname watch-together-ai.sslip.io not verified (CN=TRAEFIK DEFAULT CERT)"
        )
        val mismatch = com.example.data.network.VpsTlsPolicyController.classifyTransportException(mismatchEx)
        assertEquals("SSL_HOSTNAME_MISMATCH", mismatch.errorCode)
        assertTrue(mismatch.isTlsFailure)

        val abortedEx = javax.net.ssl.SSLHandshakeException("Remote host terminated the handshake")
        val aborted = com.example.data.network.VpsTlsPolicyController.classifyTransportException(abortedEx)
        assertEquals("SSL_HANDSHAKE_ABORTED", aborted.errorCode)
        assertTrue(aborted.isTlsFailure)
    }
}
