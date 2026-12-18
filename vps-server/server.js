"use strict";

require("dotenv").config();

const http = require("http");
const fs = require("fs");
const path = require("path");
const crypto = require("crypto");
const express = require("express");
const Busboy = require("busboy");
const { WebSocketServer } = require("ws");
const { DiagnosticsStore } = require("./diagnosticsStore");
const { redactText } = require("./sanitizer");

const PORT = Number(process.env.PORT || 3000);
const VIDEO_DIR = path.resolve(process.env.VIDEO_DIR || path.join(__dirname, "videos"));
const DATA_DIR = path.resolve(process.env.DATA_DIR || path.join(__dirname, "data"));
const MAX_UPLOAD_BYTES = Math.max(1, Number(process.env.MAX_UPLOAD_GB || 8)) * 1024 * 1024 * 1024;
const ALLOWED_VIDEO_EXTS = new Set([".mp4", ".mkv", ".webm", ".mov", ".m4v"]);

fs.mkdirSync(VIDEO_DIR, { recursive: true });
fs.mkdirSync(DATA_DIR, { recursive: true });

const diagnostics = new DiagnosticsStore(DATA_DIR);
const pairsFile = path.join(DATA_DIR, "pairs.json");

// Persistent pair registry: pairId -> { pairId, createdAtMs, devices: [{ tokenHash, deviceId, displayName, platform, role }] }
const pairsById = new Map();
const tokenHashToDevice = new Map();
// Ephemeral 6-digit pairing codes: code -> { code, pairId, creatorDevice, expiresAtMs }
const pendingPairCodes = new Map();
// Ephemeral video stream tickets: ticket -> { pairId, expiresAtMs }
const streamTickets = new Map();
// Active runtime rooms: pairId -> { sockets: Map<role, ws>, activeCall: null | {...} }
const rooms = new Map();

function hashToken(rawToken) {
  return crypto.createHash("sha256").update(String(rawToken)).digest("hex");
}

function loadPairs() {
  if (!fs.existsSync(pairsFile)) return;
  try {
    const list = JSON.parse(fs.readFileSync(pairsFile, "utf8"));
    if (Array.isArray(list)) {
      for (const p of list) {
        if (!p?.pairId || !Array.isArray(p.devices)) continue;
        pairsById.set(p.pairId, p);
        for (const d of p.devices) {
          if (d.tokenHash) {
            tokenHashToDevice.set(d.tokenHash, { pairId: p.pairId, ...d });
          }
        }
      }
    }
  } catch (err) {
    diagnostics.record({
      source: "VPS",
      category: "PROCESS_LIFECYCLE",
      severity: "ERROR",
      operation: "pairs.load_disk",
      errorCode: "PAIRS_LOAD_ERROR",
      sanitizedCause: err?.message || "Failed loading pair store",
      retryOutcome: "RECOVERED"
    });
  }
}

function savePairs() {
  try {
    const serialized = JSON.stringify(Array.from(pairsById.values()), null, 2);
    fs.writeFileSync(pairsFile, serialized, "utf8");
  } catch (err) {
    diagnostics.record({
      source: "VPS",
      category: "PROCESS_LIFECYCLE",
      severity: "ERROR",
      operation: "pairs.save_disk",
      errorCode: "PAIRS_SAVE_ERROR",
      sanitizedCause: err?.message || "Failed saving pair store",
      retryOutcome: "NOT_RETRYABLE"
    });
  }
}

loadPairs();

function generateRequestId(incoming) {
  if (incoming && typeof incoming === "string") {
    const cleaned = incoming.replace(/[^A-Za-z0-9_-]/g, "").slice(0, 64);
    if (cleaned.length >= 6) return cleaned;
  }
  return `req_${Date.now()}_${crypto.randomBytes(4).toString("hex")}`;
}

function generateCallId() {
  return `call_${Date.now()}_${crypto.randomBytes(5).toString("hex")}`;
}

function issueStreamTicket(pairId) {
  const now = Date.now();
  for (const [k, v] of streamTickets.entries()) {
    if (v.expiresAtMs < now) streamTickets.delete(k);
  }
  const ticket = crypto.randomBytes(24).toString("hex");
  streamTickets.set(ticket, { pairId, expiresAtMs: now + 6 * 3600 * 1000 });
  return ticket;
}

function verifyUploadPasswordConstantTime(candidatePassword) {
  const configured = process.env.UPLOAD_PASSWORD || "";
  if (!configured) {
    return { ok: false, reason: "NOT_CONFIGURED" };
  }
  if (!candidatePassword || typeof candidatePassword !== "string") {
    return { ok: false, reason: "INVALID" };
  }
  const digestA = crypto.createHash("sha256").update(configured, "utf8").digest();
  const digestB = crypto.createHash("sha256").update(candidatePassword, "utf8").digest();
  const match = crypto.timingSafeEqual(digestA, digestB);
  return { ok: match, reason: match ? "OK" : "INVALID" };
}

function getRoom(pairId) {
  if (!rooms.has(pairId)) {
    rooms.set(pairId, {
      pairId,
      sockets: new Map(),
      activeCall: null,
      rejoinCleanupTimer: null
    });
  }
  return rooms.get(pairId);
}

function computeLiveMediaPosition(media) {
  if (!media) return null;
  if (media.mode === "VPS_VIDEO" && media.isPlaying && media.updatedAtMs) {
    const elapsed = Math.max(0, Date.now() - media.updatedAtMs);
    return {
      ...media,
      positionMs: Math.round((media.positionMs || 0) + elapsed),
      updatedAtMs: Date.now()
    };
  }
  return { ...media };
}

function scanVideosSafe() {
  const entries = fs.readdirSync(VIDEO_DIR, { withFileTypes: true });
  const videos = [];
  for (const entry of entries) {
    if (!entry.isFile()) continue;
    const ext = path.extname(entry.name).toLowerCase();
    if (!ALLOWED_VIDEO_EXTS.has(ext)) continue;
    const resolved = path.resolve(VIDEO_DIR, entry.name);
    if (!resolved.startsWith(VIDEO_DIR + path.sep)) continue;
    const stat = fs.statSync(resolved);
    const id = "vid_" + crypto.createHash("sha256").update(entry.name).digest("hex").slice(0, 12);
    videos.push({
      id,
      title: path.basename(entry.name, ext).replace(/[_-]+/g, " "),
      fileName: entry.name,
      resolvedPath: resolved,
      format: ext.replace(".", "").toUpperCase(),
      sizeBytes: stat.size,
      updatedAtMs: Math.round(stat.mtimeMs)
    });
  }
  videos.sort((a, b) => b.updatedAtMs - a.updatedAtMs);
  return videos;
}

