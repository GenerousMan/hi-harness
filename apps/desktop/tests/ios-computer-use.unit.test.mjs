import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { EventEmitter } from 'node:events';
import { test } from 'node:test';
import { rootCertificates } from 'node:tls';
import { openDeviceSocket, serveDevice } from '../dev/ios-computer-use.mjs';
import { decodeApps, simulatorActions, verifyListeners } from '../dev/ios-simulator.mjs';

const appId = 'org.example.app';
const apps = [{ appId, name: 'Example' }];
const target = { appId, windowId: 51 };
const screen = { screenSize: { width: 410, height: 900 } };
const active = { bundleId: appId, pid: target.windowId };

test('iOS exposes allowed apps and only accepts logical input on the focused process', async () => {
  const writes = [];
  let size = screen;
  const execute = simulatorActions(
    async () => apps,
    async (path, body) => {
      if (path === '/wda/screen') return size;
      if (path.startsWith('/source?'))
        return { type: 'Button', rect: { x: 1, y: 1, width: 3, height: 3 } };
      if (path === '/screenshot') return '/9j/2Q==';
      if (path === '/wda/activeAppInfo') return active;
      writes.push([path, body]);
    },
  );
  assert.deepEqual(await execute({ type: 'status' }), { ok: true, platform: 'ios' });
  assert.deepEqual(await execute({ type: 'apps' }), { ok: true, apps });
  assert.deepEqual((await execute({ type: 'windows', appId })).windows, [
    { windowId: target.windowId, ...screen.screenSize },
  ]);
  for (const action of [
    { type: 'open', appId: 'blocked' },
    { type: 'open', appId, arguments: ['--untrusted'] },
    { type: 'click', ...target, x: 9, y: 2 },
    { type: 'click', ...target, x: 410, y: 2 },
    { type: 'type', ...target, windowId: 99, text: 'sample' },
    { type: 'key', ...target, key: 'l', modifiers: ['cmd'] },
  ])
    assert.equal((await execute(action)).ok, false);
  assert.deepEqual(writes, []);
  await execute({ type: 'open', appId });
  const observation = await execute({ type: 'observe', ...target });
  assert.deepEqual({ width: observation.width, height: observation.height }, screen.screenSize);
  assert.equal(
    (await execute({ type: 'click', ...target, x: 410, y: 2 })).error,
    'point_out_of_bounds',
  );
  assert.equal((await execute({ type: 'type', ...target, text: 'x\n' })).error, 'invalid_text');
  const point = { ...target, x: 24, y: 75 };
  const path = { ...target, fromX: 24, fromY: 75, toX: 180, toY: 45 };
  for (const action of [
    { type: 'swipe', ...path, toY: 900 },
    { type: 'drag', ...path, fromX: 410 },
    { type: 'drag', ...path, toX: 24, toY: 75 },
    { type: 'long_press', ...point, durationMs: 499 },
  ])
    assert.equal((await execute(action)).ok, false);
  await execute({ type: 'click', ...target, x: 120, y: 150 });
  await execute({ type: 'type', ...target, text: '示例' });
  await execute({ type: 'key', ...target, key: 'Enter' });
  await execute({ type: 'double_click', ...point });
  await execute({ type: 'long_press', ...point });
  await execute({ type: 'swipe', ...path });
  await execute({ type: 'drag', ...path, durationMs: 950 });
  size = { screenSize: { width: 900, height: 410 } };
  const key = { type: 'key', ...target, key: 'enter' };
  assert.equal((await execute(key)).error, 'observe_again');
  await execute({ type: 'observe', ...target });
  assert.equal((await execute({ type: 'release' })).ok, true);
  assert.equal((await execute(key)).error, 'observe_again');
  const touches = (actions) => [
    '/actions',
    { actions: [{ type: 'pointer', id: 'finger', parameters: { pointerType: 'touch' }, actions }] },
  ];
  const down = [
    { type: 'pointerMove', x: 24, y: 75, duration: 0 },
    { type: 'pointerDown', button: 0 },
  ];
  const up = { type: 'pointerUp', button: 0 };
  assert.deepEqual(writes, [
    ['/wda/apps/launch', { bundleId: appId }],
    ['/wda/tap', { x: 120, y: 150 }],
    ['/wda/keys', { value: ['示例'] }],
    ['/wda/keys', { value: ['\n'] }],
    ['/wda/doubleTap', { x: 24, y: 75 }],
    ['/wda/touchAndHold', { x: 24, y: 75, duration: 0.8 }],
    touches([...down, { type: 'pointerMove', x: 180, y: 45, duration: 300 }, up]),
    touches([
      ...down,
      { type: 'pointerMove', x: 24, y: 75, duration: 600 },
      { type: 'pointerMove', x: 180, y: 45, duration: 950 },
      up,
    ]),
  ]);
});

