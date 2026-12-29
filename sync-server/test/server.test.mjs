import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import WebSocket from 'ws';
import { createSyncServer } from '../src/server.mjs';
import { emptyState, LIST, TASK, MEMO, ACADEMIC, encodeProductivity, durableRecords, wireRecords, decodeProductivity } from '../src/domain.mjs';
import { fieldMerge } from '../src/field-merge.mjs';
import { upsertLocalEntry } from '../src/state-ops.mjs';

function makeTempDir() {
  return mkdtempSync(join(tmpdir(), 'dp-sync-server-test-'));
}

async function req(baseUrl, path, { method = 'GET', body, cookie, csrf, bearer } = {}) {
  const headers = {};
  if (body !== undefined) headers['content-type'] = 'application/json';
  if (cookie) headers.cookie = cookie;
  if (csrf) headers['x-csrf-token'] = csrf;
  if (bearer) headers.authorization = `Bearer ${bearer}`;
  const res = await fetch(`${baseUrl}${path}`, {
    method,
    headers,
    body: body !== undefined ? JSON.stringify(body) : undefined,
  });
  const setCookie = res.headers.get('set-cookie');
  const text = await res.text();
  let json = null;
  try {
    json = JSON.parse(text);
  } catch {
    json = text;
  }
  return { status: res.status, json, setCookie };
}

test('fieldMerge: 不同字段并发修改无损合并，同字段冲突 LWW，备忘录正文冲突生成冲突副本', () => {
  const listId = '11111111-1111-4111-8111-111111111111';
  const taskId = '22222222-2222-4222-8222-222222222222';
  const memoId = '33333333-3333-4333-8333-333333333333';

  let base = emptyState();
  base = upsertLocalEntry(base, {
    id: 'course-1',
    title: '高等数学',
    day: 1,
    startMinute: 480,
    endMinute: 570,
    location: '教一 101',
  }).state;
  base.sharedRecords = durableRecords([
    encodeProductivity({ typeId: LIST, id: listId, name: '默认清单' }),
    encodeProductivity({ typeId: TASK, id: taskId, listId, position: 0, completed: false, text: '交实验报告' }),
    encodeProductivity({ typeId: MEMO, id: memoId, title: '复习笔记', body: '第一章重点' }),
  ]);

  // remote (设备A先提交)：改课程教室、勾选任务完成、改备忘录正文
  const remote = structuredClone(base);
  remote.entries[0].location = '教二 202';
  remote.sharedRecords = durableRecords([
    encodeProductivity({ typeId: LIST, id: listId, name: '默认清单' }),
    encodeProductivity({ typeId: TASK, id: taskId, listId, position: 0, completed: true, text: '交实验报告' }),
    encodeProductivity({ typeId: MEMO, id: memoId, title: '复习笔记', body: '第一章重点 + A端补充' }),
  ]);

  // local (设备B后提交，基于同一 base)：改课程名称、改任务标题、改备忘录正文
  const local = structuredClone(base);
  local.entries[0].title = '高等数学（上）';
  local.sharedRecords = durableRecords([
    encodeProductivity({ typeId: LIST, id: listId, name: '默认清单' }),
    encodeProductivity({ typeId: TASK, id: taskId, listId, position: 0, completed: false, text: '交实验报告（含附录）' }),
    encodeProductivity({ typeId: MEMO, id: memoId, title: '复习笔记', body: '第一章重点 + B端补充' }),
  ]);

  const { state: merged, notes } = fieldMerge(base, local, remote, Date.UTC(2026, 11, 29, 8, 30));

  // 1. 课程不同字段无损合并
  assert.equal(merged.entries.length, 1);
  assert.equal(merged.entries[0].title, '高等数学（上）');
  assert.equal(merged.entries[0].location, '教二 202');

  // 2. Todo 任务不同字段无损合并（完成状态 + 新正文都保留）
  const tasks = wireRecords(merged.sharedRecords)
    .filter((r) => r.typeId === TASK)
    .map(decodeProductivity);
  assert.equal(tasks.length, 1);
  assert.equal(tasks[0].completed, true);
  assert.equal(tasks[0].text, '交实验报告（含附录）');

  // 3. 备忘录同字段正文冲突 -> 自动保留原记录并生成冲突副本
  const memos = wireRecords(merged.sharedRecords)
    .filter((r) => r.typeId === MEMO)
    .map(decodeProductivity);
  assert.equal(memos.length, 2);
  const original = memos.find((m) => m.id === memoId);
  const copy = memos.find((m) => m.id !== memoId);
  assert.equal(original.body, '第一章重点 + A端补充');
  assert.equal(copy.body, '第一章重点 + B端补充');
  assert.match(copy.title, /冲突副本/);
  assert.ok(notes.some((n) => n.includes('冲突副本')));
});

