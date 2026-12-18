'use strict';
const $ = id => document.getElementById(id), video = $('map');
let currentPieces = null;

function getPieces() {
  let hash = location.hash.slice(1);
  if (!hash && $('roomInput') && $('roomInput').value.trim()) {
    let raw = $('roomInput').value.trim();
    if (raw.includes('#')) raw = raw.split('#')[1];
    hash = raw;
  }
  const parts = hash.split('.');
  if (parts.length === 2 && /^[A-Za-z0-9]{5,16}$/.test(parts[0]) && /^[\w-]{32}$/.test(parts[1])) {
    return [parts[0].toUpperCase(), parts[1]];
  }
  if (parts.length === 1 && /^[A-Za-z0-9]{5,16}$/.test(parts[0])) {
    return [parts[0].toUpperCase(), ''];
  }
  return null;
}

let grant = '', peer = null, epoch = -1, remoteReady = false, cursor = 0, active = false, generation = 0, lastServer = 0, latestFrames = -1, lastFrameAt = 0;
let answerSDP = null;
let signalQueue = [], sending = false, hasJoined = false;
let reconnecting = false, connectingSince = 0;
let mySlot = -1;
let myViewerName = '';
let ws = null, wsLastPing = 0, wsLastAttempt = 0;
let latestState = null, applyChain = Promise.resolve();
const isAndroid = /Android/i.test(navigator.userAgent || '');
try { myViewerName = localStorage.getItem('aov_viewer_name') || ''; } catch {}

const message = text => {
  const el = $('status');
  if (el) el.textContent = text;
};

const badge = text => {
  const el = $('badge');
  if (el) el.textContent = text;
};

const sleep = ms => new Promise(r => setTimeout(r, ms));

async function api(action, body, key = grant, method = body === undefined ? 'GET' : 'POST') {
  const p = currentPieces || getPieces();
  if (!p) throw new Error('Chưa có mã phòng');
  const controller = new AbortController(), timeout = setTimeout(() => controller.abort(), 6000);
  try {
    const r = await fetch(`/api/rooms/${p[0]}/${action}`, {
      method,
      headers: { Authorization: `Bearer ${key}`, 'Content-Type': 'application/json' },
      body: body === undefined ? undefined : JSON.stringify(body),
      cache: 'no-store',
      signal: controller.signal
    });
    const data = await r.json().catch(() => ({}));
    if (!r.ok) throw Object.assign(new Error(data.error || `HTTP ${r.status}`), { status: r.status });
    return data;
  } finally {
    clearTimeout(timeout);
  }
}

function clearPeer(keepLastFrame = false) {
  if (peer) {
    peer.onicecandidate = null;
    peer.ontrack = null;
    peer.onconnectionstatechange = null;
    peer.oniceconnectionstatechange = null;
    try { peer.close(); } catch {}
  }
  peer = null;
  if (!keepLastFrame) {
    video.srcObject = null;
    video.hidden = true;
    if ($('quickPip')) $('quickPip').hidden = true;
    if ($('placeholder')) $('placeholder').hidden = false;
    updatePipUI(false);
  }
  if ($('tapToPlay')) $('tapToPlay').hidden = true;
  remoteReady = false;
  answerSDP = null;
  cursor = 0;
  signalQueue = [];
  latestFrames = -1;
  lastFrameAt = 0;
  connectingSince = 0;
}

function closeWS() {
  if (ws) {
    ws.onopen = null;
    ws.onmessage = null;
    ws.onclose = null;
    ws.onerror = null;
    try { ws.close(); } catch {}
    ws = null;
  }
}

function stop() {
  active = false;
  generation++;
  closeWS();
  clearPeer();
  $('join').hidden = false;
  if ($('viewerHUD')) $('viewerHUD').hidden = true;
  mySlot = -1;
  knownViewerKeys.clear();
  badge('ĐÃ DỪNG');
  message('Đã dừng');
  if (grant && hasJoined) api('rtc', { op: 'leave' }).catch(() => {});
  hasJoined = false;
}