test('iOS discards captures on focus loss and bounds visible accessibility text', async () => {
  let screenshot = '/9j/2Q==';
  let loseFocus = false;
  let focused = true;
  const execute = simulatorActions(
    async () => apps,
    async (path) => {
      if (path === '/wda/screen') return screen;
      if (path === '/wda/activeAppInfo') return focused ? active : { ...active, pid: 88 };
      if (path.startsWith('/source?')) {
        const query = new URL(path, 'http://localhost').searchParams;
        assert.equal(query.get('format'), 'json');
        assert.ok(query.get('excluded_attributes').split(',').includes('visible'));
        const rect = { x: 20, y: 40, width: 100, height: 10 };
        return {
          children: [
            { type: 'StaticText', rect, isVisible: '0', label: 'hidden' },
            { type: 'Button', rect: { ...rect, y: 950 }, label: 'offscreen' },
            { type: 'StaticText', rect, label: 'visible' + 'x'.repeat(33000) },
          ],
        };
      }
      assert.equal(path, '/screenshot');
      focused = !loseFocus;
      return screenshot;
    },
  );
  const action = { type: 'observe', ...target };
  const result = await execute(action);
  assert.equal(result.tree.length, 32000);
  assert.match(result.tree, /StaticText \[20,40,100,10\] visible/);
  assert.doesNotMatch(result.tree, /hidden|offscreen/);
  assert.equal(result.image.mimeType, 'image/jpeg');
  screenshot = 'iVBORw0KGgo=';
  assert.equal((await execute(action)).image.mimeType, 'image/png');
  screenshot = 'dGVzdA==';
  assert.equal((await execute(action)).error, 'window_capture_unavailable');
  loseFocus = true;
  assert.deepEqual(await execute(action), { ok: false, error: 'window_not_focused' });
});

const config = {
  token: 'test-token',
  agentId: 'agent',
  platform: 'ios',
  deviceId: 'example',
  apps,
  certPem: rootCertificates[0],
  url: 'https://127.0.0.1:9000',
  tlsFingerprintSha256: 'a'.repeat(43),
  pinnedFingerprint: 'a'.repeat(43),
};

test('iOS permits remote HTTPS origins and rejects wrong pins before connecting', () => {
  assert.throws(() => openDeviceSocket(config), /pairing_pin_mismatch/);
  assert.throws(
    () => openDeviceSocket({ ...config, url: 'https://remote.example.org:4321' }),
    /pairing_pin_mismatch/,
  );
  for (const url of [
    'http://127.0.0.1:9000',
    'https://127.0.0.1:90@example.com',
    'https://example.org/other',
    'https://example.org?query',
  ]) {
    assert.throws(() => openDeviceSocket({ ...config, url }), { name: 'ZodError' });
  }
});

test('concurrent and replayed frames retire the socket, cancellation releases only pending work', async () => {
  for (const scenario of ['cancel', 'concurrent', 'replay', 'disconnect']) {
    const controller = new AbortController();
    const socket = new EventEmitter();
    const sent = [];
    let requestSignal;
    const work = Promise.withResolvers();
    let calls = 0;
    socket.readyState = 1;
    socket.terminate = () => socket.emit('close');
    socket.send = (raw) => sent.push(JSON.parse(raw));
    const executor = {
      execute(action, signal) {
        if (action.type === 'release') return { ok: true };
        requestSignal = signal;
        calls++;
        return work.promise;
      },
    };
    const done = serveDevice(socket, config, executor, controller, () => {});
    const receive = (frame) => socket.emit('message', JSON.stringify(frame), false);
    socket.emit('open');
    const { token, agentId } = config;
    assert.deepEqual(sent, [
      {
        type: 'auth',
        version: 1,
        token,
        agentId,
        platform: 'ios',
        adapter: 'hi-cua',
        name: 'iOS Simulator',
      },
    ]);
    receive({ type: 'ready', version: 1 });
    const frame = { version: 1, id: randomUUID(), action: { type: 'open', appId } };
    receive(frame);
    if (scenario === 'cancel') receive({ version: 1, cancel: frame.id });
    if (scenario === 'concurrent') receive({ ...frame, id: randomUUID() });
    if (scenario === 'disconnect') socket.emit('close');
    work.resolve({ ok: true });
    await work.promise;
    if (scenario === 'cancel') {
      assert.equal(requestSignal.aborted, true);
      assert.equal(controller.signal.aborted, false);
      const releaseId = randomUUID();
      receive({ version: 1, id: releaseId, action: { type: 'release' } });
      await Promise.resolve();
      assert.deepEqual(sent[1], { version: 1, id: releaseId, result: { ok: true } });
      socket.emit('close');
    }
    if (scenario === 'replay') receive(frame);
    if (scenario === 'replay' || scenario === 'concurrent') {
      await assert.rejects(done, /request_sequence_error/);
    } else await done;
    assert.equal(controller.signal.aborted, true);
    assert.equal(calls, 1);
    assert.equal(sent.length, ['replay', 'cancel'].includes(scenario) ? 2 : 1);
  }
});

test('macOS lsof descriptor records preserve the exact pair of local WDA listeners', () => {
  const config = { pid: 78, port: 4501, mjpegPort: 4502 };
  const output = 'p78\nf7\nn127.0.0.1:4501\nf8\nn127.0.0.1:4502\n';
  verifyListeners(output, config);
  assert.throws(() => verifyListeners(output + 'f9\nn*:4503\n', config));
  assert.throws(() => verifyListeners(output.replace('127.0.0.1', '*'), config));
});

test('iOS waits for a foreground handover without repeating launch', async () => {
  let launches = 0;
  let checks = 0;
  const execute = simulatorActions(
    async () => apps,
    async (path) => {
      if (path === '/wda/apps/launch') return ++launches;
      assert.equal(path, '/wda/activeAppInfo');
      return checks++ ? active : { bundleId: 'org.example.previous', pid: 42 };
    },
  );
  assert.deepEqual(await execute({ type: 'open', appId }), { ok: true });
  assert.equal(launches, 1);
});

test(
  'simulator app discovery preserves public identifiers without exposing container paths',
  {
    skip: process.platform !== 'darwin',
  },
  async () => {
    const plist = `{
    "org.example.app" = { CFBundleIdentifier = "org.example.app"; CFBundleDisplayName = "Example"; Path = "/private"; };
    "org.hidden.app" = { CFBundleIdentifier = "org.hidden.app"; SBAppTags = (hidden); };
  }`;
    assert.deepEqual(await decodeApps(plist), apps);
  },
);
