import test from 'node:test';
import assert from 'node:assert/strict';
import { Readable } from 'node:stream';
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { createApp, PREFIX } from '../src/server.mjs';

function makeTempDir(prefix = 'dp-fnos-sync-server-') {
  return mkdtempSync(join(tmpdir(), prefix));
}

function callApp(server, method, path, { body, csrf, admin = true } = {}) {
  return new Promise((resolve) => {
    const payload = body !== undefined ? Buffer.from(JSON.stringify(body), 'utf8') : null;
    const req = Readable.from(payload ? [payload] : []);
    req.socket = { remoteAddress: null };
    req.method = method;
    req.url = PREFIX + path;
    const headers = {};
    const rawHeaders = [];
    if (admin) {
      headers['x-trim-userid'] = '1000';
      headers['x-trim-isadmin'] = 'true';
      rawHeaders.push('x-trim-userid', '1000', 'x-trim-isadmin', 'true');
    }
    headers.host = 'fnos.local';
    rawHeaders.push('host', 'fnos.local');
    if (csrf) {
      headers['x-dormpanel-csrf'] = csrf;
      headers.origin = 'http://fnos.local';
      rawHeaders.push('x-dormpanel-csrf', csrf, 'origin', 'http://fnos.local');
    }
    if (payload) {
      headers['content-type'] = 'application/json';
      headers['content-length'] = String(payload.length);
      rawHeaders.push('content-type', 'application/json', 'content-length', String(payload.length));
    }
    req.headers = headers;
    req.rawHeaders = rawHeaders;

    const chunks = [];
    let statusCode = 200;
    const res = {
      writeHead(code) {
        statusCode = code;
      },
      end(chunk) {
        if (chunk) chunks.push(Buffer.isBuffer(chunk) ? chunk : Buffer.from(String(chunk)));
        const text = Buffer.concat(chunks).toString('utf8');
        let json = null;
        try {
          json = JSON.parse(text);
        } catch {
          json = text;
        }
        resolve({ status: statusCode, json, text });
      },
    };

    server.emit('request', req, res);
  });
}