async function flush() {
  if (sending || !signalQueue.length || !active) return;
  sending = true;
  const item = signalQueue[0], g = generation;
  try {
    await api('rtc', item);
    if (g === generation && signalQueue[0] === item) signalQueue.shift();
  } catch (e) {
    if (g === generation && [400, 403, 409, 429].includes(e.status) && signalQueue[0] === item) signalQueue.shift();
  } finally {
    sending = false;
  }
}

function send(payload) {
  if (ws && ws.readyState === WebSocket.OPEN) {
    try {
      ws.send(JSON.stringify({ ...payload, epoch }));
      return true;
    } catch {}
  }
  if (signalQueue.length < 100) signalQueue.push({ ...payload, epoch });
  flush();
  return false;
}

function reorderOfferForAndroid(sdp) {
  if (!isAndroid || typeof sdp !== 'string') return sdp;
  const lines = sdp.split(/\r?\n/);
  const codecs = {};
  const apt = {};
  for (const line of lines) {
    if (line.startsWith('a=rtpmap:')) {
      const rest = line.slice(9);
      const sp = rest.indexOf(' ');
      if (sp > 0) codecs[rest.slice(0, sp)] = rest.slice(sp + 1).split('/')[0].toUpperCase();
    } else if (line.startsWith('a=fmtp:')) {
      const rest = line.slice(7);
      const sp = rest.indexOf(' ');
      if (sp > 0) {
        const pt = rest.slice(0, sp);
        for (const param of rest.slice(sp + 1).split(';')) {
          const [k, v] = param.trim().split('=');
          if (k === 'apt' && v) apt[pt] = v;
        }
      }
    }
  }
  const vpPTs = new Set();
  for (const [pt, name] of Object.entries(codecs)) {
    if (name === 'VP8' || name === 'VP9') {
      vpPTs.add(pt);
      for (const [rtxPT, basePT] of Object.entries(apt)) {
        if (basePT === pt) vpPTs.add(rtxPT);
      }
    }
  }
  if (!vpPTs.size) return sdp;
  const out = lines.filter(Boolean).map(line => {
    if (!line.startsWith('m=video ')) return line;
    const parts = line.split(' ');
    if (parts.length <= 3) return line;
    const header = parts.slice(0, 3);
    const pts = parts.slice(3);
    return [...header, ...pts.filter(pt => vpPTs.has(pt)), ...pts.filter(pt => !vpPTs.has(pt))].join(' ');
  });
  return out.join('\r\n') + '\r\n';
}

async function triggerAutoReconnect(reason) {
  if (reconnecting || !active) return;
  reconnecting = true;
  badge('KẾT NỐI LẠI');
  message(reason || 'Đang kết nối lại...');
  clearPeer();
  epoch = -1;
  latestState = null;
  try {
    if (ws && ws.readyState === WebSocket.OPEN) {
      ws.send(JSON.stringify({ op: 'leave' }));
    } else {
      await api('rtc', { op: 'leave' }).catch(() => {});
    }
  } catch {}
  await sleep(1000);
  try {
    if (active) {
      if (ws && ws.readyState === WebSocket.OPEN) {
        ws.send(JSON.stringify({ op: 'join', name: myViewerName }));
      } else {
        const res = await api('rtc', { op: 'join', name: myViewerName });
        if (typeof res?.slot === 'number') mySlot = res.slot;
      }
      hasJoined = true;
    }
  } catch {}
  reconnecting = false;
}

function updateStatusDisplay(state) {
  if (!active || reconnecting) return;
  if (!state || !state.publisherOnline) {
    badge('CHỜ PHÁT');
    message('Chờ máy phát vào trận...');
    return;
  }
  if (!peer) {
    badge('KẾT NỐI');
    message('Đang kết nối tín hiệu...');
    return;
  }
  const cs = peer.connectionState;
  const ics = peer.iceConnectionState;
  if (cs === 'connected' || ics === 'connected' || ics === 'completed') {
    badge('TRỰC TIẾP');
    message('Đang phát trực tiếp');
  } else if (cs === 'connecting' || ics === 'checking') {
    badge('KẾT NỐI');
    message('Đang kết nối...');
  } else if (cs === 'failed' || ics === 'failed') {
    badge('LỖI MẠNG');
    triggerAutoReconnect('Mất tín hiệu. Đang kết nối lại...');
  } else {
    badge('SẴN SÀNG');
    message('Chờ khung hình...');
  }
}