function buildIceServers(pairId) {
  const servers = [
    { urls: ["stun:stun.l.google.com:19302", "stun:stun1.l.google.com:19302"] }
  ];
  const turnUrls = (process.env.TURN_URLS || "")
    .split(",")
    .map((s) => s.trim())
    .filter(Boolean);
  if (turnUrls.length > 0) {
    if (process.env.TURN_STATIC_AUTH_SECRET) {
      const ttl = Math.floor(Date.now() / 1000) + 12 * 3600;
      const username = `${ttl}:${pairId}`;
      const credential = crypto
        .createHmac("sha1", process.env.TURN_STATIC_AUTH_SECRET)
        .update(username)
        .digest("base64");
      servers.push({ urls: turnUrls, username, credential });
    } else if (process.env.TURN_USERNAME && process.env.TURN_CREDENTIAL) {
      servers.push({
        urls: turnUrls,
        username: process.env.TURN_USERNAME,
        credential: process.env.TURN_CREDENTIAL
      });
    } else {
      servers.push({ urls: turnUrls });
    }
  }
  return servers;
}

const app = express();

// Correlation ID & Same-Origin / Android Client Headers
app.use((req, res, next) => {
  req.requestId = generateRequestId(req.headers["x-request-id"]);
  res.setHeader("X-Request-Id", req.requestId);
  const origin = req.headers.origin;
  if (origin) {
    res.setHeader("Access-Control-Allow-Origin", origin);
    res.setHeader("Vary", "Origin");
    res.setHeader("Access-Control-Allow-Headers", "Authorization, Content-Type, X-Request-Id, X-Upload-Password, X-Call-Id, Range");
    res.setHeader("Access-Control-Allow-Methods", "GET, POST, DELETE, OPTIONS");
    res.setHeader("Access-Control-Expose-Headers", "X-Request-Id, Content-Range, Accept-Ranges, Content-Length");
  }
  if (req.method === "OPTIONS") {
    return res.status(204).end();
  }
  next();
});

app.use(express.json({ limit: "2mb" }));

function authenticatePair(req, res, next) {
  const authHeader = req.headers.authorization || "";
  if (authHeader.startsWith("Bearer ")) {
    const rawToken = authHeader.slice(7).trim();
    const device = tokenHashToDevice.get(hashToken(rawToken));
    if (device) {
      req.authDevice = device;
      return next();
    }
  }
  const ticket = req.query?.ticket;
  if (ticket && typeof ticket === "string") {
    const entry = streamTickets.get(ticket);
    if (entry && entry.expiresAtMs > Date.now()) {
      req.authDevice = { pairId: entry.pairId, role: "PARTICIPANT_A" };
      return next();
    }
  }
  diagnostics.record({
    requestId: req.requestId,
    callId: req.headers["x-call-id"] || null,
    source: "VPS",
    category: "SERVER_HTTP",
    severity: "WARN",
    operation: `auth.rejected:${req.path}`,
    errorCode: "HTTP_401_UNAUTHORIZED",
    sanitizedCause: "Rejected unauthenticated request",
    retryOutcome: "NOT_RETRYABLE"
  });
  return res.status(401).json({ error: "Unauthorized pair credentials", requestId: req.requestId });
}

app.get("/api/health", (req, res) => {
  res.json({
    status: "ok",
    serverTimeMs: Date.now(),
    requestId: req.requestId,
    uploadProtected: Boolean(process.env.UPLOAD_PASSWORD),
    turnConfigured: Boolean(process.env.TURN_URLS)
  });
});

// Step 1 of one-time pairing: Generate 6-digit code
app.post("/api/pair/create", (req, res) => {
  const now = Date.now();
  for (const [k, v] of pendingPairCodes.entries()) {
    if (v.expiresAtMs < now) pendingPairCodes.delete(k);
  }
  const displayName = String(req.body?.displayName || "Partner 1").trim().slice(0, 40) || "Partner 1";
  const platform = ["ANDROID", "PWA"].includes(req.body?.platform) ? req.body.platform : "ANDROID";
  const deviceId = String(req.body?.deviceId || crypto.randomUUID()).replace(/[^A-Za-z0-9_-]/g, "").slice(0, 48);

  let code = "";
  do {
    code = String(crypto.randomInt(100000, 999999));
  } while (pendingPairCodes.has(code));

  const pairId = `pair_${crypto.randomBytes(8).toString("hex")}`;
  const creatorToken = `wt_${crypto.randomBytes(24).toString("hex")}`;
  const creatorEntry = {
    tokenHash: hashToken(creatorToken),
    deviceId,
    displayName,
    platform,
    role: "PARTICIPANT_A"
  };

  const pairRecord = {
    pairId,
    createdAtMs: now,
    devices: [creatorEntry]
  };
  pairsById.set(pairId, pairRecord);
  tokenHashToDevice.set(creatorEntry.tokenHash, { pairId, ...creatorEntry });
  savePairs();

  pendingPairCodes.set(code, {
    code,
    pairId,
    expiresAtMs: now + 15 * 60 * 1000
  });

  diagnostics.record({
    pairId,
    requestId: req.requestId,
    source: "VPS",
    category: "CONNECTION",
    severity: "INFO",
    operation: "pair.create_code",
    sanitizedCause: `Created one-time pairing code for ${platform}`,
    retryOutcome: "NONE"
  });

  res.json({
    requestId: req.requestId,
    code,
    pairId,
    pairToken: creatorToken,
    role: "PARTICIPANT_A",
    expiresAtMs: now + 15 * 60 * 1000
  });
});

