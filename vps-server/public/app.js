"use strict";

(function () {
  if ("serviceWorker" in navigator) {
    navigator.serviceWorker.register("/sw.js").catch((err) => {
      window.PwaDiagnostics.record({
        category: "PROCESS_LIFECYCLE",
        severity: "WARN",
        operation: "pwa.service_worker_register",
        errorCode: "SW_REGISTER_FAILED",
        sanitizedCause: err?.message || "Service worker registration failed",
        retryOutcome: "NOT_RETRYABLE"
      });
    });
  }

  const state = {
    pairToken: null,
    pairId: null,
    role: null,
    displayName: "Partner (Web)",
    partner: null,
    ws: null,
    wsReconnectAttempt: 0,
    wsReconnectTimer: null,
    callId: null,
    endedByUser: false,
    inCall: false,
    iceServers: [{ urls: ["stun:stun.l.google.com:19302"] }],
    pc: null,
    localCamStream: null,
    localScreenStream: null,
    remoteCameraStream: new MediaStream(),
    remoteScreenStream: new MediaStream(),
    remoteVoiceStream: new MediaStream(),
    remoteScreenAudioStream: new MediaStream(),
    isMicMuted: false,
    isCamOff: false,
    isSelfLargeNormal: false,
    shareMode: "NONE", // NONE | LOCAL_SCREEN | REMOTE_SCREEN | VPS_VIDEO
    activeVpsVideoId: null,
    streamTicket: null,
    suppressSyncEmitUntil: 0,
    voiceVolume: 1.0,
    voiceMuted: false,
    mediaVolume: 1.0,
    mediaMuted: false,
    routeType: "UNKNOWN",
    qualityTier: "HD_720P",
    statsTimer: null,
    pcmAudioCtx: null,
    pcmGainNode: null,
    pcmNextPlayTime: 0
  };

  const el = (id) => document.getElementById(id);

  async function apiFetch(path, options = {}) {
    const reqId = window.PwaDiagnostics.newRequestId();
    const headers = Object.assign({}, options.headers || {}, {
      "X-Request-Id": reqId
    });
    if (state.pairToken && !headers.Authorization) {
      headers.Authorization = `Bearer ${state.pairToken}`;
    }
    if (state.callId) {
      headers["X-Call-Id"] = state.callId;
    }

    const res = await fetch(path, Object.assign({}, options, { headers }));
    if (res.status >= 500) {
      await window.PwaDiagnostics.record({
        requestId: res.headers.get("X-Request-Id") || reqId,
        category: "SERVER_HTTP",
        severity: "ERROR",
        operation: `pwa.http_${path}`,
        errorCode: `HTTP_${res.status}`,
        sanitizedCause: `VPS returned HTTP ${res.status}`,
        retryOutcome: "RETRY_SCHEDULED"
      });
    }
    return { res, requestId: res.headers.get("X-Request-Id") || reqId };
  }

  function applyLocalAudioMix() {
    const voiceEl = el("remoteVoiceAudioEl");
    const screenAudioEl = el("remoteScreenAudioEl");
    const movieEl = el("vpsMoviePlayerEl");

    const effVoice = state.voiceMuted ? 0 : state.voiceVolume;
    const effMedia = state.mediaMuted ? 0 : state.mediaVolume;

    voiceEl.volume = effVoice;
    voiceEl.muted = state.voiceMuted;

    screenAudioEl.volume = effMedia;
    screenAudioEl.muted = state.mediaMuted;

    movieEl.volume = effMedia;
    movieEl.muted = state.mediaMuted;

    if (state.pcmGainNode && state.pcmAudioCtx) {
      state.pcmGainNode.gain.setValueAtTime(effMedia, state.pcmAudioCtx.currentTime);
    }

    el("muteVoiceLocalBtn").textContent = state.voiceMuted ? "Unmute Voice" : "Mute Voice";
    el("muteMediaLocalBtn").textContent = state.mediaMuted ? "Unmute Media" : "Mute Media";
  }

  function playIncomingScreenPcmChunk(arrayBuffer) {
    try {
      const AudioCtx = window.AudioContext || window.webkitAudioContext;
      if (!AudioCtx) return;
      if (!state.pcmAudioCtx) {
        state.pcmAudioCtx = new AudioCtx({ sampleRate: 16000 });
        state.pcmGainNode = state.pcmAudioCtx.createGain();
        const effMedia = state.mediaMuted ? 0 : state.mediaVolume;
        state.pcmGainNode.gain.value = effMedia;
        state.pcmGainNode.connect(state.pcmAudioCtx.destination);
        state.pcmNextPlayTime = 0;
      }
      if (state.pcmAudioCtx.state === "suspended") {
        state.pcmAudioCtx.resume().catch((err) => {
          window.PwaDiagnostics.record({
            category: "VIDEO_PLAYBACK",
            severity: "WARN",
            operation: "pwa.screen_audio_resume",
            errorCode: "AUDIO_CTX_SUSPENDED",
            sanitizedCause: err?.message || "AudioContext resume pending user gesture",
            retryOutcome: "RETRY_SCHEDULED"
          });
        });
      }
      const int16 = new Int16Array(arrayBuffer);
      if (int16.length === 0) return;
      const audioBuf = state.pcmAudioCtx.createBuffer(1, int16.length, 16000);
      const channel = audioBuf.getChannelData(0);
      for (let i = 0; i < int16.length; i++) {
        channel[i] = int16[i] / 32768.0;
      }
      const src = state.pcmAudioCtx.createBufferSource();
      src.buffer = audioBuf;
      src.connect(state.pcmGainNode);
      const now = state.pcmAudioCtx.currentTime;
      if (state.pcmNextPlayTime < now || state.pcmNextPlayTime > now + 0.35) {
        state.pcmNextPlayTime = now + 0.02;
      }
      src.start(state.pcmNextPlayTime);
      state.pcmNextPlayTime += audioBuf.duration;
    } catch (pcmErr) {
      window.PwaDiagnostics.record({
        category: "VIDEO_PLAYBACK",
        severity: "WARN",
        operation: "pwa.screen_audio_pcm_decode",
        errorCode: "PCM_PLAYBACK_WARN",
        sanitizedCause: pcmErr?.message || "Failed playing incoming screen audio frame",
        retryOutcome: "RECOVERED"
      });
    }
  }

  function updateCallLayoutStage() {
    const primaryVideo = el("primaryVideoEl");
    const moviePlayer = el("vpsMoviePlayerEl");
    const pipTileA = el("pipPrimaryTile");
    const pipTileB = el("pipSecondaryTile");
    const pipVideoA = el("pipVideoA");
    const pipVideoB = el("pipVideoB");
    const stopShareBtn = el("stopSharingTopBtn");
    const shareBtn = el("shareMenuBtn");

    // Stable Share button state — never tied to 1Hz stats polling
    shareBtn.disabled = !(state.inCall && state.shareMode !== "REMOTE_SCREEN");

    if (state.shareMode === "VPS_VIDEO") {
      primaryVideo.classList.add("hidden");
      moviePlayer.classList.remove("hidden");
      stopShareBtn.classList.remove("hidden");
      pipTileA.classList.remove("hidden");
      pipTileB.classList.remove("hidden");
      if (pipVideoA.srcObject !== state.localCamStream) pipVideoA.srcObject = state.localCamStream;
      if (pipVideoB.srcObject !== state.remoteCameraStream) pipVideoB.srcObject = state.remoteCameraStream;
      el("pipLabelA").textContent = "You";
      el("pipLabelB").textContent = state.partner?.displayName || "Partner";
    } else if (state.shareMode === "LOCAL_SCREEN" || state.shareMode === "REMOTE_SCREEN") {
      moviePlayer.classList.add("hidden");
      primaryVideo.classList.remove("hidden");
      primaryVideo.classList.remove("camera-cover");
      const screenStream = state.shareMode === "LOCAL_SCREEN" ? state.localScreenStream : state.remoteScreenStream;
      if (primaryVideo.srcObject !== screenStream) primaryVideo.srcObject = screenStream;
      primaryVideo.muted = true;
      stopShareBtn.classList.toggle("hidden", state.shareMode !== "LOCAL_SCREEN");
      pipTileA.classList.remove("hidden");
      pipTileB.classList.remove("hidden");
      if (pipVideoA.srcObject !== state.localCamStream) pipVideoA.srcObject = state.localCamStream;
      if (pipVideoB.srcObject !== state.remoteCameraStream) pipVideoB.srcObject = state.remoteCameraStream;
      el("pipLabelA").textContent = "You";
      el("pipLabelB").textContent = state.partner?.displayName || "Partner";
    } else {
      // Normal video call — zero empty movie player or unused share chrome
      moviePlayer.classList.add("hidden");
      stopShareBtn.classList.add("hidden");
      primaryVideo.classList.remove("hidden");
      primaryVideo.classList.add("camera-cover");
      primaryVideo.muted = true;
      pipTileB.classList.add("hidden");
      pipTileA.classList.remove("hidden");

      const largeStream = state.isSelfLargeNormal ? state.localCamStream : state.remoteCameraStream;
      const smallStream = state.isSelfLargeNormal ? state.remoteCameraStream : state.localCamStream;
      if (primaryVideo.srcObject !== largeStream) primaryVideo.srcObject = largeStream;
      if (pipVideoA.srcObject !== smallStream) pipVideoA.srcObject = smallStream;
      el("pipLabelA").textContent = state.isSelfLargeNormal
        ? `${state.partner?.displayName || "Partner"} (Tap)`
        : "You (Tap to swap)";
    }

    el("micToggleBtn").textContent = state.isMicMuted ? "Mic Off" : "Mic On";
    el("micToggleBtn").classList.toggle("muted", state.isMicMuted);
    el("camToggleBtn").textContent = state.isCamOff ? "Cam Off" : "Cam On";
    el("camToggleBtn").classList.toggle("muted", state.isCamOff);
  }

  function makeDraggableCornerSnap(tile) {
    let startX = 0, startY = 0, origLeft = 0, origTop = 0, moved = false, dragging = false;
    tile.addEventListener("pointerdown", (e) => {
      dragging = true;
      moved = false;
      tile.setPointerCapture(e.pointerId);
      const rect = tile.getBoundingClientRect();
      startX = e.clientX;
      startY = e.clientY;
      origLeft = rect.left;
      origTop = rect.top;
      tile.style.right = "auto";
      tile.style.bottom = "auto";
      tile.style.left = `${origLeft}px`;
      tile.style.top = `${origTop}px`;
    });
    tile.addEventListener("pointermove", (e) => {
      if (!dragging) return;
      const dx = e.clientX - startX;
      const dy = e.clientY - startY;
      if (Math.abs(dx) > 6 || Math.abs(dy) > 6) moved = true;
      tile.style.left = `${Math.max(12, Math.min(window.innerWidth - 136, origLeft + dx))}px`;
      tile.style.top = `${Math.max(64, Math.min(window.innerHeight - 260, origTop + dy))}px`;
    });
    tile.addEventListener("pointerup", () => {
      if (!dragging) return;
      dragging = false;
      const rect = tile.getBoundingClientRect();
      const snapLeft = rect.left + rect.width / 2 < window.innerWidth / 2;
      const snapTop = rect.top + rect.height / 2 < window.innerHeight / 2;
      tile.style.transition = "left 0.22s ease, top 0.22s ease";
      tile.style.left = snapLeft ? "16px" : `${window.innerWidth - rect.width - 16}px`;
      tile.style.top = snapTop ? "70px" : `${window.innerHeight - rect.height - 96}px`;
      setTimeout(() => { tile.style.transition = ""; }, 240);

      if (!moved && state.shareMode === "NONE") {
        state.isSelfLargeNormal = !state.isSelfLargeNormal;
        updateCallLayoutStage();
      }
    });
  }

  async function ensureLocalMedia() {
    if (state.localCamStream) {
      state.localCamStream.getAudioTracks().forEach((t) => { t.enabled = !state.isMicMuted; });
      state.localCamStream.getVideoTracks().forEach((t) => { t.enabled = !state.isCamOff; });
      return state.localCamStream;
    }
    try {
      const stream = await navigator.mediaDevices.getUserMedia({
        audio: { echoCancellation: true, noiseSuppression: true, autoGainControl: true },
        video: { width: { ideal: 1280 }, height: { ideal: 720 }, frameRate: { ideal: 24 } }
      });
      stream.getAudioTracks().forEach((t) => { t.enabled = !state.isMicMuted; });
      stream.getVideoTracks().forEach((t) => { t.enabled = !state.isCamOff; });
      state.localCamStream = stream;
      return stream;
    } catch (err) {
      await window.PwaDiagnostics.record({
        category: "CAMERA_MIC",
        severity: "ERROR",
        operation: "pwa.get_user_media",
        errorCode: err?.name || "CAMERA_MIC_PERMISSION_ERROR",
        sanitizedCause: err?.message || "Camera or microphone unavailable; attempting audio-only fallback",
        retryOutcome: "RETRY_SCHEDULED"
      });
      try {
        const audioOnly = await navigator.mediaDevices.getUserMedia({ audio: true, video: false });
        state.localCamStream = audioOnly;
        await window.PwaDiagnostics.record({
          category: "CAMERA_MIC",
          severity: "RECOVERY",
          operation: "pwa.get_user_media_audio_fallback",
          sanitizedCause: "Recovered call in audio-only mode",
          retryOutcome: "RECOVERED"
        });
        return audioOnly;
      } catch (audioErr) {
        await window.PwaDiagnostics.record({
          category: "CAMERA_MIC",
          severity: "ERROR",
          operation: "pwa.get_user_media_audio_fallback",
          errorCode: audioErr?.name || "AUDIO_PERMISSION_DENIED",
          sanitizedCause: audioErr?.message || "Microphone access denied",
          retryOutcome: "RETRY_EXHAUSTED"
        });
        return new MediaStream();
      }
    }
  }

  function createPeerConnection() {
    if (state.pc) {
      try { state.pc.close(); } catch (_e) {}
    }
    state.remoteCameraStream = new MediaStream();
    state.remoteScreenStream = new MediaStream();
    state.remoteVoiceStream = new MediaStream();
    state.remoteScreenAudioStream = new MediaStream();

    const pc = new RTCPeerConnection({ iceServers: state.iceServers });
    state.pc = pc;

    if (state.localCamStream) {
      const voiceStream = new MediaStream(state.localCamStream.getAudioTracks());
      const camStream = new MediaStream(state.localCamStream.getVideoTracks());
      state.localCamStream.getAudioTracks().forEach((track) => pc.addTrack(track, voiceStream));
      state.localCamStream.getVideoTracks().forEach((track) => pc.addTrack(track, camStream));
    }

    let videoTrackCount = 0;
    let audioTrackCount = 0;

    pc.ontrack = (event) => {
      const track = event.track;
      const streamId = (event.streams && event.streams[0]?.id) || "";
      if (track.kind === "video") {
        videoTrackCount += 1;
        const isScreen = streamId.includes("screen") || track.label.toLowerCase().includes("screen") || videoTrackCount > 1;
        if (isScreen) {
          state.remoteScreenStream.addTrack(track);
        } else {
          state.remoteCameraStream.addTrack(track);
        }
      } else if (track.kind === "audio") {
        audioTrackCount += 1;
        const isScreenAudio = streamId.includes("screen") || audioTrackCount > 1;
        if (isScreenAudio) {
          state.remoteScreenAudioStream.addTrack(track);
          el("remoteScreenAudioEl").srcObject = state.remoteScreenAudioStream;
        } else {
          state.remoteVoiceStream.addTrack(track);
          el("remoteVoiceAudioEl").srcObject = state.remoteVoiceStream;
        }
        applyLocalAudioMix();
      }
      updateCallLayoutStage();
    };

    pc.ondatachannel = (dcEvent) => {
      const ch = dcEvent.channel;
      if (ch && ch.label === "screen-audio-dc") {
        ch.binaryType = "arraybuffer";
        ch.onmessage = (msgEv) => {
          if (msgEv.data instanceof ArrayBuffer) {
            playIncomingScreenPcmChunk(msgEv.data);
          }
        };
      }
    };

    pc.onicecandidate = (ev) => {
      if (ev.candidate && state.ws && state.ws.readyState === WebSocket.OPEN) {
        state.ws.send(JSON.stringify({
          type: "webrtc:ice",
          callId: state.callId,
          candidate: {
            sdpMid: ev.candidate.sdpMid,
            sdpMLineIndex: ev.candidate.sdpMLineIndex,
            candidate: ev.candidate.candidate
          }
        }));
      }
    };

    pc.oniceconnectionstatechange = () => {
      const iceState = pc.iceConnectionState;
      if (iceState === "connected" || iceState === "completed") {
        el("callNetworkBanner").classList.add("hidden");
        el("callStatusBadge").textContent = state.routeType === "TURN" ? "Connected (TURN)" : "Connected";
      } else if ((iceState === "disconnected" || iceState === "failed") && !state.endedByUser) {
        el("callNetworkBanner").textContent = "Connection interrupted — rejoining call…";
        el("callNetworkBanner").classList.remove("hidden");
        window.PwaDiagnostics.record({
          category: "CONNECTION",
          severity: "WARN",
          operation: "webrtc.ice_state_change",
          errorCode: `ICE_${iceState.toUpperCase()}`,
          sanitizedCause: `WebRTC ICE entered ${iceState}; triggering recovery`,
          retryOutcome: "RETRY_SCHEDULED",
          routeType: state.routeType
        });
      }
    };

    startStatsMonitor(pc);
    return pc;
  }

  function startStatsMonitor(pc) {
    if (state.statsTimer) clearInterval(state.statsTimer);
    state.statsTimer = setInterval(async () => {
      if (!state.inCall || state.pc !== pc) return;
      try {
        const stats = await pc.getStats();
        let rttMs = null;
        let candidateType = null;
        stats.forEach((report) => {
          if (report.type === "candidate-pair" && report.state === "succeeded" && report.nominated) {
            if (typeof report.currentRoundTripTime === "number") {
              rttMs = Math.round(report.currentRoundTripTime * 1000);
            }
            const localCand = stats.get(report.localCandidateId);
            const remoteCand = stats.get(report.remoteCandidateId);
            if (localCand?.candidateType === "relay" || remoteCand?.candidateType === "relay") {
              candidateType = "TURN";
            } else if (localCand) {
              candidateType = "DIRECT";
            }
          }
        });
        if (candidateType) {
          state.routeType = candidateType;
          el("callStatusBadge").textContent =
            `${candidateType === "TURN" ? "TURN Relay" : "Direct P2P"}${rttMs !== null ? ` · ${rttMs}ms` : ""}`;
        }
        // Weak network camera step-down prioritizing voice
        if (rttMs !== null && rttMs > 380 && state.qualityTier !== "LOW_180P") {
          state.qualityTier = "LOW_180P";
          el("callNetworkBanner").textContent = "Weak network — camera quality lowered to keep voice clear";
          el("callNetworkBanner").classList.remove("hidden");
          const sender = pc.getSenders().find((s) => s.track && s.track.kind === "video");
          if (sender) {
            const params = sender.getParameters();
            params.encodings = params.encodings?.length ? params.encodings : [{}];
            params.encodings[0].scaleResolutionDownBy = 3.0;
            params.encodings[0].maxBitrate = 200000;
            await sender.setParameters(params);
          }
          window.PwaDiagnostics.record({
            category: "CONNECTION",
            severity: "WARN",
            operation: "webrtc.adaptive_quality_stepdown",
            errorCode: "WEAK_NETWORK_HIGH_RTT",
            sanitizedCause: "Stepped down camera bitrate/resolution to preserve voice clarity",
            retryOutcome: "RECOVERED",
            routeType: state.routeType,
            networkStats: { rttMs, packetLossPct: null, bitrateKbps: 200, qualityTier: "LOW_180P" }
          });
        } else if (rttMs !== null && rttMs < 200 && state.qualityTier === "LOW_180P") {
          state.qualityTier = "HD_720P";
          el("callNetworkBanner").classList.add("hidden");
          const sender = pc.getSenders().find((s) => s.track && s.track.kind === "video");
          if (sender) {
            const params = sender.getParameters();
            if (params.encodings?.length) {
              params.encodings[0].scaleResolutionDownBy = 1.0;
              params.encodings[0].maxBitrate = 1600000;
              await sender.setParameters(params);
            }
          }
        }
      } catch (_err) {
        // Ignore transient stats read during teardown
      }
    }, 2500);
  }

  async function sendOffer(iceRestart = false) {
    if (!state.pc || !state.ws || state.ws.readyState !== WebSocket.OPEN) return;
    try {
      const offer = await state.pc.createOffer({ iceRestart });
      await state.pc.setLocalDescription(offer);
      state.ws.send(JSON.stringify({
        type: "webrtc:offer",
        callId: state.callId,
        sdp: offer.sdp
      }));
    } catch (err) {
      await window.PwaDiagnostics.record({
        category: "CONNECTION",
        severity: "ERROR",
        operation: "webrtc.create_offer",
        errorCode: "WEBRTC_OFFER_FAILED",
        sanitizedCause: err?.message || "Failed creating WebRTC offer",
        retryOutcome: "RETRY_SCHEDULED"
      });
    }
  }

  function connectSignaling() {
    if (!state.pairToken) return;
    if (state.ws && (state.ws.readyState === WebSocket.OPEN || state.ws.readyState === WebSocket.CONNECTING)) {
      return;
    }
    const proto = location.protocol === "https:" ? "wss:" : "ws:";
    const reqId = window.PwaDiagnostics.newRequestId();
    const ws = new WebSocket(`${proto}//${location.host}/ws?token=${encodeURIComponent(state.pairToken)}&requestId=${reqId}`);
    state.ws = ws;

    ws.onopen = () => {
      const wasReconnect = state.wsReconnectAttempt > 0;
      state.wsReconnectAttempt = 0;
      el("serverStatusDot").className = "dot online";
      el("serverStatusText").textContent = "VPS Connected";
      window.PwaDiagnostics.flushOfflineQueue();

      if (wasReconnect) {
        window.PwaDiagnostics.record({
          requestId: reqId,
          category: "CONNECTION",
          severity: "RECOVERY",
          operation: "signaling.ws_reconnected",
          sanitizedCause: "Signaling WebSocket reconnected",
          retryOutcome: "RETRY_SUCCEEDED"
        });
      }

      if (state.inCall && state.callId && !state.endedByUser) {
        ws.send(JSON.stringify({
          type: "call:rejoin",
          callId: state.callId,
          requestId: window.PwaDiagnostics.newRequestId()
        }));
      }
    };

    ws.onmessage = async (ev) => {
      let msg;
      try {
        msg = JSON.parse(ev.data);
      } catch (parseErr) {
        window.PwaDiagnostics.record({
          category: "CONNECTION",
          severity: "WARN",
          operation: "signaling.ws_parse_message",
          errorCode: "WS_MALFORMED_JSON",
          sanitizedCause: parseErr?.message || "Invalid signaling JSON payload",
          retryOutcome: "RECOVERED"
        });
        return;
      }

      switch (msg.type) {
        case "pair:completed":
        case "presence:state": {
          state.partner = msg.partner || state.partner;
          renderPartnerCard(msg.activeCall);
          break;
        }
        case "call:ringing": {
          state.callId = msg.callId;
          if (msg.iceServers) state.iceServers = msg.iceServers;
          window.PwaDiagnostics.setActiveCallId(state.callId);
          el("callStatusBadge").textContent = "Ringing partner…";
          break;
        }
        case "call:incoming": {
          state.callId = msg.callId;
          if (msg.iceServers) state.iceServers = msg.iceServers;
          window.PwaDiagnostics.setActiveCallId(state.callId);
          el("incomingCallerName").textContent = `${msg.callerName || "Partner"} (${msg.callerPlatform || "Android"})`;
          el("incomingCallModal").classList.remove("hidden");
          break;
        }
        case "call:accepted": {
          state.inCall = true;
          createPeerConnection();
          await sendOffer(false);
          break;
        }
        case "call:declined": {
          teardownCallUI("Call declined");
          break;
        }
        case "webrtc:offer": {
          if (!state.pc) {
            await ensureLocalMedia();
            createPeerConnection();
          }
          await state.pc.setRemoteDescription({ type: "offer", sdp: msg.sdp });
          const answer = await state.pc.createAnswer();
          await state.pc.setLocalDescription(answer);
          ws.send(JSON.stringify({
            type: "webrtc:answer",
            callId: state.callId,
            sdp: answer.sdp
          }));
          break;
        }
        case "webrtc:answer": {
          if (state.pc) {
            await state.pc.setRemoteDescription({ type: "answer", sdp: msg.sdp });
          }
          break;
        }
        case "webrtc:ice": {
          if (state.pc && msg.candidate) {
            try {
              await state.pc.addIceCandidate(msg.candidate);
            } catch (iceErr) {
              window.PwaDiagnostics.record({
                category: "CONNECTION",
                severity: "WARN",
                operation: "webrtc.add_ice_candidate",
                errorCode: "ADD_ICE_CANDIDATE_FAILED",
                sanitizedCause: iceErr?.message || "Rejected remote ICE candidate",
                retryOutcome: "RECOVERED"
              });
            }
          }
          break;
        }
        case "share:state": {
          await applySharedMediaState(msg.sharedMedia, msg.sharerRole);
          break;
        }
        case "sync:playback": {
          applyIncomingPlaybackSync(msg);
          break;
        }
        case "call:rejoined_state": {
          if (msg.iceServers) state.iceServers = msg.iceServers;
          await ensureLocalMedia();
          createPeerConnection();
          await applySharedMediaState(msg.sharedMedia, msg.sharerRole);
          el("callNetworkBanner").classList.add("hidden");
          break;
        }
        case "call:partner_rejoined": {
          if (msg.shouldCreateIceRestartOffer && state.pc) {
            await sendOffer(true);
          }
          break;
        }
        case "call:ended": {
          state.endedByUser = true;
          teardownCallUI("Call ended");
          break;
        }
        default:
          break;
      }
    };

    ws.onclose = (ev) => {
      el("serverStatusDot").className = "dot warn";
      el("serverStatusText").textContent = "Reconnecting…";
      if (!state.endedByUser || !state.inCall) {
        state.wsReconnectAttempt += 1;
        const delay = Math.min(8000, 600 * Math.pow(1.8, state.wsReconnectAttempt - 1));
        window.PwaDiagnostics.record({
          category: "CONNECTION",
          severity: "WARN",
          operation: "signaling.ws_disconnected",
          errorCode: `WS_CLOSE_${ev.code || 1006}`,
          sanitizedCause: "WebSocket dropped; scheduled automatic reconnect",
          retryOutcome: "RETRY_SCHEDULED"
        });
        clearTimeout(state.wsReconnectTimer);
        state.wsReconnectTimer = setTimeout(connectSignaling, delay);
      }
    };
  }

  async function applySharedMediaState(sharedMedia, sharerRole) {
    const movieEl = el("vpsMoviePlayerEl");
    if (!sharedMedia) {
      if (state.localScreenStream) {
        state.localScreenStream.getTracks().forEach((t) => t.stop());
        state.localScreenStream = null;
      }
      movieEl.pause();
      movieEl.removeAttribute("src");
      state.activeVpsVideoId = null;
      state.shareMode = "NONE";
      updateCallLayoutStage();
      return;
    }

    if (sharedMedia.mode === "SCREEN") {
      movieEl.pause();
      state.shareMode = sharerRole === state.role ? "LOCAL_SCREEN" : "REMOTE_SCREEN";
      updateCallLayoutStage();
      return;
    }

    if (sharedMedia.mode === "VPS_VIDEO") {
      state.shareMode = "VPS_VIDEO";
      if (!state.streamTicket) {
        try {
          const { res } = await apiFetch("/api/videos");
          if (res.ok) {
            const data = await res.json();
            state.streamTicket = data.streamTicket;
          }
        } catch (ticketErr) {
          window.PwaDiagnostics.record({
            category: "VIDEO_PLAYBACK",
            severity: "WARN",
            operation: "pwa.fetch_stream_ticket",
            errorCode: "STREAM_TICKET_FETCH_FAILED",
            sanitizedCause: ticketErr?.message || "Failed fetching stream ticket for synced movie",
            retryOutcome: "RETRY_SCHEDULED"
          });
        }
      }
      if (state.activeVpsVideoId !== sharedMedia.videoId) {
        state.activeVpsVideoId = sharedMedia.videoId;
        state.suppressSyncEmitUntil = Date.now() + 1200;
        movieEl.src = `/api/videos/${encodeURIComponent(sharedMedia.videoId)}/stream?ticket=${encodeURIComponent(state.streamTicket || "")}`;
      }
      const targetSec = (sharedMedia.positionMs || 0) / 1000;
      if (Math.abs((movieEl.currentTime || 0) - targetSec) > 0.4) {
        state.suppressSyncEmitUntil = Date.now() + 800;
        movieEl.currentTime = targetSec;
      }
      applyLocalAudioMix();
      if (sharedMedia.isPlaying) {
        movieEl.play().catch((playErr) => {
          window.PwaDiagnostics.record({
            category: "VIDEO_PLAYBACK",
            severity: "WARN",
            operation: "pwa.movie_autoplay",
            errorCode: playErr?.name || "AUTOPLAY_BLOCKED",
            sanitizedCause: playErr?.message || "Browser required gesture to start movie playback",
            retryOutcome: "RECOVERED"
          });
        });
      } else {
        movieEl.pause();
      }
      updateCallLayoutStage();
    }
  }

  function applyIncomingPlaybackSync(msg) {
    const movieEl = el("vpsMoviePlayerEl");
    if (state.shareMode !== "VPS_VIDEO") return;
    state.suppressSyncEmitUntil = Date.now() + 700;
    const targetSec = (msg.positionMs || 0) / 1000;
    if (Math.abs((movieEl.currentTime || 0) - targetSec) > 0.35) {
      movieEl.currentTime = targetSec;
    }
    if (msg.isPlaying && movieEl.paused) {
      movieEl.play().catch(() => {});
    } else if (!msg.isPlaying && !movieEl.paused) {
      movieEl.pause();
    }
  }

  function teardownCallUI() {
    state.inCall = false;
    state.shareMode = "NONE";
    if (state.statsTimer) clearInterval(state.statsTimer);
    if (state.pc) {
      try { state.pc.close(); } catch (_e) {}
      state.pc = null;
    }
    if (state.localScreenStream) {
      state.localScreenStream.getTracks().forEach((t) => t.stop());
      state.localScreenStream = null;
    }
    if (state.localCamStream) {
      state.localCamStream.getTracks().forEach((t) => t.stop());
      state.localCamStream = null;
    }
    el("vpsMoviePlayerEl").pause();
    el("incomingCallModal").classList.add("hidden");
    el("callStage").classList.add("hidden");
    window.PwaDiagnostics.setActiveCallId(null);
  }

  function renderPartnerCard(activeCall) {
    if (!state.pairToken) return;
    el("pairingCard").classList.toggle("hidden", Boolean(state.partner));
    el("partnerHeroCard").classList.toggle("hidden", !state.partner);
    if (state.partner) {
      el("partnerNameHeading").textContent = `${state.partner.displayName} (${state.partner.platform})`;
      el("partnerPresenceText").textContent = state.partner.online ? "Online" : "Offline";
      el("partnerDot").className = state.partner.online ? "dot online" : "dot";
      el("directCallBtn").disabled = !state.partner.online;
    }
    const rejoinBtn = el("rejoinActiveBtn");
    if (activeCall && activeCall.callId && !state.inCall) {
      rejoinBtn.style.display = "inline-flex";
      rejoinBtn.onclick = async () => {
        state.callId = activeCall.callId;
        state.endedByUser = false;
        state.inCall = true;
        window.PwaDiagnostics.setActiveCallId(state.callId);
        await ensureLocalMedia();
        el("callStage").classList.remove("hidden");
        updateCallLayoutStage();
        state.ws?.send(JSON.stringify({ type: "call:rejoin", callId: state.callId }));
      };
    } else {
      rejoinBtn.style.display = "none";
    }
  }

  async function openLibraryModal(inCallSelect) {
    const container = el("libraryListContainer");
    container.textContent = "Loading VPS video folder…";
    el("soloPreviewVideo").classList.add("hidden");
    el("libraryModal").classList.remove("hidden");

    try {
      const { res } = await apiFetch("/api/videos");
      if (!res.ok) throw new Error(`HTTP ${res.status}`);
      const data = await res.json();
      state.streamTicket = data.streamTicket;
      container.textContent = "";

      if (!data.videos || data.videos.length === 0) {
        const empty = document.createElement("p");
        empty.className = "sub";
        empty.textContent = "No videos found in the VPS folder yet. Use Upload Video to add one.";
        container.appendChild(empty);
        return;
      }

      for (const vid of data.videos) {
        const row = document.createElement("div");
        row.className = "video-item";
        const info = document.createElement("div");
        const title = document.createElement("strong");
        title.textContent = vid.title;
        const meta = document.createElement("div");
        meta.className = "sub";
        meta.style.margin = "2px 0 0";
        meta.textContent = `${vid.format} · ${(vid.sizeBytes / (1024 * 1024)).toFixed(1)} MB`;
        info.appendChild(title);
        info.appendChild(meta);

        const playBtn = document.createElement("button");
        playBtn.className = "btn btn-primary";
        playBtn.textContent = inCallSelect ? "Watch Together" : "Play";
        playBtn.onclick = () => {
          if (inCallSelect && state.inCall && state.ws?.readyState === WebSocket.OPEN) {
            state.ws.send(JSON.stringify({
              type: "share:start",
              mode: "VPS_VIDEO",
              videoId: vid.id,
              videoTitle: vid.title,
              positionMs: 0
            }));
            el("libraryModal").classList.add("hidden");
          } else {
            const solo = el("soloPreviewVideo");
            solo.src = `${vid.streamPath}?ticket=${encodeURIComponent(state.streamTicket || "")}`;
            solo.classList.remove("hidden");
            solo.play().catch(() => {});
          }
        };
        row.appendChild(info);
        row.appendChild(playBtn);
        container.appendChild(row);
      }
    } catch (err) {
      container.textContent = "Unable to load VPS video list.";
      window.PwaDiagnostics.record({
        category: "VIDEO_PLAYBACK",
        severity: "ERROR",
        operation: "pwa.fetch_vps_library",
        errorCode: "LIBRARY_FETCH_FAILED",
        sanitizedCause: err?.message || "Failed loading VPS videos",
        retryOutcome: "NOT_RETRYABLE"
      });
    }
  }

  function wireUiHandlers() {
    makeDraggableCornerSnap(el("pipPrimaryTile"));
    makeDraggableCornerSnap(el("pipSecondaryTile"));

    el("createPairBtn").onclick = async () => {
      state.displayName = el("displayNameInput").value.trim() || "Partner (Web)";
      try {
        const { res } = await apiFetch("/api/pair/create", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ displayName: state.displayName, platform: "PWA" })
        });
        const data = await res.json();
        if (!res.ok) throw new Error(data.error || "Failed creating code");
        state.pairToken = data.pairToken;
        state.pairId = data.pairId;
        state.role = data.role;
        await window.WatchTogetherIdb.idbSetKv("pair_session", {
          pairToken: state.pairToken,
          pairId: state.pairId,
          role: state.role,
          displayName: state.displayName
        });
        el("generatedCodeText").textContent = data.code;
        el("generatedCodeBox").classList.remove("hidden");
        connectSignaling();
      } catch (err) {
        window.PwaDiagnostics.record({
          category: "CONNECTION",
          severity: "ERROR",
          operation: "pwa.pair_create",
          errorCode: "PAIR_CREATE_FAILED",
          sanitizedCause: err?.message || "Failed creating pairing code",
          retryOutcome: "NOT_RETRYABLE"
        });
        alert(err.message);
      }
    };

    el("joinPairBtn").onclick = async () => {
      const code = el("pairCodeInput").value.trim();
      state.displayName = el("displayNameInput").value.trim() || "Partner (Web)";
      if (code.length !== 6) return alert("Enter the 6-digit pairing code.");
      try {
        const { res } = await apiFetch("/api/pair/join", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ code, displayName: state.displayName, platform: "PWA" })
        });
        const data = await res.json();
        if (!res.ok) throw new Error(data.error || "Pairing failed");
        state.pairToken = data.pairToken;
        state.pairId = data.pairId;
        state.role = data.role;
        state.partner = data.partner;
        await window.WatchTogetherIdb.idbSetKv("pair_session", {
          pairToken: state.pairToken,
          pairId: state.pairId,
          role: state.role,
          displayName: state.displayName
        });
        history.replaceState({}, "", "/");
        renderPartnerCard(null);
        connectSignaling();
      } catch (err) {
        window.PwaDiagnostics.record({
          category: "CONNECTION",
          severity: "ERROR",
          operation: "pwa.pair_join",
          errorCode: "PAIR_JOIN_FAILED",
          sanitizedCause: err?.message || "Pairing join failed",
          retryOutcome: "NOT_RETRYABLE"
        });
        alert(err.message);
      }
    };

    el("directCallBtn").onclick = async () => {
      state.endedByUser = false;
      state.inCall = true;
      await ensureLocalMedia();
      el("callStage").classList.remove("hidden");
      updateCallLayoutStage();
      state.ws?.send(JSON.stringify({
        type: "call:invite",
        requestId: window.PwaDiagnostics.newRequestId()
      }));
    };

    el("acceptCallBtn").onclick = async () => {
      el("incomingCallModal").classList.add("hidden");
      state.endedByUser = false;
      state.inCall = true;
      await ensureLocalMedia();
      createPeerConnection();
      el("callStage").classList.remove("hidden");
      updateCallLayoutStage();
      state.ws?.send(JSON.stringify({
        type: "call:accept",
        callId: state.callId
      }));
    };

    el("declineCallBtn").onclick = () => {
      el("incomingCallModal").classList.add("hidden");
      state.ws?.send(JSON.stringify({ type: "call:decline", callId: state.callId }));
      window.PwaDiagnostics.setActiveCallId(null);
    };

    el("micToggleBtn").onclick = () => {
      state.isMicMuted = !state.isMicMuted;
      state.localCamStream?.getAudioTracks().forEach((t) => { t.enabled = !state.isMicMuted; });
      updateCallLayoutStage();
    };

    el("camToggleBtn").onclick = () => {
      state.isCamOff = !state.isCamOff;
      state.localCamStream?.getVideoTracks().forEach((t) => { t.enabled = !state.isCamOff; });
      updateCallLayoutStage();
    };

    el("shareMenuBtn").onclick = () => el("shareModal").classList.remove("hidden");
    el("closeShareModalBtn").onclick = () => el("shareModal").classList.add("hidden");

    el("shareScreenActionBtn").onclick = async () => {
      el("shareModal").classList.add("hidden");
      try {
        const displayStream = await navigator.mediaDevices.getDisplayMedia({
          video: true,
          audio: true
        });
        state.localScreenStream = displayStream;
        const taggedStream = new MediaStream();
        Object.defineProperty(taggedStream, "id", { value: "screen_stream_" + Date.now() });
        displayStream.getTracks().forEach((track) => {
          state.pc?.addTrack(track, displayStream);
          track.onended = () => {
            state.ws?.send(JSON.stringify({ type: "share:stop", callId: state.callId }));
          };
        });
        state.ws?.send(JSON.stringify({
          type: "share:start",
          mode: "SCREEN",
          hasScreenAudio: displayStream.getAudioTracks().length > 0
        }));
        await sendOffer(false);
      } catch (err) {
        await window.PwaDiagnostics.record({
          category: "SCREEN_CAPTURE",
          severity: "ERROR",
          operation: "screen_share.request_permission",
          errorCode: err?.name === "NotAllowedError" ? "SCREEN_PERMISSION_DENIED" : "SCREEN_CAPTURE_FAILED",
          sanitizedCause: err?.message || "Screen sharing permission denied",
          retryOutcome: "NOT_RETRYABLE"
        });
      }
    };

    el("shareVpsVideoActionBtn").onclick = () => {
      el("shareModal").classList.add("hidden");
      openLibraryModal(true);
    };

    el("stopSharingTopBtn").onclick = () => {
      state.ws?.send(JSON.stringify({ type: "share:stop", callId: state.callId }));
    };

    el("audioMenuBtn").onclick = () => el("audioModal").classList.remove("hidden");
    el("closeAudioModalBtn").onclick = () => el("audioModal").classList.add("hidden");

    el("voiceVolumeSlider").oninput = (e) => {
      state.voiceVolume = Number(e.target.value) / 100;
      state.voiceMuted = false;
      applyLocalAudioMix();
    };
    el("mediaVolumeSlider").oninput = (e) => {
      state.mediaVolume = Number(e.target.value) / 100;
      state.mediaMuted = false;
      applyLocalAudioMix();
    };
    el("muteVoiceLocalBtn").onclick = () => {
      state.voiceMuted = !state.voiceMuted;
      applyLocalAudioMix();
    };
    el("muteMediaLocalBtn").onclick = () => {
      state.mediaMuted = !state.mediaMuted;
      applyLocalAudioMix();
    };

    el("fullScreenBtn").onclick = () => {
      if (!document.fullscreenElement) {
        el("callStage").requestFullscreen?.().catch(() => {});
      } else {
        document.exitFullscreen?.().catch(() => {});
      }
    };

    el("endCallBtn").onclick = () => {
      state.endedByUser = true;
      state.ws?.send(JSON.stringify({ type: "call:end", callId: state.callId }));
      teardownCallUI("Ended by user");
    };

    // Movie player sync listeners
    const movieEl = el("vpsMoviePlayerEl");
    const emitSync = (action) => {
      if (state.shareMode !== "VPS_VIDEO" || Date.now() < state.suppressSyncEmitUntil) return;
      state.ws?.send(JSON.stringify({
        type: "sync:playback",
        callId: state.callId,
        action,
        positionMs: Math.round((movieEl.currentTime || 0) * 1000),
        isPlaying: !movieEl.paused
      }));
    };
    movieEl.addEventListener("play", () => emitSync("PLAY"));
    movieEl.addEventListener("pause", () => emitSync("PAUSE"));
    movieEl.addEventListener("seeked", () => emitSync("SEEK"));
    movieEl.addEventListener("waiting", () => {
      emitSync("BUFFERING");
      window.PwaDiagnostics.record({
        category: "BUFFERING",
        severity: "WARN",
        operation: "player.buffering_stall",
        sanitizedCause: `VPS video buffered at ${Math.round(movieEl.currentTime * 1000)}ms`,
        retryOutcome: "RETRY_SCHEDULED"
      });
    });

    // Home modals
    el("openLibraryHomeBtn").onclick = () => openLibraryModal(false);
    el("closeLibraryModalBtn").onclick = () => {
      el("soloPreviewVideo").pause();
      el("libraryModal").classList.add("hidden");
    };

    el("openUploadHomeBtn").onclick = () => {
      el("uploadPasswordInput").value = "";
      el("uploadStatusText").textContent = "";
      el("uploadModal").classList.remove("hidden");
    };
    el("closeUploadModalBtn").onclick = () => {
      el("uploadPasswordInput").value = "";
      el("uploadModal").classList.add("hidden");
    };

    el("startUploadBtn").onclick = async () => {
      const file = el("uploadFileInput").files?.[0];
      const pw = el("uploadPasswordInput").value;
      el("uploadPasswordInput").value = ""; // Clear immediately from DOM memory
      if (!file) return alert("Choose a video file first.");
      if (!pw) return alert("Enter the VPS Upload Password.");

      const reqId = window.PwaDiagnostics.newRequestId();
      el("uploadStatusText").textContent = "Uploading to VPS…";
      const form = new FormData();
      form.append("video", file);

      try {
        const res = await fetch("/api/videos/upload", {
          method: "POST",
          headers: {
            Authorization: `Bearer ${state.pairToken || ""}`,
            "X-Upload-Password": pw,
            "X-Request-Id": reqId
          },
          body: form
        });
        const data = await res.json().catch(() => ({}));
        if (!res.ok) {
          await window.PwaDiagnostics.record({
            requestId: res.headers.get("X-Request-Id") || reqId,
            category: "VPS_UPLOAD",
            severity: "ERROR",
            operation: "vps.video_upload",
            errorCode: data.errorCode || `HTTP_${res.status}`,
            sanitizedCause: data.error || `Upload failed with HTTP ${res.status}`,
            retryOutcome: "NOT_RETRYABLE"
          });
          el("uploadStatusText").textContent = data.error || "Upload failed.";
          return;
        }
        await window.PwaDiagnostics.record({
          requestId: res.headers.get("X-Request-Id") || reqId,
          category: "VPS_UPLOAD",
          severity: "INFO",
          operation: "vps.video_upload",
          sanitizedCause: `Uploaded video (${data.videoId}) successfully`,
          retryOutcome: "NONE"
        });
        el("uploadStatusText").textContent = "Upload complete!";
      } catch (err) {
        await window.PwaDiagnostics.record({
          requestId: reqId,
          category: "VPS_UPLOAD",
          severity: "ERROR",
          operation: "vps.video_upload",
          errorCode: "UPLOAD_NETWORK_ERROR",
          sanitizedCause: err?.message || "Network error during upload",
          retryOutcome: "RETRY_EXHAUSTED"
        });
        el("uploadStatusText").textContent = "Network error during upload.";
      }
    };

    const showDiagnostics = async () => {
      el("diagnosticsModal").classList.remove("hidden");
      el("diagnosticsLogBox").textContent = "Building merged redacted timeline…";
      el("diagnosticsLogBox").textContent = await window.PwaDiagnostics.buildMergedReportText();
    };
    el("openDiagnosticsHomeBtn").onclick = showDiagnostics;
    el("inCallDiagBtn").onclick = showDiagnostics;
    el("refreshDiagnosticsBtn").onclick = showDiagnostics;
    el("closeDiagnosticsModalBtn").onclick = () => el("diagnosticsModal").classList.add("hidden");

    el("exportDiagnosticsBtn").onclick = async () => {
      const report = await window.PwaDiagnostics.buildMergedReportText();
      const blob = new Blob([report], { type: "text/plain;charset=utf-8" });
      const url = URL.createObjectURL(blob);
      const a = document.createElement("a");
      a.href = url;
      a.download = `watch-together-diagnostics-${state.callId || Date.now()}.txt`;
      a.click();
      URL.revokeObjectURL(url);
    };
  }

  async function boot() {
    await window.PwaDiagnostics.init(() => state.pairToken);
    wireUiHandlers();

    const params = new URLSearchParams(location.search);
    const pairParam = params.get("pair");
    if (pairParam) {
      el("pairCodeInput").value = pairParam.replace(/\D/g, "").slice(0, 6);
    }

    const saved = await window.WatchTogetherIdb.idbGetKv("pair_session");
    if (saved && saved.pairToken) {
      state.pairToken = saved.pairToken;
      state.pairId = saved.pairId;
      state.role = saved.role;
      state.displayName = saved.displayName || state.displayName;
      try {
        const { res } = await apiFetch("/api/pair/status");
        if (res.ok) {
          const status = await res.json();
          state.partner = status.partner;
          renderPartnerCard(status.activeCall);
          connectSignaling();
          return;
        }
      } catch (bootErr) {
        window.PwaDiagnostics.record({
          category: "CONNECTION",
          severity: "WARN",
          operation: "pwa.boot_pair_status",
          errorCode: "BOOT_STATUS_OFFLINE",
          sanitizedCause: bootErr?.message || "Initial pair status unreachable; falling back to WebSocket reconnect",
          retryOutcome: "RETRY_SCHEDULED"
        });
        connectSignaling();
      }
    }
    el("serverStatusText").textContent = "Ready to Pair";
  }

  boot();
})();