function enqueueApply(state, g) {
  latestState = state;
  applyChain = applyChain.then(async () => {
    if (!active || g !== generation) return;
    await apply(state, g);
    updateStatusDisplay(latestState || state);
    updateViewerHUD(latestState || state);
  }).catch(err => {
    console.warn('apply error:', err);
  });
  return applyChain;
}

async function apply(state, g) {
  if (state.epoch !== epoch) {
    clearPeer(true);
    epoch = state.epoch;
    peer = new RTCPeerConnection({ iceServers: state.iceServers, bundlePolicy: 'max-bundle' });
    const p = peer;
    p.onicecandidate = e => {
      if (peer === p && e.candidate) {
        send({ op: 'candidate', candidate: { sdp: e.candidate.candidate, sdpMid: e.candidate.sdpMid, sdpMLineIndex: e.candidate.sdpMLineIndex } });
      }
    };
    p.ontrack = e => {
      if (peer !== p) return;
      video.muted = true;
      video.playsInline = true;
      video.autoplay = true;
      video.hidden = false;
      if ($('placeholder')) $('placeholder').hidden = true;
      video.srcObject = (e.streams && e.streams[0]) ? e.streams[0] : new MediaStream([e.track]);
      const playPromise = video.play();
      if (playPromise !== undefined) {
        playPromise.catch(() => {
          if ($('tapToPlay')) $('tapToPlay').hidden = false;
          message('Chạm nút để phát video.');
        });
      }
    };
    p.onconnectionstatechange = () => {
      if (peer !== p) return;
      updateStatusDisplay(latestState || state);
      if (p.connectionState === 'failed') {
        triggerAutoReconnect('Mất kết nối. Đang kết nối lại...');
      }
    };
    p.oniceconnectionstatechange = () => {
      if (peer !== p) return;
      updateStatusDisplay(latestState || state);
      if (p.iceConnectionState === 'failed') {
        triggerAutoReconnect('Lỗi đường truyền. Đang kết nối lại...');
      }
    };
  }
  const p = peer;
  if (!remoteReady && state.offer) {
    if (!answerSDP) {
      const offerSdp = reorderOfferForAndroid(state.offer);
      try {
        await p.setRemoteDescription({ type: 'offer', sdp: offerSdp });
      } catch {
        await p.setRemoteDescription({ type: 'offer', sdp: state.offer });
      }
      if (g !== generation || peer !== p) return;
      if (isAndroid && typeof RTCRtpReceiver !== 'undefined' && RTCRtpReceiver.getCapabilities) {
        try {
          const caps = RTCRtpReceiver.getCapabilities('video');
          if (caps?.codecs?.length) {
            const vp = caps.codecs.filter(c => /vp8|vp9|rtx/i.test(c.mimeType));
            const rest = caps.codecs.filter(c => !/vp8|vp9|rtx/i.test(c.mimeType));
            if (vp.length) {
              const ordered = [...vp, ...rest];
              for (const t of p.getTransceivers()) {
                if (t.receiver?.track?.kind === 'video' && t.setCodecPreferences) {
                  t.setCodecPreferences(ordered);
                }
              }
            }
          }
        } catch {}
      }
      const answer = await p.createAnswer();
      await p.setLocalDescription(answer);
      if (g !== generation || peer !== p) return;
      answerSDP = answer.sdp;
    }
    if (ws && ws.readyState === WebSocket.OPEN) {
      ws.send(JSON.stringify({ op: 'answer', epoch, sdp: answerSDP }));
    } else {
      await api('rtc', { op: 'answer', epoch, sdp: answerSDP });
    }
    if (g !== generation || peer !== p) return;
    remoteReady = true;
  }
  if (remoteReady) {
    while (cursor < state.candidates.length) {
      const c = state.candidates[cursor++];
      await p.addIceCandidate({ candidate: c.sdp, sdpMid: c.sdpMid, sdpMLineIndex: c.sdpMLineIndex }).catch(() => {});
    }
  }
}