// Step 2 of one-time pairing: Second person joins via 6-digit code or QR PWA link
app.post("/api/pair/join", (req, res) => {
  const code = String(req.body?.code || "").replace(/\D/g, "");
  const pending = pendingPairCodes.get(code);
  if (!pending || pending.expiresAtMs < Date.now()) {
    diagnostics.record({
      requestId: req.requestId,
      source: "VPS",
      category: "CONNECTION",
      severity: "WARN",
      operation: "pair.join_code",
      errorCode: "PAIR_CODE_INVALID_OR_EXPIRED",
      sanitizedCause: "Attempted join with invalid or expired 6-digit pairing code",
      retryOutcome: "NOT_RETRYABLE"
    });
    return res.status(400).json({
      error: "Pairing code is invalid or expired. Generate a fresh 6-digit code.",
      errorCode: "PAIR_CODE_INVALID_OR_EXPIRED",
      requestId: req.requestId
    });
  }

  const pairRecord = pairsById.get(pending.pairId);
  if (!pairRecord) {
    pendingPairCodes.delete(code);
    return res.status(404).json({ error: "Pair session not found", requestId: req.requestId });
  }

  const displayName = String(req.body?.displayName || "Partner 2").trim().slice(0, 40) || "Partner 2";
  const platform = ["ANDROID", "PWA"].includes(req.body?.platform) ? req.body.platform : "PWA";
  const deviceId = String(req.body?.deviceId || crypto.randomUUID()).replace(/[^A-Za-z0-9_-]/g, "").slice(0, 48);
  const joinerToken = `wt_${crypto.randomBytes(24).toString("hex")}`;

  // Replace any previous second device slot cleanly
  pairRecord.devices = pairRecord.devices.filter((d) => d.role === "PARTICIPANT_A");
  const joinerEntry = {
    tokenHash: hashToken(joinerToken),
    deviceId,
    displayName,
    platform,
    role: "PARTICIPANT_B"
  };
  pairRecord.devices.push(joinerEntry);
  tokenHashToDevice.set(joinerEntry.tokenHash, { pairId: pairRecord.pairId, ...joinerEntry });
  pendingPairCodes.delete(code);
  savePairs();

  const creator = pairRecord.devices.find((d) => d.role === "PARTICIPANT_A");
  const room = getRoom(pairRecord.pairId);
  const creatorSocket = room.sockets.get("PARTICIPANT_A");
  if (creatorSocket && creatorSocket.readyState === 1) {
    creatorSocket.send(
      JSON.stringify({
        type: "pair:completed",
        partner: {
          displayName: joinerEntry.displayName,
          platform: joinerEntry.platform,
          online: false
        }
      })
    );
  }

  diagnostics.record({
    pairId: pairRecord.pairId,
    requestId: req.requestId,
    source: "VPS",
    category: "CONNECTION",
    severity: "INFO",
    operation: "pair.completed",
    sanitizedCause: `Two devices paired permanently (${creator?.platform || "ANDROID"} + ${platform})`,
    retryOutcome: "NONE"
  });

  res.json({
    requestId: req.requestId,
    pairId: pairRecord.pairId,
    pairToken: joinerToken,
    role: "PARTICIPANT_B",
    partner: {
      displayName: creator?.displayName || "Partner 1",
      platform: creator?.platform || "ANDROID",
      online: Boolean(creatorSocket && creatorSocket.readyState === 1)
    }
  });
});

app.get("/api/pair/status", authenticatePair, (req, res) => {
  const { pairId, role } = req.authDevice;
  const pairRecord = pairsById.get(pairId);
  if (!pairRecord) {
    return res.status(404).json({ error: "Pair not found", requestId: req.requestId });
  }
  const partnerRole = role === "PARTICIPANT_A" ? "PARTICIPANT_B" : "PARTICIPANT_A";
  const partner = pairRecord.devices.find((d) => d.role === partnerRole) || null;
  const room = getRoom(pairId);
  const partnerWs = room.sockets.get(partnerRole);

  res.json({
    requestId: req.requestId,
    pairId,
    role,
    isPaired: Boolean(partner),
    partner: partner
      ? {
          displayName: partner.displayName,
          platform: partner.platform,
          online: Boolean(partnerWs && partnerWs.readyState === 1)
        }
      : null,
    activeCall: room.activeCall
      ? {
          callId: room.activeCall.callId,
          sharerRole: room.activeCall.sharerRole,
          sharedMedia: computeLiveMediaPosition(room.activeCall.sharedMedia)
        }
      : null
  });
});

app.get("/api/webrtc/config", authenticatePair, (req, res) => {
  res.json({
    requestId: req.requestId,
    iceServers: buildIceServers(req.authDevice.pairId)
  });
});

app.get("/api/videos", authenticatePair, (req, res) => {
  const videos = scanVideosSafe();
  const ticket = issueStreamTicket(req.authDevice.pairId);
  res.json({
    requestId: req.requestId,
    streamTicket: ticket,
    videos: videos.map((v) => ({
      id: v.id,
      title: v.title,
      format: v.format,
      sizeBytes: v.sizeBytes,
      updatedAtMs: v.updatedAtMs,
      streamPath: `/api/videos/${v.id}/stream`
    }))
  });
});