test('fieldMerge: 并发删父课程与改作业 -> 自动解绑作业保留记录，通过 DPV3/4 领域校验', () => {
  const academicId = '44444444-4444-4444-8444-444444444444';
  let base = emptyState();
  base = upsertLocalEntry(base, {
    id: 'course-del',
    title: '线性代数',
    day: 2,
    startMinute: 600,
    endMinute: 690,
    location: '教三 301',
  }).state;
  base.sharedRecords = durableRecords([
    encodeProductivity({
      typeId: ACADEMIC,
      id: academicId,
      kind: 'HOMEWORK',
      completed: false,
      title: '矩阵作业',
      note: null,
      due: { date: '2026-12-30', time: null, offset: null },
      course: { sourceId: null, seriesId: 'course-del' },
    }),
  ]);

  // remote 删了课程
  const remote = structuredClone(base);
  remote.entries = [];

  // local 修改了作业标题
  const local = structuredClone(base);
  local.sharedRecords = durableRecords([
    encodeProductivity({
      typeId: ACADEMIC,
      id: academicId,
      kind: 'HOMEWORK',
      completed: false,
      title: '矩阵作业（更新）',
      note: null,
      due: { date: '2026-12-30', time: null, offset: null },
      course: { sourceId: null, seriesId: 'course-del' },
    }),
  ]);

  const { state: merged } = fieldMerge(base, local, remote);
  assert.equal(merged.entries.length, 0);
  const academics = wireRecords(merged.sharedRecords)
    .filter((r) => r.typeId === ACADEMIC)
    .map(decodeProductivity);
  assert.equal(academics.length, 1);
  assert.equal(academics[0].title, '矩阵作业（更新）');
  assert.equal(academics[0].course, null);
});