async function metrics() {
  if (!peer) return;
  const p = peer, stats = await p.getStats();
  if (peer !== p) return;
  let inbound, pair;
  stats.forEach(s => {
    if (s.type === 'inbound-rtp' && s.kind === 'video') inbound = s;
    if (s.type === 'candidate-pair' && s.state === 'succeeded' && s.nominated) pair = s;
  });
  if (inbound && inbound.framesDecoded > 0) {
    if (inbound.framesDecoded !== latestFrames) {
      latestFrames = inbound.framesDecoded;
      lastFrameAt = Date.now();
    }
    if (video.hidden) {
      video.hidden = false;
      if ($('placeholder')) $('placeholder').hidden = true;
    }
    if ($('tapToPlay')) $('tapToPlay').hidden = true;
    if (video.paused) {
      video.play().catch(() => {});
    }
  }
  const peerConnected = peer && (peer.connectionState === 'connected' || peer.iceConnectionState === 'connected' || peer.iceConnectionState === 'completed');
  // Only hide video if connection has been dead for > 20s AND peer is completely disconnected
  if (lastFrameAt > 0 && Date.now() - lastFrameAt > 20000 && !peerConnected) {
    video.hidden = true;
    if ($('placeholder')) $('placeholder').hidden = false;
  }
  const fps = Math.round(inbound?.framesPerSecond || 0);
  const rtt = pair?.currentRoundTripTime !== undefined ? `${Math.round(pair.currentRoundTripTime * 1000)}ms` : '--';
  const mode = pair ? ([stats.get(pair.localCandidateId), stats.get(pair.remoteCandidateId)].some(s => s?.candidateType === 'relay') ? 'Relay' : 'P2P') : '';
  const el = $('metrics');
  if (el) {
    el.textContent = mode ? `${fps} FPS · Ping ${rtt} · ${mode}` : `${fps} FPS · Ping ${rtt}`;
  }
}

function escapeHtml(str) {
  return String(str || '').replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;');
}

const knownViewerKeys = new Set();

function playDing() {
  try {
    const AudioCtx = window.AudioContext || window.webkitAudioContext;
    if (!AudioCtx) return;
    const ctx = new AudioCtx();
    if (ctx.state === 'suspended') ctx.resume();
    const osc = ctx.createOscillator();
    const gain = ctx.createGain();
    osc.type = 'sine';
    osc.frequency.setValueAtTime(880, ctx.currentTime);
    osc.frequency.exponentialRampToValueAtTime(1320, ctx.currentTime + 0.08);
    gain.gain.setValueAtTime(0.4, ctx.currentTime);
    gain.gain.exponentialRampToValueAtTime(0.01, ctx.currentTime + 0.25);
    osc.connect(gain);
    gain.connect(ctx.destination);
    osc.start();
    osc.stop(ctx.currentTime + 0.25);
  } catch {}
}

function speakJoined(name) {
  if (!('speechSynthesis' in window) || !name) return;
  try {
    playDing();
    window.speechSynthesis.resume?.();
    const text = `${name.trim()} Lỏ đã vào phòng`;
    const u = new SpeechSynthesisUtterance(text);
    u.lang = 'vi-VN';
    u.rate = 0.95;
    u.pitch = 1.15;
    u.volume = 1.0;
    const voices = window.speechSynthesis.getVoices();
    const vi = voices.find(v => v.lang && v.lang.toLowerCase().replace('_', '-').startsWith('vi'));
    if (vi) u.voice = vi;
    setTimeout(() => {
      window.speechSynthesis.speak(u);
    }, 150);
  } catch (err) {
    console.warn('Speech synthesis error:', err);
  }
}

function announceViewers(viewerList) {
  if (!Array.isArray(viewerList)) return;
  const currentKeys = new Set();
  viewerList.forEach(v => {
    if (!v.name) return;
    const key = `${v.slot}:${v.name.trim()}`;
    currentKeys.add(key);
    if (!knownViewerKeys.has(key)) {
      speakJoined(v.name);
    }
  });
  knownViewerKeys.clear();
  currentKeys.forEach(k => knownViewerKeys.add(k));
}

