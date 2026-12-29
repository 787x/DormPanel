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