test('Sync Server API: 多用户隔离、配对码、并发同步、历史一键回退与 WebSocket 实时推送', async () => {
  const dir = makeTempDir();
  const app = await createSyncServer({
    dbPath: join(dir, 'test.sqlite'),
    webDir: join(dir, 'web'),
    publicUrl: 'http://100.93.75.119:8780',
  });
  const addr = await app.listen(0, '127.0.0.1');
  const baseUrl = `http://127.0.0.1:${addr.port}`;

  try {
    // 1. 首次引导初始化管理员
    const boot0 = await req(baseUrl, '/api/bootstrap');
    assert.equal(boot0.status, 200);
    assert.equal(boot0.json.needsSetup, true);

    const setup = await req(baseUrl, '/api/setup', {
      method: 'POST',
      body: { username: 'admin', password: 'password123', displayName: '管理员' },
    });
    assert.equal(setup.status, 201);
    const adminCookie = setup.setCookie.split(';')[0];
    const adminCsrf = setup.json.user.csrfToken;
    const adminSpaceId = setup.json.spaces[0].id;

    // 2. 管理员创建普通用户 bob（独立课表空间）
    const bobCreate = await req(baseUrl, '/api/admin/users', {
      method: 'POST',
      cookie: adminCookie,
      csrf: adminCsrf,
      body: { username: 'bob', password: 'bobpassword', displayName: 'Bob' },
    });
    assert.equal(bobCreate.status, 201);

    const bobLogin = await req(baseUrl, '/api/auth/login', {
      method: 'POST',
      body: { username: 'bob', password: 'bobpassword' },
    });
    assert.equal(bobLogin.status, 200);
    const bobCookie = bobLogin.setCookie.split(';')[0];

    // 越权隔离：bob 无法读取 admin 的空间
    const forbidden = await req(baseUrl, `/api/spaces/${adminSpaceId}/state`, { cookie: bobCookie });
    assert.equal(forbidden.status, 403);

    // 3. 配对码生成与两台设备兑换
    const pair1 = await req(baseUrl, `/api/spaces/${adminSpaceId}/pairing`, {
      method: 'POST',
      cookie: adminCookie,
      csrf: adminCsrf,
    });
    assert.equal(pair1.status, 201);
    assert.match(pair1.json.code, /^[A-Z0-9]{6}$/);

    const devA = await req(baseUrl, '/api/pair/exchange', {
      method: 'POST',
      body: { code: pair1.json.code, deviceName: 'X08E 宿舍屏', platform: 'x08e' },
    });
    assert.equal(devA.status, 200);
    const tokenA = devA.json.deviceToken;

    // 配对码一次性使用，重复兑换失败
    const reuse = await req(baseUrl, '/api/pair/exchange', {
      method: 'POST',
      body: { code: pair1.json.code, deviceName: 'Replay', platform: 'phone' },
    });
    assert.equal(reuse.status, 404);

    const pair2 = await req(baseUrl, `/api/spaces/${adminSpaceId}/pairing`, {
      method: 'POST',
      cookie: adminCookie,
      csrf: adminCsrf,
    });
    const devB = await req(baseUrl, '/api/pair/exchange', {
      method: 'POST',
      body: { code: pair2.json.code, deviceName: 'Android Phone', platform: 'phone' },
    });
    const tokenB = devB.json.deviceToken;

    // 4. WebSocket 实时监听
    const wsEvents = [];
    const ws = new WebSocket(`ws://127.0.0.1:${addr.port}/api/ws?spaceId=${adminSpaceId}&token=${encodeURIComponent(tokenB)}`);
    await new Promise((resolve, reject) => {
      ws.once('open', resolve);
      ws.once('error', reject);
    });
    ws.on('message', (data) => wsEvents.push(JSON.parse(String(data))));

    // 5. 设备 A 提交初始课程
    const initial = await req(baseUrl, `/api/spaces/${adminSpaceId}/state`, { bearer: tokenA });
    assert.equal(initial.json.revision, 1);

    const stateA = structuredClone(initial.json.state);
    stateA.entries.push({
      id: 'c1',
      title: '计算机网络',
      day: 3,
      startMinute: 480,
      endMinute: 570,
      location: '计科楼 301',
    });
    const syncA = await req(baseUrl, `/api/spaces/${adminSpaceId}/sync`, {
      method: 'POST',
      bearer: tokenA,
      body: { baseRevision: 1, clientMutationId: 'mut-a-1', state: stateA, summary: 'A 新增计网' },
    });
    assert.equal(syncA.status, 200);
    assert.equal(syncA.json.revision, 2);

    // 幂等重放不会递增 revision
    const syncAReplay = await req(baseUrl, `/api/spaces/${adminSpaceId}/sync`, {
      method: 'POST',
      bearer: tokenA,
      body: { baseRevision: 1, clientMutationId: 'mut-a-1', state: stateA, summary: 'A 新增计网' },
    });
    assert.equal(syncAReplay.json.idempotent, true);
    assert.equal(syncAReplay.json.revision, 2);

    // 6. 设备 B 基于旧版本 revision=1 离线新增另一门课 -> 服务端自动合并，无冲突弹窗
    const stateB = structuredClone(initial.json.state);
    stateB.entries.push({
      id: 'c2',
      title: '操作系统',
      day: 4,
      startMinute: 600,
      endMinute: 690,
      location: '计科楼 402',
    });
    const syncB = await req(baseUrl, `/api/spaces/${adminSpaceId}/sync`, {
      method: 'POST',
      bearer: tokenB,
      body: { baseRevision: 1, clientMutationId: 'mut-b-1', state: stateB, summary: 'B 新增 OS' },
    });
    assert.equal(syncB.status, 200);
    assert.equal(syncB.json.revision, 3);
    assert.equal(syncB.json.merged, true);
    assert.equal(syncB.json.state.entries.length, 2);

    // 等待 WS 收到 revision=3 推送
    await new Promise((r) => setTimeout(r, 80));
    assert.ok(wsEvents.some((e) => e.type === 'revision_updated' && e.revision === 3));

    // 7. 一键回退到 revision=2
    const revert = await req(baseUrl, `/api/spaces/${adminSpaceId}/revert`, {
      method: 'POST',
      cookie: adminCookie,
      csrf: adminCsrf,
      body: { revision: 2 },
    });
    assert.equal(revert.status, 200);
    assert.equal(revert.json.revision, 4);
    assert.equal(revert.json.state.entries.length, 1);
    assert.equal(revert.json.state.entries[0].id, 'c1');

    ws.close();
  } finally {
    await app.close();
    rmSync(dir, { recursive: true, force: true });
  }
});