function updateViewerHUD(state) {
  const hud = $('viewerHUD');
  if (!hud) return;
  if (!active) {
    hud.hidden = true;
    return;
  }
  hud.hidden = false;
  const count = state.viewers || 0;
  const max = state.maxViewers || 6;
  const countLabel = $('viewerCountLabel');
  if (countLabel) countLabel.textContent = `${count}/${max} NGƯỜI XEM`;

  announceViewers(state.viewerList);

  const listEl = $('viewerChipList');
  if (listEl && Array.isArray(state.viewerList)) {
    listEl.innerHTML = state.viewerList.map(v => {
      const isSelf = (v.slot === mySlot);
      const title = isSelf ? ' title="Chạm để đổi tên"' : '';
      return `<span class="viewer-chip${isSelf ? ' self' : ''}" data-slot="${v.slot}"${title}><i class="fa-solid fa-user"></i>${escapeHtml(v.name)}${isSelf ? ' (Bạn)' : ''}</span>`;
    }).join('');

    const selfChip = listEl.querySelector('.viewer-chip.self');
    if (selfChip) {
      selfChip.onclick = async () => {
        const newName = prompt('Nhập tên hiển thị mới:', myViewerName);
        if (newName && newName.trim() && newName.trim() !== myViewerName) {
          const trimmed = newName.trim().slice(0, 20);
          myViewerName = trimmed;
          try { localStorage.setItem('aov_viewer_name', trimmed); } catch {}
          if ($('viewerName')) $('viewerName').value = trimmed;
          await api('rtc', { op: 'rename', name: trimmed }).catch(() => {});
        }
      };
    }
  }
}

async function connectWithPassword(pwd = '', customName = '') {
  const p = currentPieces || getPieces();
  if (!p) {
    message('Chưa có liên kết phòng.');
    return;
  }
  currentPieces = p;
  stop();
  const g = ++generation;
  badge('KẾT NỐI');
  message('Đang kết nối...');
  try {
    const access = await api('access', { password: pwd }, p[1]);
    if (g !== generation) return;
    grant = access.token;

    const nameToSend = customName || ($('viewerName') ? $('viewerName').value.trim() : '') || myViewerName;
    if (nameToSend) {
      myViewerName = nameToSend;
      try { localStorage.setItem('aov_viewer_name', nameToSend); } catch {}
    }
    const joinRes = await api('rtc', { op: 'join', name: nameToSend });
    if (g !== generation) return;
    mySlot = typeof joinRes?.slot === 'number' ? joinRes.slot : -1;
    hasJoined = true;
    active = true;
    lastServer = Date.now();
    epoch = -1;
    $('join').hidden = true;
    if ($('viewerHUD')) $('viewerHUD').hidden = false;

    const proto = location.protocol === 'https:' ? 'wss:' : 'ws:';
    function openWS() {
      if (!active || g !== generation || ws) return;
      wsLastAttempt = Date.now();
      try {
        const sock = new WebSocket(`${proto}//${location.host}/ws/rooms/${p[0]}?role=rtc&token=${encodeURIComponent(grant)}`);
        ws = sock;
        sock.onopen = () => {
          if (ws !== sock || g !== generation) { sock.close(); return; }
          wsLastPing = Date.now();
          sock.send(JSON.stringify({ op: 'join', name: myViewerName }));
        };
        sock.onmessage = ev => {
          if (ws !== sock || g !== generation) return;
          let msg;
          try { msg = JSON.parse(ev.data); } catch { return; }
          if (msg.type === 'pong') { lastServer = Date.now(); return; }
          if (msg.type === 'closed') {
            stop();
            badge('PHÒNG ĐÓNG');
            message('Phòng đã đóng.');
            return;
          }
          if (msg.type === 'error') {
            if (msg.status === 401 || msg.status === 404) {
              stop();
              badge('PHÒNG ĐÓNG');
              message('Phòng đã đóng.');
            } else if (msg.status === 409) {
              try { sock.send(JSON.stringify({ op: 'join', name: myViewerName })); } catch {}
            }
            return;
          }
          if (msg.type === 'state' && msg.data) {
            lastServer = Date.now();
            if (typeof msg.data.slot === 'number') mySlot = msg.data.slot;
            enqueueApply(msg.data, g);
          }
        };
        sock.onclose = () => { if (ws === sock) ws = null; };
        sock.onerror = () => { if (ws === sock) { try { sock.close(); } catch {} ws = null; } };
      } catch {
        ws = null;
      }
    }
    openWS();

    while (active && g === generation) {
      if (ws && ws.readyState === WebSocket.OPEN) {
        if (Date.now() - wsLastPing >= 10000) {
          wsLastPing = Date.now();
          try { ws.send(JSON.stringify({ op: 'ping' })); } catch {}
        }
        await metrics().catch(() => {});
      } else {
        if (!ws && Date.now() - wsLastAttempt >= 8000) openWS();
        try {
          const s = await api('rtc');
          if (g !== generation) break;
          lastServer = Date.now();
          await enqueueApply(s, g);
          await flush();
          await metrics();
        } catch (error) {
          if ([401, 404].includes(error.status)) {
            stop();
            badge('PHÒNG ĐÓNG');
            message('Phòng đã đóng.');
            break;
          }
          if (error.status === 409) {
            const res = await api('rtc', { op: 'join', name: myViewerName }).catch(() => {});
            if (typeof res?.slot === 'number') mySlot = res.slot;
          }
          message('Đang kết nối lại...');
        }
      }

      if (!active || g !== generation) break;

      // Run stall/timeout watchdog in BOTH WebSocket and HTTP modes
      const curState = latestState;
      if (curState?.publisherOnline && peer) {
        const isConnecting = peer.connectionState === 'connecting' || peer.iceConnectionState === 'checking';
        const isConnectedNoFrames = (peer.connectionState === 'connected' || peer.iceConnectionState === 'connected') && latestFrames <= 0;
        if (isConnecting || isConnectedNoFrames) {
          if (!connectingSince) connectingSince = Date.now();
          if (Date.now() - connectingSince > 12000 && latestFrames <= 0) {
            connectingSince = 0;
            triggerAutoReconnect('Quá hạn kết nối. Đang kết nối lại...');
          }
        } else {
          connectingSince = 0;
        }
      } else {
        connectingSince = 0;
      }

      if (Date.now() - lastServer > 30000) {
        stop();
        badge('MẤT MẠNG');
        message('Mất kết nối máy chủ.');
        break;
      }
      await sleep(2000);
    }
  } catch (error) {
    if (error.status === 403) {
      $('join').hidden = false;
      badge('MẬT KHẨU');
      message('Phòng yêu cầu mật khẩu.');
    } else if (error.status === 409) {
      badge('PHÒNG ĐẦY');
      message('Phòng đã đủ 6 người xem.');
    } else {
      badge('LỖI');
      message(error.message || 'Lỗi kết nối.');
    }
  }
}