app.get("/api/videos/:id/stream", authenticatePair, (req, res) => {
  const videos = scanVideosSafe();
  const target = videos.find((v) => v.id === req.params.id);
  if (!target) {
    diagnostics.record({
      pairId: req.authDevice.pairId,
      requestId: req.requestId,
      callId: req.headers["x-call-id"] || null,
      source: "VPS",
      category: "VIDEO_PLAYBACK",
      severity: "ERROR",
      operation: "vps.video_stream",
      errorCode: "VIDEO_NOT_FOUND",
      sanitizedCause: `Requested video ID ${req.params.id} does not exist`,
      retryOutcome: "NOT_RETRYABLE"
    });
    return res.status(404).json({ error: "Video not found", requestId: req.requestId });
  }

  const stat = fs.statSync(target.resolvedPath);
  const fileSize = stat.size;
  const ext = path.extname(target.fileName).toLowerCase();
  const mimeMap = {
    ".mp4": "video/mp4",
    ".m4v": "video/mp4",
    ".webm": "video/webm",
    ".mkv": "video/x-matroska",
    ".mov": "video/quicktime"
  };
  const contentType = mimeMap[ext] || "application/octet-stream";
  const range = req.headers.range;

  if (range) {
    const match = /^bytes=(\d*)-(\d*)$/.exec(range.trim());
    if (!match) {
      res.setHeader("Content-Range", `bytes */${fileSize}`);
      return res.status(416).end();
    }
    const start = match[1] ? parseInt(match[1], 10) : 0;
    const end = match[2] ? Math.min(parseInt(match[2], 10), fileSize - 1) : fileSize - 1;
    if (start >= fileSize || start > end) {
      res.setHeader("Content-Range", `bytes */${fileSize}`);
      return res.status(416).end();
    }
    const chunkSize = end - start + 1;
    res.writeHead(206, {
      "Content-Range": `bytes ${start}-${end}/${fileSize}`,
      "Accept-Ranges": "bytes",
      "Content-Length": chunkSize,
      "Content-Type": contentType
    });
    const stream = fs.createReadStream(target.resolvedPath, { start, end });
    stream.on("error", (streamErr) => {
      diagnostics.record({
        pairId: req.authDevice.pairId,
        requestId: req.requestId,
        source: "VPS",
        category: "VIDEO_PLAYBACK",
        severity: "ERROR",
        operation: "vps.video_range_read",
        errorCode: "STREAM_READ_IO_ERROR",
        sanitizedCause: streamErr?.message || "Disk stream read failed",
        retryOutcome: "RETRY_SCHEDULED"
      });
      if (!res.headersSent) res.status(500).end();
      else res.destroy();
    });
    return stream.pipe(res);
  }

  res.writeHead(200, {
    "Accept-Ranges": "bytes",
    "Content-Length": fileSize,
    "Content-Type": contentType
  });
  const stream = fs.createReadStream(target.resolvedPath);
  stream.on("error", (streamErr) => {
    diagnostics.record({
      pairId: req.authDevice.pairId,
      requestId: req.requestId,
      source: "VPS",
      category: "VIDEO_PLAYBACK",
      severity: "ERROR",
      operation: "vps.video_full_read",
      errorCode: "STREAM_READ_IO_ERROR",
      sanitizedCause: streamErr?.message || "Disk stream read failed",
      retryOutcome: "RETRY_SCHEDULED"
    });
    if (!res.headersSent) res.status(500).end();
    else res.destroy();
  });
  return stream.pipe(res);
});

// Password-protected streaming upload (UPLOAD_PASSWORD checked solely on VPS)
app.post("/api/videos/upload", authenticatePair, (req, res) => {
  const callId = req.headers["x-call-id"] || null;
  const suppliedPassword = req.headers["x-upload-password"] || "";
  const pwCheck = verifyUploadPasswordConstantTime(suppliedPassword);

  if (!pwCheck.ok) {
    const code =
      pwCheck.reason === "NOT_CONFIGURED"
        ? "UPLOAD_PASSWORD_NOT_CONFIGURED_ON_VPS"
        : "UPLOAD_PASSWORD_REJECTED";
    const status = pwCheck.reason === "NOT_CONFIGURED" ? 503 : 403;
    diagnostics.record({
      pairId: req.authDevice.pairId,
      callId,
      requestId: req.requestId,
      source: "VPS",
      category: "VPS_UPLOAD",
      severity: "ERROR",
      operation: "vps.video_upload_auth",
      errorCode: code,
      sanitizedCause:
        pwCheck.reason === "NOT_CONFIGURED"
          ? "VPS UPLOAD_PASSWORD is not configured in server .env"
          : "Upload rejected due to invalid VPS upload password",
      retryOutcome: "NOT_RETRYABLE"
    });
    return res.status(status).json({
      error:
        pwCheck.reason === "NOT_CONFIGURED"
          ? "UPLOAD_PASSWORD is not configured on the VPS yet."
          : "Incorrect VPS upload password.",
      errorCode: code,
      requestId: req.requestId
    });
  }

  let busboy;
  try {
    busboy = Busboy({
      headers: req.headers,
      limits: { files: 1, fileSize: MAX_UPLOAD_BYTES }
    });
  } catch (err) {
    diagnostics.record({
      pairId: req.authDevice.pairId,
      callId,
      requestId: req.requestId,
      source: "VPS",
      category: "VPS_UPLOAD",
      severity: "ERROR",
      operation: "vps.video_upload_parse",
      errorCode: "INVALID_MULTIPART_REQUEST",
      sanitizedCause: err?.message || "Invalid multipart headers",
      retryOutcome: "NOT_RETRYABLE"
    });
    return res.status(400).json({
      error: "Invalid upload payload",
      errorCode: "INVALID_MULTIPART_REQUEST",
      requestId: req.requestId
    });
  }

  let savedFilePath = null;
  let finalVideoId = null;
  let uploadError = null;
  let receivedFile = false;

  busboy.on("file", (_fieldname, fileStream, info) => {
    receivedFile = true;
    const rawName = path.basename(info?.filename || `video_${Date.now()}.mp4`);
    const ext = path.extname(rawName).toLowerCase() || ".mp4";
    if (!ALLOWED_VIDEO_EXTS.has(ext)) {
      uploadError = {
        status: 415,
        code: "UNSUPPORTED_VIDEO_FORMAT",
        message: "Unsupported video extension. Use MP4, MKV, WebM, MOV, or M4V."
      };
      fileStream.resume();
      return;
    }

    const baseStem = path
      .basename(rawName, ext)
      .replace(/[^A-Za-z0-9._ -]/g, "_")
      .trim()
      .slice(0, 80) || `video_${Date.now()}`;
    const safeName = `${baseStem}${ext}`;
    const resolvedDest = path.resolve(VIDEO_DIR, safeName);

    if (!resolvedDest.startsWith(VIDEO_DIR + path.sep)) {
      uploadError = {
        status: 400,
        code: "INVALID_UPLOAD_FILENAME",
        message: "Invalid upload destination"
      };
      fileStream.resume();
      return;
    }

    savedFilePath = resolvedDest;
    finalVideoId = "vid_" + crypto.createHash("sha256").update(safeName).digest("hex").slice(0, 12);
    const writeStream = fs.createWriteStream(resolvedDest);

    fileStream.on("limit", () => {
      uploadError = {
        status: 413,
        code: "UPLOAD_SIZE_LIMIT_EXCEEDED",
        message: "Video exceeds VPS MAX_UPLOAD_GB limit"
      };
      writeStream.destroy();
      try {
        if (fs.existsSync(resolvedDest)) fs.unlinkSync(resolvedDest);
      } catch (_unlinkErr) {
        // Handled in finish/error
      }
    });

    writeStream.on("error", (wErr) => {
      uploadError = {
        status: 500,
        code: "VPS_DISK_WRITE_ERROR",
        message: redactText(wErr?.message || "Failed writing video to VPS storage")
      };
    });

    fileStream.pipe(writeStream);
  });

  busboy.on("error", (bbErr) => {
    uploadError = {
      status: 500,
      code: "UPLOAD_STREAM_INTERRUPTED",
      message: redactText(bbErr?.message || "Upload stream interrupted")
    };
  });

  busboy.on("finish", () => {
    if (!receivedFile && !uploadError) {
      uploadError = {
        status: 400,
        code: "NO_VIDEO_FILE_PROVIDED",
        message: "No video file attached to upload"
      };
    }

    if (uploadError) {
      if (savedFilePath && fs.existsSync(savedFilePath)) {
        try {
          fs.unlinkSync(savedFilePath);
        } catch (cleanupErr) {
          diagnostics.record({
            pairId: req.authDevice.pairId,
            callId,
            requestId: req.requestId,
            source: "VPS",
            category: "VPS_UPLOAD",
            severity: "WARN",
            operation: "vps.video_upload_cleanup",
            errorCode: "PARTIAL_FILE_CLEANUP_FAILED",
            sanitizedCause: cleanupErr?.message || "Could not remove partial upload",
            retryOutcome: "NONE"
          });
        }
      }

      diagnostics.record({
        pairId: req.authDevice.pairId,
        callId,
        requestId: req.requestId,
        source: "VPS",
        category: "VPS_UPLOAD",
        severity: "ERROR",
        operation: "vps.video_upload",
        errorCode: uploadError.code,
        sanitizedCause: uploadError.message,
        retryOutcome: uploadError.status >= 500 ? "RETRY_SCHEDULED" : "NOT_RETRYABLE"
      });
      return res.status(uploadError.status).json({
        error: uploadError.message,
        errorCode: uploadError.code,
        requestId: req.requestId
      });
    }

    diagnostics.record({
      pairId: req.authDevice.pairId,
      callId,
      requestId: req.requestId,
      source: "VPS",
      category: "VPS_UPLOAD",
      severity: "INFO",
      operation: "vps.video_upload_complete",
      sanitizedCause: `Stored uploaded video (${finalVideoId}) in VPS library`,
      retryOutcome: "NONE"
    });

    // Notify connected devices so VPS Video Library updates live
    const room = getRoom(req.authDevice.pairId);
    for (const ws of room.sockets.values()) {
      if (ws.readyState === 1) {
        ws.send(JSON.stringify({ type: "library:updated", videoId: finalVideoId }));
      }
    }

    return res.status(201).json({
      requestId: req.requestId,
      videoId: finalVideoId,
      status: "uploaded"
    });
  });

  req.pipe(busboy);
});

