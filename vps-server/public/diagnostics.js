"use strict";

/**
 * Shared Diagnostics Contract — Companion PWA Implementation.
 * Matches Android & Oracle VPS schema, redaction guarantees, IndexedDB persistence,
 * offline queueing, unhandled browser error capture, and unexpected interruption detection.
 */
(function () {
  const DB_NAME = "watch_together_pwa_db";
  const DB_VERSION = 1;

  const SDP_REGEX = /(?:^|\r?\n)\s*(?:v=0|o=[^\r\n]+|s=[^\r\n]+|c=IN\s+[^\r\n]+|t=\d+\s+\d+|m=(?:audio|video|application)[^\r\n]+|a=(?:fingerprint|ice-pwd|ice-ufrag|candidate|ssrc|rtpmap|fmtp):[^\r\n]+)/gi;
  const BEARER_REGEX = /\bBearer\s+[A-Za-z0-9._~+/-]+=*/gi;
  const SECRET_REGEX = /\b(?:password|passwd|pwd|secret|token|auth|credential|api[_-]?key|x-upload-password|pairToken|streamTicket)\s*[:=]\s*([^\s,&;"'}]+)/gi;
  const IPV4_REGEX = /\b(?:(?:25[0-5]|2[0-4]\d|1?\d?\d)\.){3}(?:25[0-5]|2[0-4]\d|1?\d?\d)(?::\d{1,5})?\b/g;
  const DASHED_IP_DOMAIN_REGEX = /\b(?:(?:25[0-5]|2[0-4]\d|1?\d?\d)-){3}(?:25[0-5]|2[0-4]\d|1?\d?\d)\.(sslip\.io|nip\.io|traefik\.me)\b/gi;
  const IPV6_REGEX = /\b(?:[0-9a-fA-F]{1,4}:){2,7}[0-9a-fA-F]{1,4}\b/g;
  const MEDIA_REGEX = /\b[\w\-. ()[\]]+\.(?:mp4|mkv|webm|mov|avi|m4v|ts|mp3|aac|wav)\b/gi;
  const PATH_REGEX = /(?:\/(?:data|storage|sdcard|home|root|var|tmp|opt|etc|Users|private|mnt)(?:\/[^\s"':;,)]+)+)|\b[A-Za-z]:\\(?:[^\s"':;,\\)]+\\?)+|\b(?:content|file):\/\/[^\s"');,]+/gi;

  function redact(input) {
    if (input === null || input === undefined) return "";
    let s = String(input);
    s = s
      .replace(SDP_REGEX, " [REDACTED_SDP] ")
      .replace(BEARER_REGEX, "Bearer [REDACTED_CREDENTIAL]")
      .replace(SECRET_REGEX, (m) => {
        const idx = Math.max(m.indexOf(":"), m.indexOf("="));
        return (idx > 0 ? m.slice(0, idx + 1) : "secret=") + "[REDACTED_CREDENTIAL]";
      })
      .replace(MEDIA_REGEX, "[REDACTED_MEDIA]")
      .replace(PATH_REGEX, "[REDACTED_PATH]")
      .replace(DASHED_IP_DOMAIN_REGEX, "[REDACTED_IP].$1")
      .replace(IPV4_REGEX, "[REDACTED_IP]")
      .replace(IPV6_REGEX, "[REDACTED_IP]");
    return s.replace(/\s+/g, " ").trim().slice(0, 600);
  }

  function openIdb() {
    return new Promise((resolve, reject) => {
      const req = indexedDB.open(DB_NAME, DB_VERSION);
      req.onupgradeneeded = () => {
        const db = req.result;
        if (!db.objectStoreNames.contains("events")) {
          db.createObjectStore("events", { keyPath: "eventId" });
        }
        if (!db.objectStoreNames.contains("kv")) {
          db.createObjectStore("kv", { keyPath: "key" });
        }
      };
      req.onsuccess = () => resolve(req.result);
      req.onerror = () => reject(req.error);
    });
  }

  async function idbGetKv(key) {
    const db = await openIdb();
    return new Promise((resolve, reject) => {
      const tx = db.transaction("kv", "readonly");
      const req = tx.objectStore("kv").get(key);
      req.onsuccess = () => resolve(req.result ? req.result.value : null);
      req.onerror = () => reject(req.error);
    });
  }

  async function idbSetKv(key, value) {
    const db = await openIdb();
    return new Promise((resolve, reject) => {
      const tx = db.transaction("kv", "readwrite");
      tx.objectStore("kv").put({ key, value });
      tx.oncomplete = () => resolve();
      tx.onerror = () => reject(tx.error);
    });
  }

  class PwaDiagnosticsClient {
    constructor() {
      this.activeCallId = null;
      this.pairTokenGetter = () => null;
      this.eventsCache = [];
      this.flushing = false;
    }

    newRequestId() {
      return "req_" + Date.now() + "_" + Math.random().toString(36).slice(2, 10);
    }

    async init(pairTokenGetter) {
      this.pairTokenGetter = pairTokenGetter;
      await this._loadPersistedEvents();
      await this._checkPreviousSessionExit();
      await this._markSessionRunning(true, null);

      window.addEventListener("error", (ev) => {
        this.record({
          category: "UNHANDLED_EXCEPTION",
          severity: "ERROR",
          operation: "browser.window_onerror",
          errorCode: "BROWSER_UNCAUGHT_ERROR",
          sanitizedCause: ev?.error?.message || ev?.message || "Unhandled browser script error",
          retryOutcome: "RECOVERED"
        });
      });

      window.addEventListener("unhandledrejection", (ev) => {
        const msg = ev?.reason instanceof Error ? ev.reason.message : String(ev?.reason || "Unhandled promise rejection");
        this.record({
          category: "UNHANDLED_EXCEPTION",
          severity: "ERROR",
          operation: "browser.unhandled_rejection",
          errorCode: "BROWSER_UNHANDLED_REJECTION",
          sanitizedCause: msg,
          retryOutcome: "RECOVERED"
        });
      });

      window.addEventListener("pagehide", () => {
        this._markSessionRunning(false, this.activeCallId);
      });

      window.addEventListener("online", () => {
        this.flushOfflineQueue();
      });
    }

    async _loadPersistedEvents() {
      try {
        const db = await openIdb();
        const all = await new Promise((resolve, reject) => {
          const tx = db.transaction("events", "readonly");
          const req = tx.objectStore("events").getAll();
          req.onsuccess = () => resolve(req.result || []);
          req.onerror = () => reject(req.error);
        });
        this.eventsCache = all.sort((a, b) => a.timestampMs - b.timestampMs).slice(-600);
      } catch (_err) {
        this.eventsCache = [];
      }
    }

    async _checkPreviousSessionExit() {
      try {
        const marker = await idbGetKv("session_lifecycle_marker");
        if (marker && marker.cleanExit === false) {
          await this.record({
            callId: marker.activeCallId || null,
            category: "PROCESS_LIFECYCLE",
            severity: "WARN",
            operation: "pwa.previous_exit_audit",
            errorCode: "UNEXPECTED_INTERRUPTION",
            sanitizedCause:
              "Unexpected interruption: browser tab or OS terminated previous session without reporting a crash cause",
            retryOutcome: "RECOVERED"
          });
        }
      } catch (_err) {
        // IndexedDB marker read unavailable
      }
    }

    async _markSessionRunning(isRunning, callId) {
      try {
        await idbSetKv("session_lifecycle_marker", {
          cleanExit: !isRunning,
          activeCallId: callId || null,
          updatedAtMs: Date.now()
        });
      } catch (_err) {
        // Ignore in private browsing edge cases
      }
    }

    setActiveCallId(callId) {
      this.activeCallId = callId || null;
      this._markSessionRunning(true, this.activeCallId);
    }

    async record({
      callId = this.activeCallId,
      requestId = null,
      category = "CONNECTION",
      severity = "INFO",
      operation = "pwa.event",
      errorCode = null,
      sanitizedCause = "",
      retryOutcome = "NONE",
      routeType = "UNKNOWN",
      networkStats = null
    }) {
      const ev = {
        eventId: "evt_pwa_" + Date.now() + "_" + Math.random().toString(36).slice(2, 10),
        callId: callId || null,
        requestId: requestId || null,
        source: "PWA",
        category,
        severity,
        operation: redact(operation).replace(/[^A-Za-z0-9._:-]/g, "_").slice(0, 96),
        timestampMs: Date.now(),
        errorCode: errorCode ? redact(errorCode).replace(/[^A-Za-z0-9_:-]/g, "_").slice(0, 64) : null,
        sanitizedCause: redact(sanitizedCause),
        retryOutcome,
        routeType,
        networkStats,
        synced: false
      };

      this.eventsCache.push(ev);
      if (this.eventsCache.length > 600) {
        this.eventsCache = this.eventsCache.slice(-600);
      }

      try {
        const db = await openIdb();
        await new Promise((resolve, reject) => {
          const tx = db.transaction("events", "readwrite");
          tx.objectStore("events").put(ev);
          tx.oncomplete = () => resolve();
          tx.onerror = () => reject(tx.error);
        });
      } catch (_err) {
        // Memory cache retained
      }

      this.flushOfflineQueue();
      return ev;
    }

    async flushOfflineQueue() {
      if (this.flushing || !navigator.onLine) return;
      const token = this.pairTokenGetter();
      if (!token) return;

      const unsynced = this.eventsCache.filter((e) => !e.synced);
      if (unsynced.length === 0) return;

      this.flushing = true;
      const reqId = this.newRequestId();
      try {
        const res = await fetch("/api/diagnostics/batch", {
          method: "POST",
          headers: {
            "Content-Type": "application/json",
            Authorization: `Bearer ${token}`,
            "X-Request-Id": reqId
          },
          body: JSON.stringify({
            clientSentAtMs: Date.now(),
            events: unsynced
          })
        });
        if (res.ok) {
          const body = await res.json();
          const accepted = new Set(body.acceptedEventIds || []);
          const db = await openIdb();
          const tx = db.transaction("events", "readwrite");
          const store = tx.objectStore("events");
          for (const item of this.eventsCache) {
            if (accepted.has(item.eventId)) {
              item.synced = true;
              store.put(item);
            }
          }
        }
      } catch (_netErr) {
        // Keep queued in IndexedDB until next reconnect
      } finally {
        this.flushing = false;
      }
    }

    async buildMergedReportText() {
      await this.flushOfflineQueue();
      const token = this.pairTokenGetter();
      let serverEvents = [];
      const callFilter = this.activeCallId || "";

      if (token) {
        try {
          const url = callFilter
            ? `/api/diagnostics/merged?callId=${encodeURIComponent(callFilter)}`
            : `/api/diagnostics/merged`;
          const res = await fetch(url, {
            headers: {
              Authorization: `Bearer ${token}`,
              "X-Request-Id": this.newRequestId()
            }
          });
          if (res.ok) {
            const payload = await res.json();
            serverEvents = Array.isArray(payload.events) ? payload.events : [];
          }
        } catch (_err) {
          // Offline fallback merges persisted local IndexedDB logs cleanly
        }
      }

      const byId = new Map();
      for (const ev of serverEvents) byId.set(ev.eventId, ev);
      for (const localEv of this.eventsCache) {
        if (callFilter && localEv.callId !== callFilter) continue;
        if (!byId.has(localEv.eventId)) byId.set(localEv.eventId, localEv);
      }

      const merged = Array.from(byId.values()).sort(
        (a, b) => (a.normalizedTimestampMs || a.timestampMs) - (b.normalizedTimestampMs || b.timestampMs)
      );

      const lines = [
        "=== WATCH TOGETHER — MERGED REDACTED DIAGNOSTICS REPORT ===",
        `Generated: ${new Date().toISOString()}`,
        `Call ID: ${callFilter || "RECENT CALLS & PRE-CALL EVENTS"}`,
        `Total Events: ${merged.length}`,
        "Redaction Policy: SDP, credentials, IPs, media names, and private paths omitted.",
        "-----------------------------------------------------------"
      ];

      for (const ev of merged) {
        const ts = new Date(ev.normalizedTimestampMs || ev.timestampMs).toISOString();
        const corr = [
          ev.callId ? `call=${ev.callId}` : null,
          ev.requestId ? `req=${ev.requestId}` : null
        ].filter(Boolean).join(" ");
        lines.push(
          `[${ts}] [${ev.source}] [${ev.severity}] [${ev.category}] op=${ev.operation}${
            ev.errorCode ? ` code=${ev.errorCode}` : ""
          }${ev.retryOutcome && ev.retryOutcome !== "NONE" ? ` retry=${ev.retryOutcome}` : ""}${
            ev.routeType && ev.routeType !== "UNKNOWN" ? ` route=${ev.routeType}` : ""
          }${corr ? ` (${corr})` : ""}${ev.sanitizedCause ? ` — ${redact(ev.sanitizedCause)}` : ""}`
        );
      }
      return lines.join("\n");
    }
  }

  window.WatchTogetherIdb = { idbGetKv, idbSetKv };
  window.PwaDiagnostics = new PwaDiagnosticsClient();
})();