$('join').addEventListener('submit', async e => {
  e.preventDefault();
  if ('speechSynthesis' in window) {
    try { window.speechSynthesis.resume?.(); } catch {}
  }
  const nameVal = $('viewerName') ? $('viewerName').value.trim() : '';
  if (!nameVal) {
    if ($('viewerName')) $('viewerName').focus();
    message('Vui lòng nhập tên người xem.');
    return;
  }
  const pwdVal = $('password') ? $('password').value : '';
  await connectWithPassword(pwdVal, nameVal);
});

$('stop').onclick = () => {
  stop();
};

function isPipActive() {
  if (document.pictureInPictureElement) return true;
  if (typeof video.webkitPresentationMode === 'string') {
    return video.webkitPresentationMode === 'picture-in-picture';
  }
  return false;
}

function updatePipUI(active) {
  const pipBtn = $('pip');
  const quickPip = $('quickPip');
  if (pipBtn) {
    pipBtn.innerHTML = active
      ? '<i class="fa-solid fa-compress"></i> ĐÓNG CỬA SỔ'
      : '<i class="fa-solid fa-clone"></i> CỬA SỔ NHỎ (PiP)';
    pipBtn.classList.toggle('pip-active', !!active);
  }
  if (quickPip) {
    quickPip.innerHTML = active
      ? '<i class="fa-solid fa-compress"></i> <span>ĐÓNG CỬA SỔ</span>'
      : '<i class="fa-solid fa-clone"></i> <span>CỬA SỔ NHỎ</span>';
    quickPip.classList.toggle('pip-active', !!active);
  }
}

