package com.example.diagnostics

import com.example.model.ConnectionRoute
import com.example.model.RetryOutcome
import com.example.model.SharedDiagnosticEvent
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Shared Diagnostics Sanitizer (Android implementation).
 * Never permits raw SDP, credentials/passwords/tokens, IPv4/IPv6 addresses,
 * media file names/content, or private filesystem/URI paths in stored or exported logs.
 */
object DiagnosticsSanitizer {

    private val sdpBlockOrLineRegex = Regex(
        """(?im)(?:^|\r?\n)\s*(?:v=0|o=[^\r\n]+|s=[^\r\n]+|c=IN\s+[^\r\n]+|t=\d+\s+\d+|m=(?:audio|video|application)[^\r\n]+|a=(?:fingerprint|ice-pwd|ice-ufrag|candidate|ssrc|rtpmap|fmtp):[^\r\n]+)"""
    )
    private val sdpInlineMarkerRegex = Regex(
        """(?i)\b(?:a=fingerprint:[A-Za-z0-9:-]+|a=ice-pwd:[^\s]+|a=ice-ufrag:[^\s]+|a=candidate:[^\r\n]+|v=0\s+o=[^\r\n]+)"""
    )
    private val bearerRegex = Regex("""(?i)\bBearer\s+[A-Za-z0-9._~+/-]+=*""")
    private val urlCredentialsRegex = Regex("""(?i)([a-z][a-z0-9+.-]*://)([^/\s:@]+:[^/\s@]+@)""")
    private val secretKeyValueRegex = Regex(
        """(?i)\b(password|passwd|pwd|secret|token|auth|credential|api[_-]?key|x-upload-password|pairToken|streamTicket|wt_[A-Za-z0-9]+)\s*(?:[:=]\s*([^\s,&;"'}]+))?"""
    )
    private val contentOrFileUriRegex = Regex("""(?i)\b(?:content|file)://[^\s"');,]+""")
    private val mediaFilenameRegex = Regex(
        """(?i)\b[\w\-. ()\[\]]+\.(?:mp4|mkv|webm|mov|avi|m4v|ts|mp3|aac|wav)\b"""
    )
    private val unixPrivatePathRegex = Regex(
        """(?:/(?:data|storage|sdcard|mnt|home|root|var|tmp|opt|etc|Users|private|proc)(?:/[^\s"':;,)]+)+)"""
    )
    private val windowsPrivatePathRegex = Regex("""\b[A-Za-z]:\\(?:[^\s"':;,\\)]+\\?)+""")
    private val ipv4Regex = Regex(
        """\b(?:(?:25[0-5]|2[0-4]\d|1?\d?\d)\.){3}(?:25[0-5]|2[0-4]\d|1?\d?\d)(?::\d{1,5})?\b"""
    )
    private val dashedIpDomainRegex = Regex(
        """(?i)\b(?:(?:25[0-5]|2[0-4]\d|1?\d?\d)-){3}(?:25[0-5]|2[0-4]\d|1?\d?\d)\.(sslip\.io|nip\.io|traefik\.me)\b"""
    )
    private val ipv6Regex = Regex("""\b(?:[0-9a-fA-F]{1,4}:){2,7}[0-9a-fA-F]{1,4}\b""")

    fun redact(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        var cleaned = raw
        cleaned = sdpBlockOrLineRegex.replace(cleaned, " [REDACTED_SDP] ")
        cleaned = sdpInlineMarkerRegex.replace(cleaned, "[REDACTED_SDP]")
        cleaned = bearerRegex.replace(cleaned, "Bearer [REDACTED_CREDENTIAL]")
        cleaned = urlCredentialsRegex.replace(cleaned, "$1[REDACTED_CREDENTIAL]@")
        cleaned = secretKeyValueRegex.replace(cleaned) { match ->
            val full = match.value
            if (full.startsWith("wt_", ignoreCase = true)) {
                "[REDACTED_CREDENTIAL]"
            } else {
                val sepIndex = full.indexOfFirst { it == ':' || it == '=' }
                if (sepIndex > 0) {
                    "${full.substring(0, sepIndex + 1)}[REDACTED_CREDENTIAL]"
                } else {
                    full
                }
            }
        }
        cleaned = contentOrFileUriRegex.replace(cleaned, "[REDACTED_PATH]")
        cleaned = mediaFilenameRegex.replace(cleaned, "[REDACTED_MEDIA]")
        cleaned = unixPrivatePathRegex.replace(cleaned, "[REDACTED_PATH]")
        cleaned = windowsPrivatePathRegex.replace(cleaned, "[REDACTED_PATH]")
        cleaned = dashedIpDomainRegex.replace(cleaned, "[REDACTED_IP].$1")
        cleaned = ipv4Regex.replace(cleaned, "[REDACTED_IP]")
        cleaned = ipv6Regex.replace(cleaned, "[REDACTED_IP]")
        return cleaned.replace(Regex("""\s+"""), " ").trim().take(600)
    }

