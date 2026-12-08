import test from 'node:test';
import assert from 'node:assert/strict';
import { createApp } from '../server.mjs';

function waitForMessage(ws, predicate, timeoutMs = 3000) {
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error('Timed out waiting for WS message')), timeoutMs);
    const handler = ev => {
      const msg = JSON.parse(ev.data);
      if (predicate(msg)) {
        clearTimeout(timer);
        ws.removeEventListener('message', handler);
        resolve(msg);
      }
    };
    ws.addEventListener('message', handler);
  });
}

test('WebSocket signaling pushes RTC state and instant host status, and cleans up viewer on disconnect', async () => {
  const adminKey = 'a'.repeat(32);
  const app = createApp({ adminKey, publicURL: 'https://example.test' });
  await new Promise(resolve => app.listen(0, '127.0.0.1', resolve));
  const { port } = app.address();
  const base = `http://127.0.0.1:${port}`;
  const wsBase = `ws://127.0.0.1:${port}`;

  try {
    // 1. Create room
    const createRes = await fetch(`${base}/api/rooms`, {
      method: 'POST',
      headers: { Authorization: `Bearer ${adminKey}`, 'Content-Type': 'application/json' },
      body: JSON.stringify({ password: '' })
    });
    assert.equal(createRes.status, 201);
    const room = await createRes.json();

    // 2. Grant viewer access
    const accessRes = await fetch(`${base}/api/rooms/${room.id}/access`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ password: '' })
    });
    assert.equal(accessRes.status, 200);
    const { token: viewerToken } = await accessRes.json();

    // 3. Connect Host status WS
    const statusWS = new WebSocket(`${wsBase}/ws/rooms/${room.id}?role=status&token=${encodeURIComponent(room.publishToken)}`);
    const initialStatus = await waitForMessage(statusWS, m => m.type === 'status');
    assert.equal(initialStatus.data.viewers, 0);

    // 4. Connect Publisher slot 0 WS
    const pubWS = new WebSocket(`${wsBase}/ws/rooms/${room.id}?role=rtc&slot=0&token=${encodeURIComponent(room.publishToken)}`);
    const initialPubState = await waitForMessage(pubWS, m => m.type === 'state');
    assert.equal(initialPubState.data.viewer, false);

    // 5. Connect Viewer WS and send join
    const viewWS = new WebSocket(`${wsBase}/ws/rooms/${room.id}?role=rtc&token=${encodeURIComponent(viewerToken)}`);
    await new Promise(resolve => viewWS.addEventListener('open', resolve, { once: true }));

    const pubNotifiedJoin = waitForMessage(pubWS, m => m.type === 'state' && m.data.viewer === true);
    const hostNotifiedJoin = waitForMessage(statusWS, m => m.type === 'status' && m.data.viewers === 1);

    viewWS.send(JSON.stringify({ op: 'join', name: 'Astrix' }));
    const [pubJoinMsg, hostJoinMsg] = await Promise.all([pubNotifiedJoin, hostNotifiedJoin]);
    assert.equal(pubJoinMsg.data.viewer, true);
    assert.equal(hostJoinMsg.data.viewerList[0].name, 'Astrix');

    // 6. Publisher sends offer -> Viewer receives instantaneously
    const viewerGotOffer = waitForMessage(viewWS, m => m.type === 'state' && m.data.offer === 'v=0\r\noffer');
    pubWS.send(JSON.stringify({ op: 'offer', epoch: pubJoinMsg.data.epoch, sdp: 'v=0\r\noffer' }));
    const offerMsg = await viewerGotOffer;
    assert.equal(offerMsg.data.offer, 'v=0\r\noffer');

    // 7. Viewer disconnects -> Host & Publisher notified immediately (0 ghost viewer)
    const hostNotifiedLeave = waitForMessage(statusWS, m => m.type === 'status' && m.data.viewers === 0);
    const pubNotifiedLeave = waitForMessage(pubWS, m => m.type === 'state' && m.data.viewer === false);
    viewWS.close();
    const [hostLeaveMsg, pubLeaveMsg] = await Promise.all([hostNotifiedLeave, pubNotifiedLeave]);
    assert.equal(hostLeaveMsg.data.viewers, 0);
    assert.equal(pubLeaveMsg.data.viewer, false);

    // 8. Delete room -> remaining WS notified 'closed'
    const pubClosed = waitForMessage(pubWS, m => m.type === 'closed');
    const delRes = await fetch(`${base}/api/rooms/${room.id}`, {
      method: 'DELETE',
      headers: { Authorization: `Bearer ${room.publishToken}` }
    });
    assert.equal(delRes.status, 204);
    await pubClosed;

    statusWS.close();
    pubWS.close();
  } finally {
    await new Promise(resolve => app.close(resolve));
  }
});