// Shared Diagnostics Contract endpoints (Offline batch flush + Merged Redacted Timeline Export)
app.post("/api/diagnostics/batch", authenticatePair, (req, res) => {
  const clientSentAtMs = Number(req.body?.clientSentAtMs || Date.now());
  const clockOffsetMs = Number.isFinite(clientSentAtMs) ? Date.now() - clientSentAtMs : 0;
  const events = Array.isArray(req.body?.events) ? req.body.events : [];

  const acceptedEventIds = diagnostics.ingestBatch(events, {
    pairId: req.authDevice.pairId,
    participantRole: req.authDevice.role,
    clockOffsetMs: Math.abs(clockOffsetMs) < 24 * 3600 * 1000 ? clockOffsetMs : 0
  });

  res.json({
    requestId: req.requestId,
    acceptedCount: acceptedEventIds.length,
    acceptedEventIds
  });
});

app.get("/api/diagnostics/calls", authenticatePair, (req, res) => {
  const summary = diagnostics.listCallsForPair(req.authDevice.pairId);
  res.json({
    requestId: req.requestId,
    ...summary
  });
});

app.get("/api/diagnostics/merged", authenticatePair, (req, res) => {
  const callId = req.query.callId ? String(req.query.callId) : null;
  const requestIdFilter = req.query.filterRequestId ? String(req.query.filterRequestId) : null;
  const includeRecentPreCall = req.query.includePreCall !== "false";

  const merged = diagnostics.getMergedTimeline({
    pairId: req.authDevice.pairId,
    callId,
    requestId: requestIdFilter,
    includeRecentPreCall
  });

  res.json({
    requestId: req.requestId,
    ...merged
  });
});

// Serve Companion PWA static files
const publicDir = path.join(__dirname, "public");
app.use(express.static(publicDir));

// SPA fallback for Companion PWA
app.get("*", (req, res, next) => {
  if (req.path.startsWith("/api/")) return next();
  const indexHtml = path.join(publicDir, "index.html");
  if (fs.existsSync(indexHtml)) {
    return res.sendFile(indexHtml);
  }
  return res.status(404).send("Watch Together Companion PWA bundle missing.");
});

// Global Express 5xx error handler — ZERO silent server failures
app.use((err, req, res, _next) => {
  const status = Number(err?.status || 500);
  const code = err?.code ? String(err.code) : `HTTP_${status}`;
  diagnostics.record({
    pairId: req.authDevice?.pairId || "UNPAIRED",
    callId: req.headers?.["x-call-id"] || null,
    requestId: req.requestId,
    source: "VPS",
    category: "SERVER_HTTP",
    severity: "ERROR",
    operation: `http.${req.method.toLowerCase()}_${req.path}`,
    errorCode: code,
    sanitizedCause: err?.message || "Unhandled Express server error",
    retryOutcome: status >= 500 ? "RETRY_SCHEDULED" : "NOT_RETRYABLE"
  });
  if (!res.headersSent) {
    res.status(status).json({
      error: redactText(err?.message || "Internal server error"),
      errorCode: code,
      requestId: req.requestId
    });
  }
});

const server = http.createServer(app);
const wss = new WebSocketServer({ server, path: "/ws" });