async function togglePiP() {
  try {
    if ('audioSession' in navigator) {
      try { navigator.audioSession.type = 'playback'; } catch {}
    }
    if ('mediaSession' in navigator) {
      try {
        navigator.mediaSession.metadata = new MediaMetadata({
          title: 'Ma Giáo - Thắng Bại Tại Map',
          artist: 'Radar Trực Tiếp',
          album: 'Live Radar VIP'
        });
      } catch {}
    }

    // 1. WebKit presentation mode (Native iOS Safari on iPhone & iPad)
    if (typeof video.webkitSetPresentationMode === 'function') {
      const mode = video.webkitPresentationMode;
      const target = mode === 'picture-in-picture' ? 'inline' : 'picture-in-picture';
      video.webkitSetPresentationMode(target);
      updatePipUI(target === 'picture-in-picture');
      return;
    }

    // 2. Standard W3C PiP (Chrome, Edge, Android, Desktop Safari)
    if (document.pictureInPictureElement) {
      await document.exitPictureInPicture();
      updatePipUI(false);
    } else if (video.requestPictureInPicture) {
      await video.requestPictureInPicture();
      updatePipUI(true);
    } else {
      message('Trình duyệt chưa hỗ trợ cửa sổ nhỏ PiP.');
    }
  } catch (err) {
    console.warn('PiP error:', err);
    if (typeof video.webkitSetPresentationMode === 'function') {
      try {
        video.webkitSetPresentationMode('picture-in-picture');
        updatePipUI(true);
        return;
      } catch {}
    }
    message('Không thể mở cửa sổ nhỏ. Hãy chạm phát video trước.');
  }
}

video.addEventListener('enterpictureinpicture', () => updatePipUI(true));
video.addEventListener('leavepictureinpicture', () => updatePipUI(false));
if (typeof video.webkitSetPresentationMode === 'function') {
  video.addEventListener('webkitpresentationmodechanged', () => {
    updatePipUI(video.webkitPresentationMode === 'picture-in-picture');
  });
}

video.onclick = () => {
  if (video.paused) {
    video.play().catch(() => {});
    if ($('tapToPlay')) $('tapToPlay').hidden = true;
  } else {
    togglePiP();
  }
};

video.onplaying = () => {
  if ($('tapToPlay')) $('tapToPlay').hidden = true;
  video.hidden = false;
  if ($('quickPip')) $('quickPip').hidden = false;
  if ($('placeholder')) $('placeholder').hidden = true;
  badge('TRỰC TIẾP');
  message('Đang phát trực tiếp');
  updatePipUI(isPipActive());
};

if ($('quickPip')) {
  $('quickPip').onclick = (e) => {
    e.stopPropagation();
    togglePiP();
  };
}

if ($('tapToPlay')) {
  $('tapToPlay').onclick = () => {
    video.play().catch(() => {});
    $('tapToPlay').hidden = true;
  };
}

$('fullscreen').onclick = () => {
  if ($('stage').requestFullscreen) $('stage').requestFullscreen().catch(() => {});
  else if (video.webkitEnterFullscreen) video.webkitEnterFullscreen();
};

$('pip').onclick = () => {
  togglePiP();
};

window.addEventListener('pagehide', () => {
  if (!isPipActive()) {
    stop();
  }
});

function updateRoomState() {
  const p = getPieces();
  if (p) {
    currentPieces = p;
    $('join').hidden = false;
    if ($('viewerName')) {
      $('viewerName').value = myViewerName;
      if (!myViewerName) $('viewerName').focus();
    }
    badge('SẴN SÀNG');
    message('Nhập tên rồi bấm Vào Phòng.');
  } else {
    currentPieces = null;
    $('join').hidden = true;
    if ($('viewerHUD')) $('viewerHUD').hidden = true;
    badge('CHỜ LINK');
    message('Chưa có liên kết phòng.');
  }
}

window.addEventListener('hashchange', updateRoomState);
updateRoomState();

if ('speechSynthesis' in window) {
  try {
    window.speechSynthesis.onvoiceschanged = () => {
      try { window.speechSynthesis.getVoices(); } catch {}
    };
  } catch {}
}
