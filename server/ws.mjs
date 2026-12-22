import { createHash } from 'node:crypto';
import { EventEmitter } from 'node:events';

const WS_GUID = '258EAFA5-E914-47DA-95CA-C5AB0DC85B11';
const MAX_PAYLOAD = 128 * 1024; // 128 KB max message size

function encodeFrame(opcode, payloadBuf) {
  const len = payloadBuf.length;
  let header;
  if (len < 126) {
    header = Buffer.allocUnsafe(2);
    header[0] = 0x80 | opcode;
    header[1] = len;
  } else if (len < 65536) {
    header = Buffer.allocUnsafe(4);
    header[0] = 0x80 | opcode;
    header[1] = 126;
    header.writeUInt16BE(len, 2);
  } else {
    header = Buffer.allocUnsafe(10);
    header[0] = 0x80 | opcode;
    header[1] = 127;
    header.writeBigUInt64BE(BigInt(len), 2);
  }
  return Buffer.concat([header, payloadBuf]);
}

export class WSConnection extends EventEmitter {
  constructor(socket, head) {
    super();
    this.socket = socket;
    this.closed = false;
    this.cleanClose = false;
    this.alive = true;
    this.missedPings = 0;
    this.buffer = head && head.length ? Buffer.from(head) : Buffer.alloc(0);
    this.fragments = [];
    this.fragmentOpcode = 0;

    socket.setNoDelay(true);
    socket.setTimeout(0);

    socket.on('data', chunk => this._onData(chunk));
    socket.on('end', () => this._finish());
    socket.on('close', () => this._finish());
    socket.on('error', () => this._finish());

    if (this.buffer.length) {
      queueMicrotask(() => this._parseFrames());
    }
  }

  sendText(text) {
    if (this.closed || this.socket.destroyed) return;
    try {
      this.socket.write(encodeFrame(0x1, Buffer.from(String(text), 'utf8')));
    } catch {
      this._finish();
    }
  }

  sendJSON(obj) {
    this.sendText(JSON.stringify(obj));
  }

  ping() {
    if (this.closed || this.socket.destroyed) return;
    try {
      this.socket.write(encodeFrame(0x9, Buffer.alloc(0)));
    } catch {
      this._finish();
    }
  }

  close(code = 1000, reason = '') {
    if (this.closed) return;
    this.closed = true;
    try {
      const reasonBuf = Buffer.from(reason, 'utf8').subarray(0, 123);
      const payload = Buffer.allocUnsafe(2 + reasonBuf.length);
      payload.writeUInt16BE(code, 0);
      reasonBuf.copy(payload, 2);
      if (!this.socket.destroyed) {
        this.socket.write(encodeFrame(0x8, payload));
        this.socket.end();
        const s = this.socket;
        setTimeout(() => { if (!s.destroyed) s.destroy(); }, 50).unref();
      }
    } catch {}
    this.emit('close', { clean: this.cleanClose });
  }

  _finish() {
    if (this.closed) return;
    this.closed = true;
    try {
      if (!this.socket.destroyed) this.socket.destroy();
    } catch {}
    this.emit('close', { clean: this.cleanClose });
  }

  _onData(chunk) {
    if (this.closed) return;
    this.alive = true;
    this.missedPings = 0;
    this.buffer = this.buffer.length ? Buffer.concat([this.buffer, chunk]) : chunk;
    if (this.buffer.length > MAX_PAYLOAD * 2) {
      this.close(1009, 'Message too big');
      return;
    }
    this._parseFrames();
  }

  _parseFrames() {
    while (!this.closed && this.buffer.length >= 2) {
      const b0 = this.buffer[0];
      const b1 = this.buffer[1];
      const fin = (b0 & 0x80) !== 0;
      const opcode = b0 & 0x0f;
      const masked = (b1 & 0x80) !== 0;
      let payloadLen = b1 & 0x7f;
      let offset = 2;

      if (!masked) {
        // RFC 6455: client frames must be masked
        this.close(1002, 'Unmasked frame');
        return;
      }

      if (payloadLen === 126) {
        if (this.buffer.length < offset + 2) return;
        payloadLen = this.buffer.readUInt16BE(offset);
        offset += 2;
      } else if (payloadLen === 127) {
        if (this.buffer.length < offset + 8) return;
        const big = this.buffer.readBigUInt64BE(offset);
        if (big > BigInt(MAX_PAYLOAD)) {
          this.close(1009, 'Message too big');
          return;
        }
        payloadLen = Number(big);
        offset += 8;
      }

      if (payloadLen > MAX_PAYLOAD) {
        this.close(1009, 'Message too big');
        return;
      }

      const frameTotal = offset + 4 + payloadLen;
      if (this.buffer.length < frameTotal) return;

      const maskKey = this.buffer.subarray(offset, offset + 4);
      const rawPayload = this.buffer.subarray(offset + 4, frameTotal);
      this.buffer = this.buffer.subarray(frameTotal);

      const unmasked = Buffer.allocUnsafe(payloadLen);
      for (let i = 0; i < payloadLen; i++) {
        unmasked[i] = rawPayload[i] ^ maskKey[i & 3];
      }

      if (opcode === 0x8) {
        // Close frame from peer: normal/going-away codes indicate intentional disconnect
        const code = unmasked.length >= 2 ? unmasked.readUInt16BE(0) : 1005;
        this.cleanClose = code === 1000 || code === 1001 || code === 1005;
        this.close(1000);
        return;
      } else if (opcode === 0x9) {
        // Ping -> reply Pong
        if (!this.socket.destroyed) {
          try { this.socket.write(encodeFrame(0xA, unmasked)); } catch {}
        }
        continue;
      } else if (opcode === 0xA) {
        // Pong
        this.alive = true;
        this.missedPings = 0;
        continue;
      }

      if (opcode === 0x1 || opcode === 0x2) {
        if (fin) {
          this.fragments = [];
          this.fragmentOpcode = 0;
          if (opcode === 0x1) this.emit('message', unmasked.toString('utf8'));
        } else {
          this.fragmentOpcode = opcode;
          this.fragments = [unmasked];
        }
      } else if (opcode === 0x0 && this.fragmentOpcode) {
        this.fragments.push(unmasked);
        const total = this.fragments.reduce((sum, b) => sum + b.length, 0);
        if (total > MAX_PAYLOAD) {
          this.close(1009, 'Message too big');
          return;
        }
        if (fin) {
          const full = Buffer.concat(this.fragments);
          const op = this.fragmentOpcode;
          this.fragments = [];
          this.fragmentOpcode = 0;
          if (op === 0x1) this.emit('message', full.toString('utf8'));
        }
      }
    }
  }
}

export function acceptWebSocket(req, socket, head) {
  const upgrade = (req.headers.upgrade || '').toLowerCase();
  const key = req.headers['sec-websocket-key'];
  if (upgrade !== 'websocket' || !key || typeof key !== 'string') {
    socket.write('HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n');
    socket.destroy();
    return null;
  }
  const accept = createHash('sha1').update(key.trim() + WS_GUID).digest('base64');
  socket.write(
    'HTTP/1.1 101 Switching Protocols\r\n' +
    'Upgrade: websocket\r\n' +
    'Connection: Upgrade\r\n' +
    `Sec-WebSocket-Accept: ${accept}\r\n\r\n`
  );
  return new WSConnection(socket, head);
}