test('FPK 协同服务器模式：内置服务端开关启停 + FPK 作为客户端配对双向同步与安全边界', async () => {
  const dir = makeTempDir();
  const app = await createApp({
    dataDir: join(dir, 'var'),
    configPath: join(dir, 'etc', 'webdav.json'),
  });
  try {
    // 1. 获取 CSRF token 与初始状态（内置服务端默认关闭）
    const initSchedule = await callApp(app.server, 'GET', '/api/schedule?origin=http://fnos.local');
    assert.equal(initSchedule.status, 200);
    const csrf = initSchedule.json.csrf;
    assert.ok(csrf);

    const status0 = await callApp(app.server, 'GET', '/api/sync-server/status');
    assert.equal(status0.status, 200);
    assert.equal(status0.json.host.enabled, false);
    assert.equal(status0.json.host.running, false);
    assert.equal(status0.json.client.connected, false);

    // 2. 权限边界：非管理员或缺少 CSRF 必须被拒绝 403
    const unauth = await callApp(app.server, 'GET', '/api/sync-server/status', { admin: false });
    assert.equal(unauth.status, 403);
    const noCsrf = await callApp(app.server, 'POST', '/api/sync-server/host/config', {
      body: { enabled: true, port: 18781 },
    });
    assert.equal(noCsrf.status, 403);

    // 3. 在 FPK 本地工作区先新增一门课程，验证首次连接能无损上传合并
    const wsId = initSchedule.json.workspaceId;
    await app.db.tx((frame) => {
      frame.local.entries.push({
        id: 'fnos-c1',
        title: '嵌入式系统',
        day: 1,
        startMinute: 480,
        endMinute: 570,
        location: '信工楼 201',
      });
    });

    // 4. 开启 FPK 内置协同服务器（随机高端口）
    const port = 18800 + Math.floor(Math.random() * 1000);
    const serverUrl = `http://127.0.0.1:${port}`;
    const enabled = await callApp(app.server, 'POST', '/api/sync-server/host/config', {
      csrf,
      body: { enabled: true, host: '127.0.0.1', port, publicUrl: serverUrl, secureCookie: false },
    });
    assert.equal(enabled.status, 200, JSON.stringify(enabled.json));
    assert.equal(enabled.json.host.running, true);
    assert.equal(enabled.json.host.needsSetup, true);

    // 验证外部 HTTP 健康检查可用
    const healthRes = await fetch(`${serverUrl}/api/health`);
    assert.equal(healthRes.status, 200);

    // 5. 初始化内置协同服务器管理员并生成 6 位配对码
    const setupRes = await callApp(app.server, 'POST', '/api/sync-server/host/setup', {
      csrf,
      body: { username: 'nasadmin', password: 'password123', displayName: 'NAS Admin' },
    });
    assert.equal(setupRes.status, 200);
    const spaceId = setupRes.json.space.id;

    const pairRes = await callApp(app.server, 'POST', '/api/sync-server/host/pairing', {
      csrf,
      body: { spaceId },
    });
    assert.equal(pairRes.status, 200);
    assert.match(pairRes.json.pairing.code, /^[A-Z0-9]{6}$/);

    // 6. FPK 作为客户端使用配对码连接并上传合并本机课程
    const connected = await callApp(app.server, 'POST', '/api/sync-server/client/pair', {
      csrf,
      body: { serverUrl, code: pairRes.json.pairing.code, uploadLocalFirst: true },
    });
    assert.equal(connected.status, 200);
    assert.equal(connected.json.status.connected, true);
    assert.equal(connected.json.revision, 2);

    // 验证内置服务端空间已收到 FPK 上传的课程
    const hostSpace = app.syncServerHost.instance.db.getSpace(spaceId);
    assert.equal(hostSpace.state.entries.length, 1);
    assert.equal(hostSpace.state.entries[0].title, '嵌入式系统');

    // 7. 模拟另一端设备往服务端新增一门课，通过 FPK /api/sync 拉取合并
    const pair2 = await callApp(app.server, 'POST', '/api/sync-server/host/pairing', {
      csrf,
      body: { spaceId },
    });
    const ex2 = await fetch(`${serverUrl}/api/pair/exchange`, {
      method: 'POST',
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify({ code: pair2.json.pairing.code, deviceName: 'X08E', platform: 'x08e' }),
    }).then((r) => r.json());
    const state2 = await fetch(`${serverUrl}/api/spaces/${spaceId}/state`, {
      headers: { authorization: `Bearer ${ex2.deviceToken}` },
    }).then((r) => r.json());
    state2.state.entries.push({
      id: 'x08e-c2',
      title: '计算机组成原理',
      day: 3,
      startMinute: 600,
      endMinute: 690,
      location: '教二 105',
    });
    const push2 = await fetch(`${serverUrl}/api/spaces/${spaceId}/sync`, {
      method: 'POST',
      headers: { 'content-type': 'application/json', authorization: `Bearer ${ex2.deviceToken}` },
      body: JSON.stringify({ baseRevision: 2, clientMutationId: 'm-x08e-1', summary: 'X08E 新增', state: state2.state }),
    });
    assert.equal(push2.status, 200);

    // 调用 FPK 标准 /api/sync，验证自动走协同服务器通道并同步到两门课
    const fnosSync = await callApp(app.server, 'POST', '/api/sync', {
      csrf,
      body: { workspaceId: wsId, catalogVersion: initSchedule.json.catalogVersion, version: app.db.frame.revision },
    });
    assert.equal(fnosSync.status, 200, JSON.stringify(fnosSync.json));
    assert.equal(fnosSync.json.mode, 'sync-server');
    assert.equal(fnosSync.json.revision, 3);
    assert.equal(app.db.snapshot().local.entries.length, 2);

    // 8. 断开客户端连接（保留本地数据）并关闭内置协同服务器开关
    const disc = await callApp(app.server, 'POST', '/api/sync-server/client/disconnect', { csrf, body: {} });
    assert.equal(disc.status, 200);
    assert.equal(disc.json.status.connected, false);
    assert.equal(app.db.snapshot().local.entries.length, 2);

    const disabled = await callApp(app.server, 'POST', '/api/sync-server/host/config', {
      csrf,
      body: { enabled: false },
    });
    assert.equal(disabled.status, 200);
    assert.equal(disabled.json.host.running, false);
  } finally {
    await new Promise((resolve) => app.server.close(resolve));
    await app.syncServerHost.close();
    rmSync(dir, { recursive: true, force: true });
  }
});

