import { createRTC } from './rtc.mjs';
import { createKeyStore } from './key-store.mjs';
import { acceptWebSocket } from './ws.mjs';
import http from 'node:http';
import { randomBytes, scrypt, timingSafeEqual } from 'node:crypto';
import { promisify } from 'node:util';
import { readFile } from 'node:fs/promises';
import { fileURLToPath } from 'node:url';
const derive = promisify(scrypt);
const token = () => randomBytes(24).toString('base64url');
const ROOM_ID_CHARS = '23456789ABCDEFGHJKLMNPQRSTUVWXYZ';
function generateRoomId() {
  let id = '';
  const bytes = randomBytes(5);
  for (let i = 0; i < 5; i++) {
    id += ROOM_ID_CHARS[bytes[i] % ROOM_ID_CHARS.length];
  }
  return id;
}
const same = (a, b) => typeof a === 'string' && typeof b === 'string' && Buffer.byteLength(a) === Buffer.byteLength(b) && timingSafeEqual(Buffer.from(a), Buffer.from(b));
const bearer = req => req.headers.authorization?.replace(/^Bearer /, '') || '';
const fail = (status, message) => Object.assign(new Error(message), { status });
export function parsePublisherKeys(value = '') {
  if (!value) return new Map();
  const result = new Map(), secrets = new Set();
  for (const raw of value.split(/[;,]/)) {
    const item = raw.trim(); if (!item) continue;
    const at = item.indexOf('=');
    const name = item.slice(0, at).trim(), secret = item.slice(at + 1).trim();
    if (at < 1 || !/^[A-Za-z0-9_-]{1,32}$/.test(name)) throw Error('PUBLISHER_KEYS contains an invalid name');
    if (secret.length < 24) throw Error(`Publisher key ${name} must contain at least 24 characters`);
    if (result.has(name) || secrets.has(secret)) throw Error('PUBLISHER_KEYS contains a duplicate name or key');
    result.set(name, secret); secrets.add(secret);
  }
  return result;
}
async function body(req, max) {
  const chunks = []; let size = 0;
  for await (const chunk of req) { size += chunk.length; if (size > max) throw fail(413, 'Payload too large'); chunks.push(chunk); }
  return Buffer.concat(chunks);
}
export function createApp({ adminKey, publisherKeys = '', publicURL, now = Date.now, lease = 180000, startupLease = 600000, iceServers, turnURLs, turnSecret, keyStore, keyStoreURL, keyStoreSecret, fetchImpl } = {}) {
  if (!adminKey || adminKey.length < 24) throw Error('ADMIN_KEY must contain at least 24 characters');
  const publishers = publisherKeys instanceof Map ? publisherKeys : parsePublisherKeys(publisherKeys);
  for (const secret of publishers.values()) if (same(secret, adminKey)) throw Error('A publisher key must not equal ADMIN_KEY');
  const base = new URL(publicURL);
  if (base.protocol !== 'https:' || base.pathname !== '/' || base.search || base.hash || base.username || base.password) throw Error('PUBLIC_URL must be an HTTPS origin');
  const rooms = new Map(), rates = new Map(), pairs = new Map();
  const broadcastLogs = [];
  function addLog(source, msg) {
    const entry = `[${new Date().toISOString()}] [${source}] ${msg}`;
    console.log(entry);
    broadcastLogs.push(entry);
    if (broadcastLogs.length > 250) broadcastLogs.shift();
  }
  const managedKeys = keyStore === undefined ? createKeyStore({ url: keyStoreURL, secret: keyStoreSecret, now, fetchImpl }) : keyStore;
  async function publisherFor(secret) {
    if (same(secret, adminKey)) return { id: 'admin', admin: true };
    for (const [id, value] of publishers) if (same(secret, value)) return { id, admin: false };
    return managedKeys ? managedKeys.authorize(secret) : null;
  }
  const assets = new Map([
    ['/', ['index.html', 'text/html; charset=utf-8']],
    ['/viewer.js', ['viewer.js', 'text/javascript; charset=utf-8']],
    ['/style.css', ['style.css', 'text/css; charset=utf-8']],
    ['/admin', ['admin.html', 'text/html; charset=utf-8']],
    ['/admin.css', ['admin.css', 'text/css; charset=utf-8']],
    ['/admin.js', ['admin.js', 'text/javascript; charset=utf-8']],
    ['/thove-nb-logo.jpg', ['thove-nb-logo.jpg', 'image/jpeg']],
    ['/hero-art.jpg', ['hero-art.jpg', 'image/jpeg']]
  ]);
  // A broadcasting room has no fixed lifetime. It closes only when the app
  // explicitly deletes it or publisher activity has been absent for `lease`.
  function expired(room) {
    const publisher = Math.max(0, ...(room.rtcSlots || []).map(x => x.publisherAt || 0));
    const lastPublisherActivity = Math.max(room.lastFrame, publisher);
    return lastPublisherActivity
      ? now() - lastPublisherActivity > lease
      : now() - room.created > startupLease;
  }
  function roomStatus(room) {
    const slots = room.rtcSlots || [];
    const activeSlots = slots.filter(x => x.viewer && now() - x.viewerAt < 25000);
    const viewers = activeSlots.length;
    const pubOnline = slots.some(x => x.publisherAt && now() - x.publisherAt < 15000) || (room.lastFrame > 0 && now() - room.lastFrame < 15000);
    const live = activeSlots.filter(x => x.answer && now() - x.publisherAt < 15000).length;
    const viewerList = activeSlots.map(x => ({ slot: slots.indexOf(x), name: x.viewerName || ('Đồng đội ' + (slots.indexOf(x) + 1)) }));
    return { paired: !!room.paired, live: live > 0, viewer: viewers > 0, viewers, liveViewers: live, maxViewers: 6, viewerList, publisherOnline: pubOnline };
  }
  function closeRoomSockets(room) {
    if (!room?.wsClients) return;
    for (const c of [...room.wsClients]) {
      try { c.ws.sendJSON({ type: 'closed' }); c.ws.close(4004, 'Room closed'); } catch {}
    }
    room.wsClients.clear();
  }
  function pushRoomStatus(room) {
    if (!room?.wsClients?.size) return;
    let payload = null;
    for (const c of room.wsClients) {
      if (c.role === 'status' && !c.ws.closed) {
        if (!payload) payload = JSON.stringify({ type: 'status', data: roomStatus(room) });
        c.ws.sendText(payload);
      }
    }
  }
  function pushSlotState(room, id, slotIndex, excludeWs = null) {
    if (!room?.wsClients?.size || !Number.isInteger(slotIndex)) return;
    for (const c of room.wsClients) {
      if (c.role !== 'rtc' || c.ws.closed || c.ws === excludeWs) continue;
      if (c.slot !== slotIndex) continue;
      try {
        const state = rtc(room, id, c.key, 'GET', undefined, slotIndex);
        c.ws.sendJSON({ type: 'state', data: state });
      } catch {}
    }
  }
  function cleanup() {
    for (const [id, r] of rooms) {
      if (expired(r)) { closeRoomSockets(r); rooms.delete(id); }
      else {
        if (now() - r.lastFrame > 10000) r.frame = null;
        if (r.rtcSlots) {
          let changed = false;
          r.rtcSlots.forEach((slot, idx) => {
            if (slot.viewer && now() - slot.viewerAt > 25000) {
              r.viewerSlots?.delete(slot.viewer);
              slot.viewer = null;
              slot.viewerName = null;
              slot.epoch++;
              slot.offer = null;
              slot.answer = null;
              slot.publisherCandidates = [];
              slot.viewerCandidates = [];
              pushSlotState(r, id, idx);
              changed = true;
            }
          });
          if (changed) pushRoomStatus(r);
        }
      }
    }
    for (const [key, value] of pairs) if (now() > value.until || !rooms.has(value.id)) pairs.delete(key);
    for (const [key, value] of rates) if (now() >= value.until) rates.delete(key);
  }
  const interval = setInterval(cleanup, 5000); interval.unref();
  const wsPingInterval = setInterval(() => {
    for (const r of rooms.values()) {
      if (!r.wsClients) continue;
      for (const c of [...r.wsClients]) {
        if (c.ws.closed) { r.wsClients.delete(c); continue; }
        if (!c.ws.alive) {
          c.ws.missedPings = (c.ws.missedPings || 0) + 1;
          // Allow 1 missed ping (~40s tolerance) for throttled mobile background sockets
          if (c.ws.missedPings >= 2) { c.ws._finish(); continue; }
        }
        c.ws.alive = false;
        c.ws.ping();
      }
    }
  }, 20000); wsPingInterval.unref();
  function limited(key, cap, period) {
    if (!rates.has(key) && rates.size >= 10000) throw fail(503, 'Busy');
    let r = rates.get(key);
    if (!r || now() >= r.until) { r = { count: 0, until: now() + period }; rates.set(key, r); }
    if (++r.count > cap) throw fail(429, 'Too many attempts');
  }
  const rtc = createRTC({now,fail,limited,iceServers,turnURLs,turnSecret,maxViewers:6});
  const server = http.createServer(async (req, res) => {
    const send = (status, value) => { res.writeHead(status, { 'Content-Type': 'application/json' }); res.end(value ? JSON.stringify(value) : undefined); };
    res.setHeader('Cache-Control', 'no-store');
    res.setHeader('X-Content-Type-Options', 'nosniff');
    res.setHeader('Referrer-Policy', 'no-referrer');
    res.setHeader('Content-Security-Policy', "default-src 'self'; img-src 'self' data: blob: https:; font-src 'self' https: data:; script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline' https:; connect-src 'self' https: wss: ws: stun: turn: turns: *.cloudflare.com *.metered.ca *.google.com; media-src 'self' blob:; frame-ancestors 'none'; base-uri 'none'; form-action 'self'");
    try {
      const path = new URL(req.url, 'http://localhost').pathname;
      if ((req.method === 'GET' || req.method === 'HEAD') && assets.has(path)) {
        const [name, type] = assets.get(path); res.setHeader('Content-Type', type);
        res.end(req.method === 'HEAD' ? undefined : await readFile(new URL(`public/${name}`, import.meta.url))); return;
      }
      if (path === '/health' && (req.method === 'GET' || req.method === 'HEAD')) {
        if (req.method === 'HEAD') { res.writeHead(200, { 'Content-Type': 'application/json' }); res.end(); return; }
        send(200, { ok: true }); return;
      }
      if (path === '/api/broadcast/log' && req.method === 'POST') {
        let b; try { b = JSON.parse((await body(req, 4096)).toString()); } catch {}
        if (b && typeof b.msg === 'string') {
          addLog(b.source || 'UNKNOWN', b.msg);
        }
        send(200, { ok: true }); return;
      }
      if (path === '/api/broadcast/logs' && req.method === 'GET') {
        send(200, { logs: broadcastLogs }); return;
      }
      const adminMatch = /^\/api\/admin\/keys(?:\/([a-f0-9]{16}))?$/.exec(path);
      if (adminMatch) {
        limited('admin:' + req.socket.remoteAddress, 90, 60000);
        if (!same(bearer(req), adminKey)) throw fail(401, 'Sai ADMIN_KEY');
        if (!managedKeys) throw fail(503, 'Chưa cấu hình Google Sheets');
        const keyId = adminMatch[1];
        if (!keyId && req.method === 'GET') { send(200, { keys: await managedKeys.list(true) }); return; }
        if (!keyId && req.method === 'POST') {
          let input; try { input = JSON.parse((await body(req, 4096)).toString()); } catch { throw fail(400, 'Dữ liệu không hợp lệ'); }
          send(201, { key: await managedKeys.create(input) }); return;
        }
        if (keyId && req.method === 'PATCH') {
          let input; try { input = JSON.parse((await body(req, 4096)).toString()); } catch { throw fail(400, 'Dữ liệu không hợp lệ'); }
          const record = await managedKeys.update(keyId, input);
          if (input.enabled === false) for (const [roomId, room] of rooms) if (room.owner === `sheet:${keyId}`) rooms.delete(roomId);
          send(200, { key: record }); return;
        }
        if (keyId && req.method === 'DELETE') {
          await managedKeys.remove(keyId);
          for (const [roomId, room] of rooms) if (room.owner === `sheet:${keyId}`) rooms.delete(roomId);
          send(204); return;
        }
        throw fail(405, 'Method not allowed');
      }
      if (path === '/api/rooms' && req.method === 'POST') {
        limited('create:' + req.socket.remoteAddress, 20, 60000);
        const publisher = await publisherFor(bearer(req));
        if (!publisher) throw fail(401, 'Unauthorized');
        cleanup(); if (rooms.size >= 50) throw fail(503, 'Room limit reached');
        let input; try { input = JSON.parse((await body(req, 2048)).toString()); } catch (e) { throw e.status ? e : fail(400, 'Invalid JSON'); }
        if (typeof input?.password !== 'string' || input.password.length > 128) throw fail(400, 'Invalid password');
        const deviceId = req.headers['x-device-id'] || input?.deviceId || null;
        const salt = randomBytes(16);
        const hash = input.password ? await derive(input.password, salt, 32) : null;
        const id = generateRoomId();
        const publishToken = token(), viewToken = token();
        const defaultCrop = { x: 0.055, y: 0.002, width: 0.144, height: 0.311, referenceAspect: 2.165, rotate180: true, version: 3 };
        const crop = input?.crop || defaultCrop;
        const fps = Number.isFinite(input?.fps) ? input.fps : 30;
        const quality = Number.isFinite(input?.quality) ? input.quality : 0.7;
        rooms.set(id, { owner: publisher.id, deviceId, publishToken, viewToken, salt, hash, created: now(), lastFrame: 0, frame: null, seq: 0, grants: new Set(), crop, fps, quality, paired: true });
        addLog('SERVER', `[CREATE ROOM] id: ${id}, owner: ${publisher.id}, device: ${deviceId || 'none'}`);
        send(201, { id, publishToken, viewerURL: `${base.origin}/#${id}.${viewToken}` }); return;
      }
      if (path === '/api/broadcast/auto-pair' && req.method === 'POST') {
        limited('autopair:' + req.socket.remoteAddress, 60, 60000);
        const publisher = await publisherFor(bearer(req));
        if (!publisher) throw fail(401, 'Unauthorized');
        cleanup();
        let input; try { input = JSON.parse((await body(req, 2048)).toString()); } catch {}
        const clientDeviceId = req.headers['x-device-id'] || input?.deviceId || null;
        const requestedRoomId = req.headers['x-room-id'] || input?.roomId || null;

        let activeRoom = null, activeId = null;

        // 1. Exact match by requested room ID if provided
        if (requestedRoomId && rooms.has(requestedRoomId)) {
          const r = rooms.get(requestedRoomId);
          if (!expired(r) && (r.owner === publisher.id || (clientDeviceId && r.deviceId === clientDeviceId))) {
            activeRoom = r;
            activeId = requestedRoomId;
          }
        }

        // 2. Match by unique device ID (ensures distinct iPhones never collide)
        if (!activeRoom && clientDeviceId) {
          for (const [id, r] of rooms) {
            if (r.deviceId === clientDeviceId && !expired(r)) {
              if (!activeRoom || r.created > activeRoom.created) {
                activeRoom = r;
                activeId = id;
              }
            }
          }
        }

        // 3. Fallback: match by publisher.id only if neither device has a specific deviceId
        if (!activeRoom) {
          for (const [id, r] of rooms) {
            const matchDevice = clientDeviceId ? (!r.deviceId || r.deviceId === clientDeviceId) : !r.deviceId;
            if (r.owner === publisher.id && matchDevice && !expired(r)) {
              if (!activeRoom || r.created > activeRoom.created) {
                activeRoom = r;
                activeId = id;
              }
            }
          }
        }

        const defaultCrop = { x: 0.055, y: 0.002, width: 0.144, height: 0.311, referenceAspect: 2.165, rotate180: true, version: 3 };
        if (!activeRoom) {
          const salt = randomBytes(16);
          const id = generateRoomId();
          const publishToken = token(), viewToken = token();
          activeRoom = {
            owner: publisher.id,
            deviceId: clientDeviceId,
            publishToken,
            viewToken,
            salt,
            hash: null,
            created: now(),
            lastFrame: 0,
            frame: null,
            seq: 0,
            grants: new Set(),
            crop: defaultCrop,
            fps: 30,
            quality: 0.7,
            paired: true
          };
          rooms.set(id, activeRoom);
          activeId = id;
          addLog('SERVER', `[AUTO-PAIR] Initialized fresh room ${activeId} for publisher ${publisher.id}, device: ${clientDeviceId || 'none'}`);
        } else {
          activeRoom.paired = true;
          // Clean up older stale rooms ONLY of the SAME device (prevents deleting other devices' rooms)
          for (const [id, r] of rooms) {
            const sameScope = clientDeviceId ? (r.deviceId === clientDeviceId) : (r.owner === publisher.id && !r.deviceId);
            if (sameScope && id !== activeId) {
              const hasViewers = (r.rtcSlots || []).some(x => x.viewer && now() - x.viewerAt < 25000);
              if (!hasViewers) {
                addLog('SERVER', `[AUTO-PAIR] Pruning stale room ${id} for device ${clientDeviceId || publisher.id}`);
                rooms.delete(id);
              }
            }
          }
          addLog('SERVER', `[AUTO-PAIR] Paired device ${clientDeviceId || publisher.id} with room ${activeId}`);
        }
        const config = {
          server: base.origin,
          room: {
            id: activeId,
            publishToken: activeRoom.publishToken,
            viewerURL: `${base.origin}/#${activeId}.${activeRoom.viewToken}`
          },
          crop: activeRoom.crop || defaultCrop,
          fps: activeRoom.fps || 30,
          quality: activeRoom.quality || 0.7,
          enabled: true
        };
        send(200, config);
        return;
      }
      if (path === '/api/pair' && req.method === 'POST') {
        limited('pair:' + req.socket.remoteAddress, 60, 60000);
        const key = bearer(req), pair = pairs.get(key);
        if (!pair || now() > pair.until) { pairs.delete(key); throw fail(404, 'Pair expired'); }
        const r = rooms.get(pair.id);
        if (!r || expired(r)) { pairs.delete(key); throw fail(404, 'Room closed'); }
        pairs.delete(key); r.paired = true;
        send(200, pair.config); return;
      }
      const match = /^\/api\/rooms\/([A-Za-z0-9]{5,16})(?:\/(frame|access|pair|status|rtc))?$/.exec(path);
      if (!match) throw fail(404, 'Not found');
      const [, id, action] = match;
      const room = rooms.get(id);
      if (!room || expired(room)) { rooms.delete(id); throw fail(404, 'Room closed'); }
      if (action === 'rtc') {
        const key = bearer(req);
        if (!same(key,room.publishToken) && !room.grants.has(key)) throw fail(401,'Unauthorized');
        const slot = new URL(req.url, 'http://localhost').searchParams.get('slot');
        let input;
        if (req.method === 'POST') {
          try { input = JSON.parse((await body(req, 70000)).toString()); } catch(e) { throw e.status ? e : fail(400,'Invalid JSON'); }
          addLog('SERVER', `[RTC POST] room: ${id}, slot: ${slot || 0}, op: ${input?.op}, role: ${same(key, room.publishToken) ? 'PUB' : 'VIEW'}`);
        }
        if (rooms.get(id)!==room || expired(room)) throw fail(404,'Room closed');
        const rtcResult = rtc(room,id,key,req.method,input,slot);
        if (req.method === 'POST') {
          pushSlotState(room, id, rtcResult.slot);
          pushRoomStatus(room);
        }
        send(200,rtcResult);return;
      }
      if (action === 'status' && req.method === 'GET') {
        if (!same(bearer(req), room.publishToken)) throw fail(401, 'Unauthorized');
        send(200, roomStatus(room)); return;
      }
      if (action === 'pair' && req.method === 'POST') {
        if (!same(bearer(req), room.publishToken)) throw fail(401, 'Unauthorized');
        limited('pair-create:' + id, 10, 60000);
        let c; try { c = JSON.parse((await body(req, 4096)).toString()); } catch(e) { throw e.status ? e : fail(400,'Invalid JSON'); }
        const v = c?.crop;
        if (!v || !['x','y','width','height','referenceAspect'].every(k => Number.isFinite(v[k])) ||
            v.x < 0 || v.y < 0 || v.width < 0.02 || v.height < 0.02 || v.x + v.width > 1.001 || v.y + v.height > 1.001 ||
            v.referenceAspect <= 0 || !Number.isFinite(c.fps) || c.fps < 1 || c.fps > 60 ||
            !Number.isFinite(c.quality) || c.quality < 0.3 || c.quality > 0.9) throw fail(400,'Invalid crop or quality');
        if (rooms.get(id) !== room || expired(room)) throw fail(404,'Room closed');
        for (const [k,p] of pairs) if (p.id === id) pairs.delete(k);
        const key = token();
        const config = { server: base.origin, room: { id, publishToken: room.publishToken, viewerURL: `${base.origin}/#${id}.${room.viewToken}` }, crop: v, fps: c.fps, quality: c.quality, enabled: true };
        pairs.set(key, { id, config, until: now() + 90000 }); room.paired = false;
        send(201, { pairURL: `${base.origin}/#pair.${key}` }); return;
      }
      if (!action && req.method === 'DELETE') {
        if (!same(bearer(req), room.publishToken)) throw fail(401, 'Unauthorized');
        closeRoomSockets(room);
        rooms.delete(id); send(204); return;
      }
      if (action === 'access' && req.method === 'POST') {
        limited('access:' + id, 40, 60000);
        const reqToken = bearer(req);
        if (reqToken && !same(reqToken, room.viewToken)) throw fail(401, 'Invalid viewing link');
        let input; try { input = JSON.parse((await body(req, 2048)).toString()); } catch (e) { throw e.status ? e : fail(400, 'Invalid JSON'); }
        if (typeof input?.password !== 'string' || input.password.length > 128) throw fail(400, 'Invalid password');
        if (room.hash) {
          const candidate = await derive(input.password, room.salt, 32);
          if (!timingSafeEqual(candidate, room.hash)) throw fail(403, 'Password required or incorrect');
        }
        if (rooms.get(id)!==room || expired(room)) throw fail(404,'Room closed');
        if (room.grants.size >= 100) throw fail(429, 'Viewer limit reached');
        const session = token(); room.grants.add(session); send(200, { token: session }); return;
      }
      if (action === 'frame' && req.method === 'POST') {
        if (!same(bearer(req), room.publishToken)) throw fail(401, 'Unauthorized');
        limited('frame:' + id, 15, 1000);
        if (req.headers['content-type'] !== 'image/jpeg') throw fail(415, 'JPEG required');
        const data = await body(req, 512 * 1024);
        if (data.length < 4 || data[0] !== 0xff || data[1] !== 0xd8 || data.at(-2) !== 0xff || data.at(-1) !== 0xd9) throw fail(400, 'Invalid JPEG');
        // Recheck after the await: a concurrent close must not revive the room.
        if (rooms.get(id) !== room || expired(room)) throw fail(404, 'Room closed');
        room.frame = data; room.lastFrame = now(); room.seq++;
        send(204); return;
      }
      if (action === 'frame' && req.method === 'GET') {
        if (!room.grants.has(bearer(req))) throw fail(401, 'Unauthorized');
        limited('get:' + id + ':' + bearer(req), 15, 1000);
        if (!room.frame || now() - room.lastFrame > 10000) { send(204); return; }
        res.setHeader('X-Frame-Sequence', String(room.seq));
        res.setHeader('X-Frame-Age', String(now() - room.lastFrame));
        res.setHeader('Content-Type', 'image/jpeg'); res.end(room.frame); return;
      }
      throw fail(405, 'Method not allowed');
    } catch (e) {
      if (!res.headersSent && !res.destroyed) send(e.status || 500, { error: e.status ? e.message : 'Server error' });
    }
  });
  server.on('upgrade', (req, socket, head) => {
    try {
      const url = new URL(req.url, 'http://localhost');
      const m = /^\/ws\/rooms\/([A-Za-z0-9]{5,16})$/.exec(url.pathname);
      if (!m) { socket.write('HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n'); socket.destroy(); return; }
      const id = m[1];
      const room = rooms.get(id);
      if (!room || expired(room)) {
        if (room) { closeRoomSockets(room); rooms.delete(id); }
        socket.write('HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n'); socket.destroy(); return;
      }
      const key = bearer(req) || url.searchParams.get('token') || '';
      const role = url.searchParams.get('role') || 'rtc';
      const isPub = same(key, room.publishToken);
      const isViewer = !isPub && room.grants.has(key);
      if ((role === 'status' && !isPub) || (!isPub && !isViewer)) {
        socket.write('HTTP/1.1 401 Unauthorized\r\nConnection: close\r\n\r\n'); socket.destroy(); return;
      }
      const ws = acceptWebSocket(req, socket, head);
      if (!ws) return;

      const rawSlot = url.searchParams.get('slot');
      let parsedSlot = rawSlot !== null && rawSlot !== '' ? Number(rawSlot) : (isPub ? 0 : null);
      if (!isPub && parsedSlot === null && room.viewerSlots?.has(key)) {
        parsedSlot = room.viewerSlots.get(key);
      }
      const client = { ws, role, publisher: isPub, key, slot: Number.isInteger(parsedSlot) ? parsedSlot : null };
      room.wsClients ||= new Set();
      room.wsClients.add(client);

      if (role === 'status') {
        ws.sendJSON({ type: 'status', data: roomStatus(room) });
      } else if (role === 'rtc') {
        if ((isPub || isViewer) && Number.isInteger(client.slot)) {
          try {
            const st = rtc(room, id, key, 'GET', undefined, client.slot);
            ws.sendJSON({ type: 'state', data: st });
            pushRoomStatus(room);
          } catch {}
        }
        ws.on('message', text => {
          if (rooms.get(id) !== room || expired(room)) {
            ws.sendJSON({ type: 'closed' }); ws.close(4004, 'Room closed'); return;
          }
          let msg;
          try { msg = JSON.parse(text); } catch { ws.sendJSON({ type: 'error', status: 400, error: 'Invalid JSON' }); return; }
          if (!msg || typeof msg !== 'object') return;
          if (msg.op === 'ping') {
            try {
              const st = rtc(room, id, key, 'GET', undefined, client.slot);
              if (Number.isInteger(st.slot)) client.slot = st.slot;
            } catch {}
            ws.sendJSON({ type: 'pong' });
            return;
          }
          try {
            const res = rtc(room, id, key, 'POST', msg, client.slot);
            if (Number.isInteger(res.slot)) client.slot = res.slot;
            if (msg.op === 'rename' || msg.op === 'leave') {
              ws.sendJSON({ type: 'ok', op: msg.op, data: res });
            } else {
              ws.sendJSON({ type: 'state', data: res });
            }
            if (Number.isInteger(res.slot)) {
              pushSlotState(room, id, res.slot, ws);
            }
            pushRoomStatus(room);
          } catch (e) {
            ws.sendJSON({ type: 'error', status: e.status || 400, error: e.message || 'Signal error' });
            if (e.status === 401 || e.status === 404) ws.close(4001, e.message || 'Unauthorized');
          }
        });
      }

      ws.on('close', (info = {}) => {
        room.wsClients?.delete(client);
        // Only tear down WebRTC immediately on intentional clean close (tab closed / explicit disconnect).
        // On abnormal drops (mobile background throttle, 4G switch, proxy timeout), keep the active
        // WebRTC slot alive for the 25s lease so the live video stream does not stall/freeze.
        if (info.clean && role === 'rtc' && !isPub && Number.isInteger(client.slot) && rooms.get(id) === room) {
          const stillConnected = [...(room.wsClients || [])].some(c => c.role === 'rtc' && c.key === key && !c.ws.closed);
          if (!stillConnected) {
            try {
              rtc(room, id, key, 'POST', { op: 'leave' }, client.slot);
              pushSlotState(room, id, client.slot);
              pushRoomStatus(room);
            } catch {}
          }
        }
      });
    } catch {
      try { socket.destroy(); } catch {}
    }
  });
  server.requestTimeout = 15000;
  server.headersTimeout = 10000;
  server.on('close', () => { clearInterval(interval); clearInterval(wsPingInterval); });
  return server;
}
if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const app = createApp({
    adminKey: process.env.ADMIN_KEY,
    publisherKeys: process.env.PUBLISHER_KEYS,
    publicURL: process.env.PUBLIC_URL,
    keyStoreURL: process.env.KEY_STORE_URL || 'https://script.google.com/macros/s/AKfycbzSd7BkzeAECIu1xywgr3Z00eQs-EjuteV45Z7YzUcqR1Haz-usFL0pRt_I2s8uObNZ/exec',
    keyStoreSecret: process.env.KEY_STORE_SECRET || 'ArvtD7gfP0Kc8FJDPEO3carFFGt3w3AF',
    iceServers: (() => {
      if (!process.env.ICE_SERVERS_JSON) return undefined;
      try {
        const raw = JSON.parse(process.env.ICE_SERVERS_JSON);
        if (JSON.stringify(raw).includes('metered.ca') || JSON.stringify(raw).includes('openrelay')) return undefined;
        return raw;
      } catch { return undefined; }
    })(),
    turnURLs: process.env.TURN_URLS?.split(',').filter(Boolean),
    turnSecret: process.env.TURN_SECRET
  });
  app.listen(Number(process.env.PORT || 8080), '0.0.0.0', () => console.log('NB Web Map listening'));
}