function broadcastPresence(pairId) {
  const pairRecord = pairsById.get(pairId);
  if (!pairRecord) return;
  const room = getRoom(pairId);

  for (const role of ["PARTICIPANT_A", "PARTICIPANT_B"]) {
    const ws = room.sockets.get(role);
    if (!ws || ws.readyState !== 1) continue;
    const partnerRole = role === "PARTICIPANT_A" ? "PARTICIPANT_B" : "PARTICIPANT_A";
    const partnerDevice = pairRecord.devices.find((d) => d.role === partnerRole) || null;
    const partnerWs = room.sockets.get(partnerRole);
    ws.send(
      JSON.stringify({
        type: "presence:state",
        serverTimeMs: Date.now(),
        partner: partnerDevice
          ? {
              displayName: partnerDevice.displayName,
              platform: partnerDevice.platform,
              online: Boolean(partnerWs && partnerWs.readyState === 1)
            }
          : null,
        activeCall: room.activeCall
          ? {
              callId: room.activeCall.callId,
              state: room.activeCall.state,
              sharerRole: room.activeCall.sharerRole,
              sharedMedia: computeLiveMediaPosition(room.activeCall.sharedMedia)
            }
          : null
      })
    );
  }
}

function sendToPartner(room, senderRole, payload) {
  const partnerRole = senderRole === "PARTICIPANT_A" ? "PARTICIPANT_B" : "PARTICIPANT_A";
  const partnerWs = room.sockets.get(partnerRole);
  if (partnerWs && partnerWs.readyState === 1) {
    partnerWs.send(JSON.stringify(payload));
    return true;
  }
  return false;
}