test('FPK 协同服务器安全边界与自动推送：拒绝内部 Agent 通道改绑 + 本地编辑自动防抖推送 + 上传期并发重放', async () => {
  const dir = makeTempDir('dp-fnos-sync-auto-');
  const app = await createApp({
    dataDir: join(dir, 'var'),
    configPath: join(dir, 'etc', 'webdav.json'),
  });
  try {
    const initSchedule = await callApp(app.server, 'GET', '/api/schedule?origin=http://fnos.local');
    const csrf = initSchedule.json.csrf;
    const wsId = initSchedule.json.workspaceId;

    // 1. 内部 Agent/CLI 通道严禁绕过管理员审批调用 client/pair, client/login, client/disconnect 与 host/config
    for (const blockedPath of [
      '/api/sync-server/client/pair',
      '/api/sync-server/client/login',
      '/api/sync-server/client/disconnect',
      '/api/sync-server/host/config',
    ]) {
      const res = await app.agents.dispatch('POST', blockedPath, {
        serverUrl: 'http://127.0.0.1:9999',
        code: 'ABC234',
      });
      assert.ok([400, 403].includes(res.status), `${blockedPath} should reject internal channel, got ${res.status}`);
    }

    // 2. 启动内置协同服务器并用账号密码登录连接（创建新空间不产生多余空合并）
    const port = 19800 + Math.floor(Math.random() * 1000);
    const serverUrl = `http://127.0.0.1:${port}`;
    await callApp(app.server, 'POST', '/api/sync-server/host/config', {
      csrf,
      body: { enabled: true, host: '127.0.0.1', port, publicUrl: serverUrl, secureCookie: false },
    });
    const setupRes = await callApp(app.server, 'POST', '/api/sync-server/host/setup', {
      csrf,
      body: { username: 'nasuser', password: 'password123', displayName: 'NAS User' },
    });
    assert.equal(setupRes.status, 200);

    const loginConn = await callApp(app.server, 'POST', '/api/sync-server/client/login', {
      csrf,
      body: {
        serverUrl,
        username: 'nasuser',
        password: 'password123',
        createSpaceName: '自动推送空间',
      },
    });
    assert.equal(loginConn.status, 200, JSON.stringify(loginConn.json));
    assert.equal(loginConn.json.revision, 1);
    const spaceId = loginConn.json.status.spaceId;

    // 3. 在 FPK 通过标准 /api/edit 新增课程，验证无需手动同步，自动防抖推送至协同服务器
    const editRes = await callApp(app.server, 'POST', '/api/edit', {
      csrf,
      body: {
        workspaceId: wsId,
        version: app.db.frame.revision,
        operation: {
          kind: 'entry',
          action: 'upsert',
          value: {
            id: 'auto-c1',
            title: '自动推送测试课',
            day: 2,
            startMinute: 540,
            endMinute: 630,
            location: '主楼 108',
          },
        },
      },
    });
    assert.equal(editRes.status, 200, JSON.stringify(editRes.json));

    // 等待防抖自动同步落地到服务端（最多等 3s）
    let syncedOnServer = false;
    for (let i = 0; i < 30; i++) {
      const sp = app.syncServerHost.instance.db.getSpace(spaceId);
      if (sp.currentRevision >= 2 && sp.state.entries.some((e) => e.id === 'auto-c1')) {
        syncedOnServer = true;
        break;
      }
      await new Promise((r) => setTimeout(r, 100));
    }
    assert.equal(syncedOnServer, true, 'FPK 本地编辑后应自动防抖推送至协同服务器');

    // 4. 模拟上传期间的并发本地编辑：远端先有新课 remote-c2，同时本地在 sync 飞行期间又新增 local-c3
    const pair2 = await callApp(app.server, 'POST', '/api/sync-server/host/pairing', {
      csrf,
      body: { spaceId },
    });
    const ex2 = await fetch(`${serverUrl}/api/pair/exchange`, {
      method: 'POST',
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify({ code: pair2.json.pairing.code, deviceName: 'Phone', platform: 'phone' }),
    }).then((r) => r.json());
    const spBefore = app.syncServerHost.instance.db.getSpace(spaceId);
    const remoteState = structuredClone(spBefore.state);
    remoteState.entries.push({
      id: 'remote-c2',
      title: '手机端新增课',
      day: 4,
      startMinute: 600,
      endMinute: 690,
      location: '教三 302',
    });
    await fetch(`${serverUrl}/api/spaces/${spaceId}/sync`, {
      method: 'POST',
      headers: { 'content-type': 'application/json', authorization: `Bearer ${ex2.deviceToken}` },
      body: JSON.stringify({
        baseRevision: spBefore.currentRevision,
        clientMutationId: 'mut-phone-c2',
        summary: 'Phone 新增',
        state: JSON.parse(JSON.stringify(remoteState, (_k, v) => (typeof v === 'bigint' ? v.toString() : v))),
      }),
    });

    // 先在本地加一门课触发上传，在 syncWorkspace 发出瞬间再并发修改本地加第二门课
    await app.db.tx((f) => {
      f.local.entries.push({
        id: 'local-c3',
        title: '本地并发课A',
        day: 5,
        startMinute: 480,
        endMinute: 570,
        location: '教一 101',
      });
    });
    const syncPromise = app.syncServerClient.syncWorkspace(wsId, '并发测试');
    // 在同步在途时立即再写入一门本地新课
    await app.db.tx((f) => {
      f.local.entries.push({
        id: 'local-c4',
        title: '上传期间本地新课B',
        day: 5,
        startMinute: 600,
        endMinute: 690,
        location: '教一 102',
      });
    });
    await syncPromise;

    // 等待自动续传完成，验证服务端与本地均同时保留 auto-c1、remote-c2、local-c3、local-c4 四门课（零丢失）
    let allFourPresent = false;
    for (let i = 0; i < 30; i++) {
      const sp = app.syncServerHost.instance.db.getSpace(spaceId);
      const ids = new Set(sp.state.entries.map((e) => e.id));
      if (ids.has('auto-c1') && ids.has('remote-c2') && ids.has('local-c3') && ids.has('local-c4')) {
        allFourPresent = true;
        break;
      }
      await new Promise((r) => setTimeout(r, 100));
    }
    assert.equal(allFourPresent, true, '上传期间并发本地编辑与远端修改应通过三方重放全部保留');
  } finally {
    await new Promise((resolve) => app.server.close(resolve));
    await app.syncServerHost.close();
    rmSync(dir, { recursive: true, force: true });
  }
});
