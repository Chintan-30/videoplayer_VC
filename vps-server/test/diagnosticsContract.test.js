"use strict";

const test = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const { DiagnosticsStore } = require("../diagnosticsStore");
const { redactText } = require("../sanitizer");

test("VPS shared diagnostics contract: persists across server restart, labels unexplained exit as unexpected interruption, merges ANDROID+PWA+VPS, and redacts sensitive fields", () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "wt-vps-diag-"));
  const callId = "call_1766000555_shared";
  const uploadReqId = "req_upload_fail_77";

  // Boot 1: ingest forced failures from Android, PWA, and VPS
  const store1 = new DiagnosticsStore(tmpDir);
  store1.updateActiveCallContext("pair_test", callId);

  store1.record({
    pairId: "pair_test",
    requestId: uploadReqId,
    source: "VPS",
    category: "VPS_UPLOAD",
    severity: "ERROR",
    operation: "vps.video_upload_auth",
    errorCode: "UPLOAD_PASSWORD_REJECTED",
    sanitizedCause: "Upload failed password=SuperSecret123 for /home/opc/videos/movie.mp4 from 203.0.113.9",
    retryOutcome: "NOT_RETRYABLE"
  });

  store1.ingestBatch(
    [
      {
        eventId: "evt_and_screen_deny_1",
        callId,
        source: "ANDROID",
        category: "SCREEN_CAPTURE",
        severity: "ERROR",
        operation: "screen_share.request_permission",
        timestampMs: Date.now() - 3000,
        errorCode: "SCREEN_PERMISSION_DENIED",
        sanitizedCause: "User denied screen capture",
        retryOutcome: "NOT_RETRYABLE"
      },
      {
        eventId: "evt_and_net_drop_1",
        callId,
        source: "ANDROID",
        category: "CONNECTION",
        severity: "WARN",
        operation: "signaling.ws_disconnect",
        timestampMs: Date.now() - 2000,
        errorCode: "WS_NETWORK_DROP",
        sanitizedCause: "Dropped connection to 198.51.100.12:3000 a=ice-pwd:secretIce",
        retryOutcome: "RETRY_SCHEDULED"
      },
      {
        eventId: "evt_pwa_rejoin_ok_1",
        callId,
        source: "PWA",
        category: "CONNECTION",
        severity: "RECOVERY",
        operation: "call.rejoin_succeeded",
        timestampMs: Date.now() - 1000,
        sanitizedCause: "Companion PWA rejoined active call",
        retryOutcome: "RETRY_SUCCEEDED"
      }
    ],
    { pairId: "pair_test" }
  );

  // Simulate OS killing the VPS process WITHOUT calling markCleanShutdown()
  const store2 = new DiagnosticsStore(tmpDir);
  const merged = store2.getMergedTimeline({
    pairId: "pair_test",
    callId,
    includeRecentPreCall: true
  });

  assert.ok(merged.events.length >= 5, "Events must persist across VPS restart plus unexpected interruption audit");
  assert.ok(merged.reportText.includes("SCREEN_PERMISSION_DENIED"));
  assert.ok(merged.reportText.includes("WS_NETWORK_DROP"));
  assert.ok(merged.reportText.includes("RETRY_SUCCEEDED"));
  assert.ok(merged.reportText.includes("UPLOAD_PASSWORD_REJECTED"));
  assert.ok(merged.reportText.includes("UNEXPECTED_INTERRUPTION"));

  // Strict redaction checks
  assert.ok(!merged.reportText.includes("SuperSecret123"));
  assert.ok(!merged.reportText.includes("203.0.113.9"));
  assert.ok(!merged.reportText.includes("198.51.100.12"));
  assert.ok(!merged.reportText.includes("movie.mp4"));
  assert.ok(!merged.reportText.includes("/home/opc/videos"));
  assert.ok(!merged.reportText.includes("secretIce"));

  store2.markCleanShutdown();
  fs.rmSync(tmpDir, { recursive: true, force: true });
});

test("VPS sanitizer strips raw SDP blocks", () => {
  const out = redactText("v=0\no=- 123 1 IN IP4 10.0.0.8\na=fingerprint:sha-256 FF:00\n Bearer tok_abc");
  assert.ok(!out.includes("10.0.0.8"));
  assert.ok(!out.includes("tok_abc"));
  assert.ok(!out.includes("FF:00"));
});