wss.on("connection", (ws, req) => {
  const url = new URL(req.url, `http://${req.headers.host || "localhost"}`);
  const token = url.searchParams.get("token") || "";
  const requestId = generateRequestId(url.searchParams.get("requestId"));
  const auth = tokenHashToDevice.get(hashToken(token));

  if (!auth) {
    diagnostics.record({
      requestId,
      source: "VPS",
      category: "CONNECTION",
      severity: "WARN",
      operation: "signaling.ws_auth_rejected",
      errorCode: "WS_AUTH_REJECTED",
      sanitizedCause: "Rejected WebSocket connection with unknown pair token",
      retryOutcome: "NOT_RETRYABLE"
    });
    ws.close(4001, "Unauthorized");
    return;
  }

  const { pairId, role, displayName, platform } = auth;
  const room = getRoom(pairId);

  const existing = room.sockets.get(role);
  if (existing && existing !== ws && existing.readyState === 1) {
    existing.close(4000, "Replaced by newer connection");
  }
  room.sockets.set(role, ws);
  ws.isAlive = true;

  diagnostics.record({
    pairId,
    callId: room.activeCall?.callId || null,
    requestId,
    source: "VPS",
    participantRole: role,
    category: "CONNECTION",
    severity: "INFO",
    operation: "signaling.ws_connected",
    sanitizedCause: `${platform} participant connected to signaling`,
    retryOutcome: "NONE"
  });

  broadcastPresence(pairId);

  ws.on("pong", () => {
    ws.isAlive = true;
  });

  ws.on("message", (rawBuf) => {
    let msg;
    try {
      msg = JSON.parse(String(rawBuf));
    } catch (parseErr) {
      diagnostics.record({
        pairId,
        callId: room.activeCall?.callId || null,
        source: "VPS",
        participantRole: role,
        category: "CONNECTION",
        severity: "WARN",
        operation: "signaling.ws_message_parse",
        errorCode: "WS_INVALID_JSON",
        sanitizedCause: parseErr?.message || "Invalid JSON frame",
        retryOutcome: "NONE"
      });
      return;
    }

    const msgReqId = generateRequestId(msg.requestId);

    try {
      switch (msg.type) {
        case "clock:ping": {
          ws.send(
            JSON.stringify({
              type: "clock:pong",
              clientSentAtMs: msg.clientSentAtMs,
              serverTimeMs: Date.now()
            })
          );
          break;
        }

        case "call:invite": {
          if (room.rejoinCleanupTimer) {
            clearTimeout(room.rejoinCleanupTimer);
            room.rejoinCleanupTimer = null;
          }
          // Server-issued authoritative Call ID shared across Android, Companion PWA, and VPS
          const callId = room.activeCall?.callId || generateCallId();
          room.activeCall = {
            callId,
            callerRole: role,
            state: "RINGING",
            createdAtMs: Date.now(),
            sharerRole: null,
            sharedMedia: null,
            endedByUser: false
          };
          diagnostics.updateActiveCallContext(pairId, callId);

          const delivered = sendToPartner(room, role, {
            type: "call:incoming",
            callId,
            requestId: msgReqId,
            callerName: displayName,
            callerPlatform: platform,
            iceServers: buildIceServers(pairId)
          });

          ws.send(
            JSON.stringify({
              type: "call:ringing",
              callId,
              requestId: msgReqId,
              partnerOnline: delivered,
              iceServers: buildIceServers(pairId)
            })
          );

          diagnostics.record({
            pairId,
            callId,
            requestId: msgReqId,
            source: "VPS",
            participantRole: role,
            category: "CONNECTION",
            severity: delivered ? "INFO" : "WARN",
            operation: "call.invite_issued",
            errorCode: delivered ? null : "PARTNER_OFFLINE",
            sanitizedCause: delivered
              ? `Issued server callId ${callId} and rang partner`
              : "Attempted direct call while partner was offline",
            retryOutcome: "NONE"
          });
          break;
        }

        case "call:accept": {
          if (!room.activeCall || (msg.callId && msg.callId !== room.activeCall.callId)) {
            ws.send(
              JSON.stringify({
                type: "call:error",
                errorCode: "CALL_NO_LONGER_ACTIVE",
                message: "Call is no longer active"
              })
            );
            break;
          }
          room.activeCall.state = "ACTIVE";
          diagnostics.record({
            pairId,
            callId: room.activeCall.callId,
            requestId: msgReqId,
            source: "VPS",
            participantRole: role,
            category: "CONNECTION",
            severity: "INFO",
            operation: "call.accepted",
            sanitizedCause: `${platform} accepted call`,
            retryOutcome: "NONE"
          });
          sendToPartner(room, role, {
            type: "call:accepted",
            callId: room.activeCall.callId,
            calleeName: displayName,
            calleePlatform: platform
          });
          break;
        }

        case "call:decline": {
          const callId = room.activeCall?.callId || msg.callId || null;
          diagnostics.record({
            pairId,
            callId,
            requestId: msgReqId,
            source: "VPS",
            participantRole: role,
            category: "CONNECTION",
            severity: "INFO",
            operation: "call.declined",
            sanitizedCause: "Participant declined incoming call",
            retryOutcome: "NONE"
          });
          room.activeCall = null;
          diagnostics.updateActiveCallContext(pairId, null);
          sendToPartner(room, role, {
            type: "call:declined",
            callId
          });
          break;
        }

        case "call:rejoin": {
          if (!room.activeCall || room.activeCall.endedByUser) {
            ws.send(
              JSON.stringify({
                type: "call:ended",
                callId: msg.callId || null,
                reason: "CALL_ALREADY_ENDED"
              })
            );
            break;
          }
          if (room.rejoinCleanupTimer) {
            clearTimeout(room.rejoinCleanupTimer);
            room.rejoinCleanupTimer = null;
          }
          room.activeCall.state = "ACTIVE";
          const liveMedia = computeLiveMediaPosition(room.activeCall.sharedMedia);
          diagnostics.record({
            pairId,
            callId: room.activeCall.callId,
            requestId: msgReqId,
            source: "VPS",
            participantRole: role,
            category: "CONNECTION",
            severity: "RECOVERY",
            operation: "call.rejoin_succeeded",
            sanitizedCause: `${platform} rejoined active call and received synced media snapshot`,
            retryOutcome: "RETRY_SUCCEEDED"
          });
          ws.send(
            JSON.stringify({
              type: "call:rejoined_state",
              callId: room.activeCall.callId,
              iceServers: buildIceServers(pairId),
              sharerRole: room.activeCall.sharerRole,
              sharedMedia: liveMedia
            })
          );
          sendToPartner(room, role, {
            type: "call:partner_rejoined",
            callId: room.activeCall.callId,
            shouldCreateIceRestartOffer: true
          });
          break;
        }

        case "call:end": {
          const callId = room.activeCall?.callId || msg.callId || null;
          if (room.activeCall) {
            room.activeCall.endedByUser = true;
          }
          room.activeCall = null;
          diagnostics.updateActiveCallContext(pairId, null);
          diagnostics.record({
            pairId,
            callId,
            requestId: msgReqId,
            source: "VPS",
            participantRole: role,
            category: "CONNECTION",
            severity: "INFO",
            operation: "call.ended_by_user",
            sanitizedCause: "Participant tapped End Call",
            retryOutcome: "NONE"
          });
          sendToPartner(room, role, {
            type: "call:ended",
            callId,
            endedByPartner: true
          });
          break;
        }

        // WebRTC SDP & ICE relay (NEVER logs SDP or candidate payloads!)
        case "webrtc:offer":
        case "webrtc:answer":
        case "webrtc:ice":
        case "peer:media_state": {
          sendToPartner(room, role, {
            ...msg,
            callId: room.activeCall?.callId || msg.callId || null,
            fromRole: role
          });
          break;
        }

        // Single-sharer lock: Screen Share or VPS Video Watch Party
        case "share:start": {
          if (!room.activeCall) break;
          const requestedMode = msg.mode === "SCREEN" ? "SCREEN" : "VPS_VIDEO";
          if (
            requestedMode === "SCREEN" &&
            room.activeCall.sharerRole &&
            room.activeCall.sharerRole !== role &&
            room.activeCall.sharedMedia?.mode === "SCREEN"
          ) {
            ws.send(
              JSON.stringify({
                type: "share:denied",
                callId: room.activeCall.callId,
                errorCode: "PARTNER_ALREADY_SHARING_SCREEN",
                message: "Your partner is currently sharing their screen."
              })
            );
            diagnostics.record({
              pairId,
              callId: room.activeCall.callId,
              requestId: msgReqId,
              source: "VPS",
              participantRole: role,
              category: "SCREEN_CAPTURE",
              severity: "WARN",
              operation: "share.lock_conflict",
              errorCode: "PARTNER_ALREADY_SHARING_SCREEN",
              sanitizedCause: "Blocked simultaneous screen share while partner holds share lock",
              retryOutcome: "NOT_RETRYABLE"
            });
            break;
          }

          room.activeCall.sharerRole = role;
          if (requestedMode === "SCREEN") {
            room.activeCall.sharedMedia = {
              mode: "SCREEN",
              sharerRole: role,
              hasScreenAudio: Boolean(msg.hasScreenAudio),
              updatedAtMs: Date.now()
            };
          } else {
            room.activeCall.sharedMedia = {
              mode: "VPS_VIDEO",
              sharerRole: role,
              videoId: String(msg.videoId || ""),
              videoTitle: String(msg.videoTitle || "Shared Video").slice(0, 80),
              isPlaying: true,
              positionMs: Number(msg.positionMs || 0),
              updatedAtMs: Date.now()
            };
          }

          diagnostics.record({
            pairId,
            callId: room.activeCall.callId,
            requestId: msgReqId,
            source: "VPS",
            participantRole: role,
            category: requestedMode === "SCREEN" ? "SCREEN_CAPTURE" : "VIDEO_PLAYBACK",
            severity: "INFO",
            operation: `share.started_${requestedMode.toLowerCase()}`,
            sanitizedCause:
              requestedMode === "SCREEN"
                ? `Started full screen share (audio=${Boolean(msg.hasScreenAudio)})`
                : `Started synced VPS video (${room.activeCall.sharedMedia.videoId})`,
            retryOutcome: "NONE"
          });

          const broadcastPayload = {
            type: "share:state",
            callId: room.activeCall.callId,
            sharerRole: role,
            sharedMedia: room.activeCall.sharedMedia
          };
          ws.send(JSON.stringify(broadcastPayload));
          sendToPartner(room, role, broadcastPayload);
          break;
        }

        case "share:stop": {
          if (!room.activeCall) break;
          const prevMode = room.activeCall.sharedMedia?.mode || "UNKNOWN";
          room.activeCall.sharerRole = null;
          room.activeCall.sharedMedia = null;

          diagnostics.record({
            pairId,
            callId: room.activeCall.callId,
            requestId: msgReqId,
            source: "VPS",
            participantRole: role,
            category: prevMode === "SCREEN" ? "SCREEN_CAPTURE" : "VIDEO_PLAYBACK",
            severity: "INFO",
            operation: "share.stopped",
            sanitizedCause: "Stopped shared content; returned to normal video call",
            retryOutcome: "NONE"
          });

          const stopPayload = {
            type: "share:state",
            callId: room.activeCall.callId,
            sharerRole: null,
            sharedMedia: null
          };
          ws.send(JSON.stringify(stopPayload));
          sendToPartner(room, role, stopPayload);
          break;
        }

        case "sync:playback": {
          if (!room.activeCall || room.activeCall.sharedMedia?.mode !== "VPS_VIDEO") break;
          const action = ["PLAY", "PAUSE", "SEEK", "BUFFERING", "HEARTBEAT"].includes(msg.action)
            ? msg.action
            : "HEARTBEAT";
          const pos = Math.max(0, Math.round(Number(msg.positionMs || 0)));
          const playing = Boolean(msg.isPlaying);

          room.activeCall.sharedMedia.positionMs = pos;
          room.activeCall.sharedMedia.isPlaying = playing;
          room.activeCall.sharedMedia.updatedAtMs = Date.now();

          if (action === "BUFFERING") {
            diagnostics.record({
              pairId,
              callId: room.activeCall.callId,
              requestId: msgReqId,
              source: "VPS",
              participantRole: role,
              category: "BUFFERING",
              severity: "WARN",
              operation: "sync.partner_buffering",
              sanitizedCause: `Participant reported video buffering at ${pos}ms`,
              retryOutcome: "RETRY_SCHEDULED"
            });
          }

          sendToPartner(room, role, {
            type: "sync:playback",
            callId: room.activeCall.callId,
            actorRole: role,
            action,
            videoId: room.activeCall.sharedMedia.videoId,
            positionMs: pos,
            isPlaying: playing,
            serverSentAtMs: Date.now()
          });
          break;
        }

        default:
          break;
      }
    } catch (handlerErr) {
      diagnostics.record({
        pairId,
        callId: room.activeCall?.callId || null,
        requestId: msgReqId,
        source: "VPS",
        participantRole: role,
        category: "UNHANDLED_EXCEPTION",
        severity: "ERROR",
        operation: `ws.handler_${msg?.type || "unknown"}`,
        errorCode: "WS_HANDLER_EXCEPTION",
        sanitizedCause: handlerErr?.message || "Unhandled WebSocket message exception",
        retryOutcome: "RECOVERED"
      });
    }
  });

  ws.on("close", (code) => {
    if (room.sockets.get(role) === ws) {
      room.sockets.delete(role);
    }
    const activeCall = room.activeCall;
    if (activeCall && !activeCall.endedByUser) {
      diagnostics.record({
        pairId,
        callId: activeCall.callId,
        source: "VPS",
        participantRole: role,
        category: "CONNECTION",
        severity: "WARN",
        operation: "signaling.participant_disconnected_mid_call",
        errorCode: `WS_CLOSE_${code || 1006}`,
        sanitizedCause: `${platform} disconnected during active call; holding room state for seamless rejoin`,
        retryOutcome: "RETRY_SCHEDULED"
      });
      sendToPartner(room, role, {
        type: "call:partner_reconnecting",
        callId: activeCall.callId
      });
      if (room.sockets.size === 0 && !room.rejoinCleanupTimer) {
        room.rejoinCleanupTimer = setTimeout(() => {
          if (room.sockets.size === 0 && room.activeCall) {
            diagnostics.record({
              pairId,
              callId: room.activeCall.callId,
              source: "VPS",
              category: "CONNECTION",
              severity: "WARN",
              operation: "call.rejoin_window_expired",
              errorCode: "REJOIN_TIMEOUT_EXPIRED",
              sanitizedCause: "Both participants remained offline past 5-minute rejoin window",
              retryOutcome: "RETRY_EXHAUSTED"
            });
            room.activeCall = null;
            diagnostics.updateActiveCallContext(pairId, null);
          }
        }, 5 * 60 * 1000);
      }
    }
    broadcastPresence(pairId);
  });

  ws.on("error", (wsErr) => {
    diagnostics.record({
      pairId,
      callId: room.activeCall?.callId || null,
      source: "VPS",
      participantRole: role,
      category: "CONNECTION",
      severity: "ERROR",
      operation: "signaling.ws_socket_error",
      errorCode: wsErr?.code || "WS_SOCKET_ERROR",
      sanitizedCause: wsErr?.message || "WebSocket transport error",
      retryOutcome: "RETRY_SCHEDULED"
    });
  });
});

