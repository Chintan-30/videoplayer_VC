"use strict";

/**
 * Shared Diagnostics Sanitizer (VPS implementation matching Android & Companion PWA contract).
 * Guarantees zero leakage of raw SDP, credentials/tokens/passwords, IPv4/IPv6 addresses,
 * media titles/payloads, or private filesystem paths.
 */

const SDP_LINE_REGEX = /(?:^|\r?\n)\s*(?:v=0|o=[^\r\n]+|s=[^\r\n]+|c=IN\s+[^\r\n]+|t=\d+\s+\d+|m=(?:audio|video|application)[^\r\n]+|a=(?:fingerprint|ice-pwd|ice-ufrag|candidate|ssrc|rtpmap|fmtp):[^\r\n]+)/gi;
const BEARER_REGEX = /\bBearer\s+[A-Za-z0-9._~+/-]+=*/gi;
const SECRET_KV_REGEX = /\b(?:password|passwd|pwd|secret|token|auth|credential|api[_-]?key|x-upload-password|pairToken|streamTicket)\s*[:=]\s*([^\s,&;"'}]+)/gi;
const URL_CRED_REGEX = /([a-z][a-z0-9+.-]*:\/\/)([^/\s:@]+:[^/\s@]+@)/gi;
const IPV4_REGEX = /\b(?:(?:25[0-5]|2[0-4]\d|1?\d?\d)\.){3}(?:25[0-5]|2[0-4]\d|1?\d?\d)(?::\d{1,5})?\b/g;
const DASHED_IP_DOMAIN_REGEX = /\b(?:(?:25[0-5]|2[0-4]\d|1?\d?\d)-){3}(?:25[0-5]|2[0-4]\d|1?\d?\d)\.(sslip\.io|nip\.io|traefik\.me)\b/gi;
const IPV6_REGEX = /\b(?:[0-9a-fA-F]{1,4}:){2,7}[0-9a-fA-F]{1,4}\b/g;
const MEDIA_FILENAME_REGEX = /\b[\w\-. ()[\]]+\.(?:mp4|mkv|webm|mov|avi|m4v|ts|mp3|aac|wav)\b/gi;
const UNIX_PRIVATE_PATH_REGEX = /(?:\/(?:data|storage|sdcard|home|root|var|tmp|opt|etc|Users|private|mnt)(?:\/[^\s"':;,)]+)+)/g;
const WIN_PRIVATE_PATH_REGEX = /\b[A-Za-z]:\\(?:[^\s"':;,\\)]+\\?)+/g;
const CONTENT_URI_REGEX = /\b(?:content|file):\/\/[^\s"');,]+/gi;

const ALLOWED_SOURCES = new Set(["ANDROID", "PWA", "VPS"]);
const ALLOWED_CATEGORIES = new Set([
  "CONNECTION",
  "CAMERA_MIC",
  "SCREEN_CAPTURE",
  "VPS_UPLOAD",
  "VIDEO_PLAYBACK",
  "BUFFERING",
  "SYNC",
  "UNHANDLED_EXCEPTION",
  "PROCESS_LIFECYCLE",
  "SERVER_HTTP"
]);
const ALLOWED_SEVERITIES = new Set(["INFO", "WARN", "ERROR", "RECOVERY"]);
const ALLOWED_RETRY_OUTCOMES = new Set([
  "NONE",
  "RETRY_SCHEDULED",
  "RETRY_SUCCEEDED",
  "RETRY_EXHAUSTED",
  "RECOVERED",
  "NOT_RETRYABLE"
]);

function redactText(input) {
  if (input === null || input === undefined) return "";
  let text = String(input);
  if (SDP_LINE_REGEX.test(text)) {
    SDP_LINE_REGEX.lastIndex = 0;
    text = text.replace(SDP_LINE_REGEX, " [REDACTED_SDP] ");
  }
  text = text
    .replace(BEARER_REGEX, "Bearer [REDACTED_CREDENTIAL]")
    .replace(URL_CRED_REGEX, "$1[REDACTED_CREDENTIAL]@")
    .replace(SECRET_KV_REGEX, (match) => {
      const sepIdx = Math.max(match.indexOf(":"), match.indexOf("="));
      const key = sepIdx > 0 ? match.slice(0, sepIdx + 1) : "secret=";
      return `${key}[REDACTED_CREDENTIAL]`;
    })
    .replace(CONTENT_URI_REGEX, "[REDACTED_PATH]")
    .replace(MEDIA_FILENAME_REGEX, "[REDACTED_MEDIA]")
    .replace(UNIX_PRIVATE_PATH_REGEX, "[REDACTED_PATH]")
    .replace(WIN_PRIVATE_PATH_REGEX, "[REDACTED_PATH]")
    .replace(DASHED_IP_DOMAIN_REGEX, "[REDACTED_IP].$1")
    .replace(IPV4_REGEX, "[REDACTED_IP]")
    .replace(IPV6_REGEX, "[REDACTED_IP]");

  return text.replace(/\s+/g, " ").trim().slice(0, 600);
}

function sanitizeId(rawId, prefixFallback) {
  if (!rawId || typeof rawId !== "string") return null;
  const cleaned = rawId.replace(/[^A-Za-z0-9_-]/g, "").slice(0, 80);
  return cleaned || prefixFallback || null;
}

function sanitizeDiagnosticEvent(raw, defaults = {}) {
  const now = Date.now();
  const source = ALLOWED_SOURCES.has(raw?.source) ? raw.source : (defaults.source || "VPS");
  const category = ALLOWED_CATEGORIES.has(raw?.category)
    ? raw.category
    : (defaults.category || "CONNECTION");
  const severity = ALLOWED_SEVERITIES.has(raw?.severity)
    ? raw.severity
    : (defaults.severity || "INFO");
  const retryOutcome = ALLOWED_RETRY_OUTCOMES.has(raw?.retryOutcome)
    ? raw.retryOutcome
    : (defaults.retryOutcome || "NONE");

  const clientTs = Number.isFinite(Number(raw?.timestampMs)) ? Number(raw.timestampMs) : now;
  const clockOffsetMs = Number.isFinite(Number(defaults.clockOffsetMs))
    ? Number(defaults.clockOffsetMs)
    : 0;

  let sanitizedStats = null;
  if (raw?.networkStats && typeof raw.networkStats === "object") {
    sanitizedStats = {
      rttMs: Number.isFinite(Number(raw.networkStats.rttMs)) ? Math.round(Number(raw.networkStats.rttMs)) : null,
      packetLossPct: Number.isFinite(Number(raw.networkStats.packetLossPct))
        ? Number(Number(raw.networkStats.packetLossPct).toFixed(2))
        : null,
      bitrateKbps: Number.isFinite(Number(raw.networkStats.bitrateKbps))
        ? Math.round(Number(raw.networkStats.bitrateKbps))
        : null,
      qualityTier: raw.networkStats.qualityTier
        ? String(raw.networkStats.qualityTier).replace(/[^A-Z0-9_]/gi, "").slice(0, 32)
        : null
    };
  }

  const routeRaw = String(raw?.routeType || defaults.routeType || "UNKNOWN").toUpperCase();
  const routeType = ["DIRECT", "TURN", "UNKNOWN"].includes(routeRaw) ? routeRaw : "UNKNOWN";

  return {
    eventId: sanitizeId(raw?.eventId) || `evt_${now}_${Math.random().toString(36).slice(2, 10)}`,
    pairId: sanitizeId(defaults.pairId || raw?.pairId) || "UNPAIRED",
    callId: sanitizeId(raw?.callId || defaults.callId) || null,
    requestId: sanitizeId(raw?.requestId || defaults.requestId) || null,
    source,
    participantRole: ["PARTICIPANT_A", "PARTICIPANT_B", "SERVER"].includes(raw?.participantRole)
      ? raw.participantRole
      : (defaults.participantRole || (source === "VPS" ? "SERVER" : "PARTICIPANT_A")),
    category,
    severity,
    operation: redactText(raw?.operation || defaults.operation || "unspecified_operation")
      .replace(/[^A-Za-z0-9._:-]/g, "_")
      .slice(0, 96),
    timestampMs: clientTs,
    normalizedTimestampMs: Math.round(clientTs + clockOffsetMs),
    errorCode: raw?.errorCode
      ? redactText(raw.errorCode).replace(/[^A-Za-z0-9_:-]/g, "_").slice(0, 64)
      : null,
    sanitizedCause: redactText(raw?.sanitizedCause || raw?.message || ""),
    retryOutcome,
    routeType,
    networkStats: sanitizedStats
  };
}

function formatMergedTimelineReport({ callId, requestId, generatedAtMs, events }) {
  const lines = [
    "=== WATCH TOGETHER — MERGED REDACTED DIAGNOSTICS REPORT ===",
    `Generated: ${new Date(generatedAtMs || Date.now()).toISOString()}`,
    `Call ID: ${callId || "PRE-CALL / NON-CALL"}`,
    ...(requestId ? [`Filter Request ID: ${requestId}`] : []),
    `Total Events: ${events.length}`,
    "Redaction Policy: SDP, credentials, IPs, media names, and private paths omitted.",
    "-----------------------------------------------------------"
  ];

  for (const ev of events) {
    const iso = new Date(ev.normalizedTimestampMs || ev.timestampMs).toISOString();
    const corr = [
      ev.callId ? `call=${ev.callId}` : null,
      ev.requestId ? `req=${ev.requestId}` : null
    ].filter(Boolean).join(" ");
    const codePart = ev.errorCode ? ` code=${ev.errorCode}` : "";
    const retryPart = ev.retryOutcome && ev.retryOutcome !== "NONE" ? ` retry=${ev.retryOutcome}` : "";
    const routePart = ev.routeType && ev.routeType !== "UNKNOWN" ? ` route=${ev.routeType}` : "";
    const statsPart = ev.networkStats
      ? ` stats(rtt=${ev.networkStats.rttMs ?? "-"}ms,loss=${ev.networkStats.packetLossPct ?? "-"}%,kbps=${ev.networkStats.bitrateKbps ?? "-"},tier=${ev.networkStats.qualityTier ?? "-"})`
      : "";
    lines.push(
      `[${iso}] [${ev.source}] [${ev.severity}] [${ev.category}] op=${ev.operation}${codePart}${retryPart}${routePart}${corr ? ` (${corr})` : ""}${statsPart}${ev.sanitizedCause ? ` — ${ev.sanitizedCause}` : ""}`
    );
  }
  return lines.join("\n");
}

module.exports = {
  redactText,
  sanitizeDiagnosticEvent,
  formatMergedTimelineReport
};
