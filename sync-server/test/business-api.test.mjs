import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import WebSocket from 'ws';
import { createSyncServer } from '../src/server.mjs';
import { emptyState, LIST, TASK, encodeProductivity, durableRecords, wireRecords, decodeProductivity } from '../src/domain.mjs';
import { fieldMerge } from '../src/field-merge.mjs';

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
  let ws = null;
  try {
    json = JSON.parse(text);
  } catch {
    json = text;
  }
  return { status: res.status, json, text, setCookie };
}

test('fieldMerge: 并发删除 Todo 清单与修改子任务 -> 自动保留清单，零孤儿且通过 DPV3/4 校验', () => {
  const listId = '11111111-1111-4111-8111-111111111112';
  const taskId = '22222222-2222-4222-8222-222222222223';

  const base = emptyState();
  base.sharedRecords = durableRecords([
    encodeProductivity({ typeId: LIST, id: listId, name: '宿舍杂务' }),
    encodeProductivity({ typeId: TASK, id: taskId, listId, position: 0, completed: false, text: '买洗衣液' }),
  ]);

  // remote 删除了整张清单和任务
  const remote = emptyState();
  remote.sharedRecords = [];

  // local 修改了任务内容
  const local = emptyState();
  local.sharedRecords = durableRecords([
    encodeProductivity({ typeId: LIST, id: listId, name: '宿舍杂务' }),
    encodeProductivity({ typeId: TASK, id: taskId, listId, position: 0, completed: false, text: '买洗衣液（大瓶）' }),
  ]);

  const { state: merged, notes } = fieldMerge(base, local, remote);
  const lists = wireRecords(merged.sharedRecords).filter((r) => r.typeId === LIST).map(decodeProductivity);
  const tasks = wireRecords(merged.sharedRecords).filter((r) => r.typeId === TASK).map(decodeProductivity);
  assert.equal(lists.length, 1);
  assert.equal(lists[0].id, listId);
  assert.equal(tasks.length, 1);
  assert.equal(tasks[0].text, '买洗衣液（大瓶）');
  assert.ok(notes.some((n) => n.includes('保留该清单') || n.includes('按最新提交')));
});

