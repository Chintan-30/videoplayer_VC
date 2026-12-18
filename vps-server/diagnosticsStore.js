"use strict";

const fs = require("fs");
const path = require("path");
const { sanitizeDiagnosticEvent, formatMergedTimelineReport } = require("./sanitizer");

const MAX_RETAINED_EVENTS = 4000;

class DiagnosticsStore {
  constructor(dataDir) {
    this.dataDir = path.resolve(dataDir);
    fs.mkdirSync(this.dataDir, { recursive: true });
    this.eventsFile = path.join(this.dataDir, "diagnostics.jsonl");
    this.processStateFile = path.join(this.dataDir, "process_marker.json");
    this.eventsById = new Map();
    this.orderedEvents = [];

    this._loadFromDisk();
    this._checkPreviousProcessExit();
    this._markRunning(true);
  }

  _loadFromDisk() {
    if (!fs.existsSync(this.eventsFile)) return;
    try {
      const content = fs.readFileSync(this.eventsFile, "utf8");
      const lines = content.split(/\r?\n/).filter(Boolean);
      for (const line of lines.slice(-MAX_RETAINED_EVENTS)) {
        try {
          const parsed = JSON.parse(line);
          const clean = sanitizeDiagnosticEvent(parsed, { pairId: parsed.pairId });
          if (!this.eventsById.has(clean.eventId)) {
            this.eventsById.set(clean.eventId, clean);
            this.orderedEvents.push(clean);
          }
        } catch (lineErr) {
          // Record corrupted log line recovery without throwing
        }
      }
    } catch (err) {
      this.record({
        source: "VPS",
        category: "PROCESS_LIFECYCLE",
        severity: "WARN",
        operation: "diagnostics.load_disk_log",
        errorCode: "DISK_LOG_READ_FAILED",
        sanitizedCause: err?.message || "Failed reading persisted diagnostics journal",
        retryOutcome: "RECOVERED"
      });
    }
  }

  _checkPreviousProcessExit() {
    if (!fs.existsSync(this.processStateFile)) return;
    try {
      const marker = JSON.parse(fs.readFileSync(this.processStateFile, "utf8"));
      if (marker && marker.cleanShutdown === false) {
        this.record({
          pairId: marker.lastActivePairId || "UNPAIRED",
          callId: marker.lastActiveCallId || null,
          source: "VPS",
          category: "PROCESS_LIFECYCLE",
          severity: "WARN",
          operation: "server.previous_exit_audit",
          errorCode: "UNEXPECTED_INTERRUPTION",
          sanitizedCause:
            "Unexpected interruption: previous VPS server session ended without a reported crash or shutdown signal",
          retryOutcome: "RECOVERED"
        });
      }
    } catch (err) {
      this.record({
        source: "VPS",
        category: "PROCESS_LIFECYCLE",
        severity: "WARN",
        operation: "server.previous_exit_marker_parse",
        errorCode: "EXIT_MARKER_PARSE_ERROR",
        sanitizedCause: err?.message || "Could not parse previous server lifecycle marker",
        retryOutcome: "RECOVERED"
      });
    }
  }

  _markRunning(isRunning, activeContext = {}) {
    try {
      const payload = {
        cleanShutdown: !isRunning,
        updatedAtMs: Date.now(),
        lastActivePairId: activeContext.pairId || null,
        lastActiveCallId: activeContext.callId || null
      };
      fs.writeFileSync(this.processStateFile, JSON.stringify(payload), "utf8");
    } catch (err) {
      // Avoid recursive crash during shutdown
    }
  }

  updateActiveCallContext(pairId, callId) {
    this._markRunning(true, { pairId, callId });
  }

  markCleanShutdown() {
    this._markRunning(false);
  }

  record(rawEvent, defaults = {}) {
    const clean = sanitizeDiagnosticEvent(rawEvent, defaults);
    if (this.eventsById.has(clean.eventId)) {
      return this.eventsById.get(clean.eventId);
    }
    this.eventsById.set(clean.eventId, clean);
    this.orderedEvents.push(clean);

    try {
      fs.appendFileSync(this.eventsFile, `${JSON.stringify(clean)}\n`, "utf8");
    } catch (writeErr) {
      // Keep in memory if disk is temporarily full
    }