    fun sanitizeOperation(operation: String): String =
        redact(operation).replace(Regex("""[^A-Za-z0-9._:-]"""), "_").take(96).ifBlank { "unspecified_op" }

    fun sanitizeErrorCode(code: String?): String? =
        code?.let {
            redact(it).replace(Regex("""[^A-Za-z0-9_:-]"""), "_").take(64).ifBlank { null }
        }

    fun sanitizeEvent(event: SharedDiagnosticEvent): SharedDiagnosticEvent =
        event.copy(
            callId = event.callId?.replace(Regex("""[^A-Za-z0-9_-]"""), "")?.take(80)?.ifBlank { null },
            requestId = event.requestId?.replace(Regex("""[^A-Za-z0-9_-]"""), "")?.take(80)?.ifBlank { null },
            operation = sanitizeOperation(event.operation),
            errorCode = sanitizeErrorCode(event.errorCode),
            sanitizedCause = redact(event.sanitizedCause)
        )

    fun sanitizeThrowable(throwable: Throwable): String {
        val typeName = throwable::class.java.simpleName.ifBlank { "Exception" }
        val msg = redact(throwable.message ?: "No exception message")
        return "$typeName: $msg"
    }

    fun formatMergedReport(
        callId: String?,
        events: List<SharedDiagnosticEvent>,
        generatedAtMs: Long = System.currentTimeMillis()
    ): String {
        val isoFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val sorted = events
            .distinctBy { it.eventId }
            .map { sanitizeEvent(it) }
            .sortedBy { it.normalizedTimestampMs }

        val sb = StringBuilder()
        sb.appendLine("=== WATCH TOGETHER — MERGED REDACTED DIAGNOSTICS REPORT ===")
        sb.appendLine("Generated: ${isoFormat.format(Date(generatedAtMs))}")
        sb.appendLine("Call ID: ${callId ?: "PRE-CALL & RECENT CALL TIMELINE"}")
        sb.appendLine("Total Events: ${sorted.size}")
        sb.appendLine("Redaction Policy: SDP, credentials, IPs, media names, and private paths omitted.")
        sb.appendLine("-----------------------------------------------------------")

        for (ev in sorted) {
            val ts = isoFormat.format(Date(ev.normalizedTimestampMs))
            val corrParts = buildList {
                ev.callId?.let { add("call=$it") }
                ev.requestId?.let { add("req=$it") }
            }.joinToString(" ")
            val codePart = ev.errorCode?.let { " code=$it" } ?: ""
            val retryPart = if (ev.retryOutcome != RetryOutcome.NONE) " retry=${ev.retryOutcome.name}" else ""
            val routePart = if (ev.routeType != ConnectionRoute.UNKNOWN) " route=${ev.routeType.name}" else ""
            val statsPart = ev.networkStats?.let { s ->
                " stats(rtt=${s.rttMs ?: "-"}ms,loss=${s.packetLossPct ?: "-"}%,kbps=${s.bitrateKbps ?: "-"},tier=${s.qualityTier ?: "-"})"
            } ?: ""
            val causePart = if (ev.sanitizedCause.isNotBlank()) " — ${ev.sanitizedCause}" else ""
            val corrText = if (corrParts.isNotBlank()) " ($corrParts)" else ""

            sb.appendLine(
                "[$ts] [${ev.source.name}] [${ev.severity.name}] [${ev.category.name}] op=${ev.operation}$codePart$retryPart$routePart$corrText$statsPart$causePart"
            )
        }
        return sb.toString().trimEnd()
    }
}