test('Business API 全链路: 单字母用户名、课程覆盖、改色、调休、学期、ICS 导入导出、效率 CRUD、设备吊销踢断 WS', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'dp-sync-biz-'));
  const app = await createSyncServer({
    dbPath: join(dir, 'biz.sqlite'),
    webDir: join(dir, 'web'),
  });
  const addr = await app.listen(0, '127.0.0.1');
  const baseUrl = `http://127.0.0.1:${addr.port}`;

  let ws = null;
  try {
    // 1. 单字母管理员用户名初始化
    const setup = await req(baseUrl, '/api/setup', {
      method: 'POST',
      body: { username: 'w', password: 'password123', displayName: 'W' },
    });
    assert.equal(setup.status, 201);
    assert.equal(setup.json.user.username, 'w');
    const cookie = setup.setCookie.split(';')[0];
    const csrf = setup.json.user.csrfToken;
    const spaceId = setup.json.spaces[0].id;

    // 2. 新增本地课程 + 单周覆盖 + 课程改色
    const created = await req(baseUrl, `/api/spaces/${spaceId}/entries`, {
      method: 'POST',
      cookie,
      csrf,
      body: { title: '数据结构', day: 1, startMinute: 480, endMinute: 570, location: '教一 102' },
    });
    assert.equal(created.status, 200);
    const courseId = created.json.id;

    const ov = await req(baseUrl, `/api/spaces/${spaceId}/overrides`, {
      method: 'POST',
      cookie,
      csrf,
      body: {
        sourceId: null,
        seriesId: courseId,
        anchorDate: '2026-12-28',
        title: '数据结构（实验）',
        location: '机房 401',
        timingMode: 'custom',
        startMinute: 500,
        endMinute: 590,
      },
    });
    assert.equal(ov.status, 200);

    const colored = await req(baseUrl, `/api/spaces/${spaceId}/course-color`, {
      method: 'POST',
      cookie,
      csrf,
      body: { sourceId: null, seriesId: courseId, rgb: 0x059669 },
    });
    assert.equal(colored.status, 200);
    assert.equal(colored.json.color.rgb, 0x059669);

    // 3. 学期配置与调休/停课
    const prof = await req(baseUrl, `/api/spaces/${spaceId}/profiles`, {
      method: 'POST',
      cookie,
      csrf,
      body: {
        termKey: '2026-2027-1',
        timezone: 'Asia/Shanghai',
        week1Monday: '2026-09-07',
        phases: [
          {
            effectiveFrom: '2026-09-07',
            periods: [
              { periodNumber: 1, start: '08:00', end: '08:45' },
              { periodNumber: 2, start: '08:55', end: '09:40' },
            ],
          },
        ],
      },
    });
    assert.equal(prof.status, 200);

    const adj = await req(baseUrl, `/api/spaces/${spaceId}/day-adjustments`, {
      method: 'POST',
      cookie,
      csrf,
      body: { date: '2026-12-29', mode: 'weekday', weekday: 1, label: '调休补周一' },
    });
    assert.equal(adj.status, 200);

    // 4. 周课表投影验证（周一改名 + 周二调休补课 + 颜色生效）
    const week = await req(baseUrl, `/api/spaces/${spaceId}/week?date=2026-12-28&zone=Asia/Shanghai`, { cookie });
    assert.equal(week.status, 200);
    const monCourse = week.json.occurrences.find((o) => o.date === '2026-12-28');
    const tueCourse = week.json.occurrences.find((o) => o.date === '2026-12-29');
    assert.equal(monCourse.title, '数据结构（实验）');
    assert.equal(monCourse.sharedRgb, 0x059669);
    assert.equal(tueCourse.title, '数据结构');

    // 5. ICS 导入预览与提交 + ICS 导出
    const sampleIcs = [
      'BEGIN:VCALENDAR',
      'VERSION:2.0',
      'PRODID:-//DormPanel//Test//CN',
      'BEGIN:VEVENT',
      'UID:ics-test-1@dormpanel',
      'DTSTART:20261230T020000Z',
      'DTEND:20261230T033000Z',
      'SUMMARY:编译原理',
      'LOCATION:计科楼 501',
      'END:VEVENT',
      'END:VCALENDAR',
    ].join('\r\n');
    const contentBase64 = Buffer.from(sampleIcs, 'utf8').toString('base64');

    const preview = await req(baseUrl, `/api/spaces/${spaceId}/import/preview`, {
      method: 'POST',
      cookie,
      csrf,
      body: { filename: 'term.ics', contentBase64 },
    });
    assert.equal(preview.status, 200);

    const imported = await req(baseUrl, `/api/spaces/${spaceId}/import/commit`, {
      method: 'POST',
      cookie,
      csrf,
      body: { filename: 'term.ics', displayName: '导入测试', contentBase64 },
    });
    assert.equal(imported.status, 200);
    assert.equal(imported.json.state.sources.length, 1);

    const exported = await req(baseUrl, `/api/spaces/${spaceId}/export.ics?start=2026-12-28&end=2027-01-03&zone=Asia/Shanghai`, { cookie });
    assert.equal(exported.status, 200);
    assert.match(exported.text, /BEGIN:VCALENDAR/);
    assert.match(exported.text, /编译原理/);

    // 6. Todo / 备忘 / 作业全 CRUD
    const p1 = await req(baseUrl, `/api/spaces/${spaceId}/productivity/edit`, {
      method: 'POST',
      cookie,
      csrf,
      body: { action: 'create', value: { typeId: 'todo.list', name: '学习' } },
    });
    assert.equal(p1.status, 200);
    const listId = p1.json.productivity.lists[0].id;

    const p2 = await req(baseUrl, `/api/spaces/${spaceId}/productivity/edit`, {
      method: 'POST',
      cookie,
      csrf,
      body: {
        action: 'create',
        value: { typeId: 'todo.task', listId, position: 0, completed: false, text: '刷题' },
      },
    });
    assert.equal(p2.status, 200);
    const taskId = p2.json.productivity.tasks[0].id;

    const p3 = await req(baseUrl, `/api/spaces/${spaceId}/productivity/edit`, {
      method: 'POST',
      cookie,
      csrf,
      body: { action: 'setTaskCompleted', id: taskId, completed: true },
    });
    assert.equal(p3.status, 200);
    assert.equal(p3.json.productivity.tasks[0].completed, true);

    const p4 = await req(baseUrl, `/api/spaces/${spaceId}/productivity/edit`, {
      method: 'POST',
      cookie,
      csrf,
      body: { action: 'create', value: { typeId: 'memo.text', title: '速记', body: '内容' } },
    });
    assert.equal(p4.status, 200);
    assert.equal(p4.json.productivity.memos.length, 1);

    const p5 = await req(baseUrl, `/api/spaces/${spaceId}/productivity/edit`, {
      method: 'POST',
      cookie,
      csrf,
      body: {
        action: 'create',
        value: {
          typeId: 'academic.item',
          kind: 'EXAM',
          completed: false,
          title: '期末考',
          note: '带学生证',
          due: { date: '2027-01-10', time: null, offset: null },
          course: { sourceId: null, seriesId: courseId },
        },
      },
    });
    assert.equal(p5.status, 200);
    assert.equal(p5.json.productivity.academics.length, 1);

    // 7. 设备登录 + WS 连接 + 吊销设备后立即踢断 WS
    const devLogin = await req(baseUrl, '/api/auth/login', {
      method: 'POST',
      body: { username: 'w', password: 'password123', mode: 'device', deviceName: 'X08E', platform: 'x08e' },
    });
    assert.equal(devLogin.status, 200);
    const devId = devLogin.json.device.id;
    const devToken = devLogin.json.deviceToken;

    ws = new WebSocket(`ws://127.0.0.1:${addr.port}/api/ws?spaceId=${spaceId}&token=${encodeURIComponent(devToken)}`);
    await new Promise((resolve, reject) => {
      ws.once('open', resolve);
      ws.once('error', reject);
    });
    const closedPromise = new Promise((resolve) => ws.once('close', (code) => resolve(code)));

    const revoke = await req(baseUrl, `/api/devices/${devId}`, { method: 'DELETE', cookie, csrf });
    assert.equal(revoke.status, 200);
    const closeCode = await closedPromise;
    assert.equal(closeCode, 4001);

    // 被吊销设备再请求接口返回 401
    const afterRevoke = await req(baseUrl, `/api/spaces/${spaceId}/state`, { bearer: devToken });
    assert.equal(afterRevoke.status, 401);
  } finally {
    ws?.close();
    await app.close();
    rmSync(dir, { recursive: true, force: true });
  }
});