    if (this.orderedEvents.length > MAX_RETAINED_EVENTS + 400) {
      this._compact();
    }
    return clean;
  }

  ingestBatch(rawEvents, defaults = {}) {
    if (!Array.isArray(rawEvents)) return [];
    const accepted = [];
    for (const item of rawEvents.slice(0, 250)) {
      const saved = this.record(item, defaults);
      accepted.push(saved.eventId);
    }
    return accepted;
  }

  _compact() {
    this.orderedEvents = this.orderedEvents.slice(-MAX_RETAINED_EVENTS);
    this.eventsById.clear();
    for (const ev of this.orderedEvents) {
      this.eventsById.set(ev.eventId, ev);
    }
    try {
      const body = this.orderedEvents.map((e) => JSON.stringify(e)).join("\n") + "\n";
      fs.writeFileSync(this.eventsFile, body, "utf8");
    } catch (err) {
      // Ignore compaction write failure; memory remains bounded
    }
  }

  listCallsForPair(pairId) {
    const callsMap = new Map();
    let preCallCount = 0;
    for (const ev of this.orderedEvents) {
      if (ev.pairId !== pairId && ev.pairId !== "UNPAIRED") continue;
      if (!ev.callId) {
        if (ev.pairId === pairId) preCallCount += 1;
        continue;
      }
      const existing = callsMap.get(ev.callId) || {
        callId: ev.callId,
        startedAtMs: ev.normalizedTimestampMs,
        endedAtMs: ev.normalizedTimestampMs,
        eventCount: 0,
        errorCount: 0,
        recoveryCount: 0,
        routeType: "UNKNOWN",
        sources: new Set()
      };
      existing.startedAtMs = Math.min(existing.startedAtMs, ev.normalizedTimestampMs);
      existing.endedAtMs = Math.max(existing.endedAtMs, ev.normalizedTimestampMs);
      existing.eventCount += 1;
      if (ev.severity === "ERROR") existing.errorCount += 1;
      if (ev.severity === "RECOVERY" || ev.retryOutcome === "RETRY_SUCCEEDED" || ev.retryOutcome === "RECOVERED") {
        existing.recoveryCount += 1;
      }
      if (ev.routeType && ev.routeType !== "UNKNOWN") {
        existing.routeType = ev.routeType;
      }
      existing.sources.add(ev.source);
      callsMap.set(ev.callId, existing);
    }

    const calls = Array.from(callsMap.values())
      .map((c) => ({ ...c, sources: Array.from(c.sources) }))
      .sort((a, b) => b.startedAtMs - a.startedAtMs);

    return { calls, preCallCount };
  }

  getMergedTimeline({ pairId, callId = null, requestId = null, includeRecentPreCall = false }) {
    let filtered = this.orderedEvents.filter(
      (ev) => ev.pairId === pairId || (ev.callId && callId && ev.callId === callId)
    );

    if (callId) {
      const callEvents = filtered.filter((ev) => ev.callId === callId);
      if (includeRecentPreCall && callEvents.length > 0) {
        const minTs = Math.min(...callEvents.map((e) => e.normalizedTimestampMs)) - 120000;
        const maxTs = Math.max(...callEvents.map((e) => e.normalizedTimestampMs)) + 60000;
        const preCall = filtered.filter(
          (ev) => !ev.callId && ev.normalizedTimestampMs >= minTs && ev.normalizedTimestampMs <= maxTs
        );
        filtered = [...callEvents, ...preCall];
      } else {
        filtered = callEvents;
      }
    } else if (requestId) {
      filtered = filtered.filter((ev) => ev.requestId === requestId);
    } else {
      filtered = filtered.slice(-300);
    }

    const dedup = new Map();
    for (const ev of filtered) {
      dedup.set(ev.eventId, sanitizeDiagnosticEvent(ev, { pairId }));
    }
    const sorted = Array.from(dedup.values()).sort(
      (a, b) => a.normalizedTimestampMs - b.normalizedTimestampMs
    );

    return {
      callId: callId || null,
      requestId: requestId || null,
      generatedAtMs: Date.now(),
      events: sorted,
      reportText: formatMergedTimelineReport({
        callId,
        requestId,
        generatedAtMs: Date.now(),
        events: sorted
      })
    };
  }
}

module.exports = { DiagnosticsStore };