// Keepalive ping to detect silent cellular NAT drops quickly
const heartbeatInterval = setInterval(() => {
  for (const ws of wss.clients) {
    if (ws.isAlive === false) {
      ws.terminate();
      continue;
    }
    ws.isAlive = false;
    ws.ping();
  }
}, 20000);

// Process-wide uncaught exception & clean shutdown hooks
process.on("uncaughtException", (err) => {
  diagnostics.record({
    source: "VPS",
    category: "UNHANDLED_EXCEPTION",
    severity: "ERROR",
    operation: "process.uncaughtException",
    errorCode: err?.code || "NODE_UNCAUGHT_EXCEPTION",
    sanitizedCause: err?.message || "Uncaught Node.js exception",
    retryOutcome: "NOT_RETRYABLE"
  });
});

process.on("unhandledRejection", (reason) => {
  diagnostics.record({
    source: "VPS",
    category: "UNHANDLED_EXCEPTION",
    severity: "ERROR",
    operation: "process.unhandledRejection",
    errorCode: "NODE_UNHANDLED_REJECTION",
    sanitizedCause: reason instanceof Error ? reason.message : String(reason),
    retryOutcome: "RECOVERED"
  });
});

function gracefulShutdown(signal) {
  clearInterval(heartbeatInterval);
  diagnostics.record({
    source: "VPS",
    category: "PROCESS_LIFECYCLE",
    severity: "INFO",
    operation: "server.graceful_shutdown",
    sanitizedCause: `Received ${signal}; persisted clean shutdown state`,
    retryOutcome: "NONE"
  });
  diagnostics.markCleanShutdown();
  server.close(() => process.exit(0));
  setTimeout(() => process.exit(0), 2000).unref();
}

process.on("SIGTERM", () => gracefulShutdown("SIGTERM"));
process.on("SIGINT", () => gracefulShutdown("SIGINT"));

if (require.main === module) {
  server.listen(PORT, "0.0.0.0", () => {
    diagnostics.record({
      source: "VPS",
      category: "PROCESS_LIFECYCLE",
      severity: "INFO",
      operation: "server.started",
      sanitizedCause: `Watch Together VPS listening on port ${PORT}`,
      retryOutcome: "NONE"
    });
    console.log(`Watch Together VPS & Companion PWA listening on port ${PORT}`);
  });
}

module.exports = { app, server, diagnostics };
