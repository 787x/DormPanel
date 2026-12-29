import test from 'node:test';
import assert from 'node:assert/strict';
import http from 'node:http';
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';

const here = dirname(fileURLToPath(import.meta.url));
const assetsDir = join(here, '../../../app/src/main/assets');
const playwrightUrl = pathToFileURL(join(here, '../../../fnos-app/node_modules/playwright/index.mjs')).href;
const { chromium } = await import(playwrightUrl);

function buildX08ePortalHtml(model) {
  const asset = (name) => readFileSync(join(assetsDir, name), 'utf8');
  const scripts =
    asset('jsQR.js') +
    '\n;' +
    asset('settings-console.js')
      .replace(
        '{{MANAGEMENT_SCRIPT}}',
        [
          'settings-management.js',
          'settings-productivity.js',
          'settings-dashboard.js',
          'settings-agent.js',
          'settings-files.js',
          'settings-courses.js',
        ]
          .map(asset)
          .join('\n'),
      )
      .replace('{{CALENDAR_SCRIPT}}', asset('settings-calendar.js'))
      .replace('{{LAYOUT_SCRIPT}}', asset('settings-layout-files.js')) +
    '\n;' +
    asset('settings-ha.js');

  return asset('settings-portal.html')
    .replace('{{PORTAL_SCRIPT}}', scripts)
    .replace('{{EXTRA_SECTIONS}}', asset('settings-management.html'))
    .replaceAll('{{NONCE}}', 'testnonce123')
    .replaceAll('{{REMAINING}}', '600000')
    .replaceAll('{{MODEL}}', JSON.stringify(model).replaceAll('<', '\\u003c'));
}

test('X08E 扫码配置网页真实浏览器 E2E: 课程与同步面板可见、无 JS 报错、支持配对连接与切回 WebDAV', async () => {
  const submittedOps = [];
  let serverActive = false;

  const model = {
    sessionId: 'test-session',
    initialTab: 'home',
    configVersion: 0,
    bases: { include_ha: 0, include_dav: 0, include_qw: 0, include_refresh: 0, places: 0 },
    ha: { configured: false, url: '', mode: 'mock', weather: '', modes: { mock: '模拟' } },
    dav: { configured: true, url: 'http://192.168.1.2/dav/', username: 'u' },
    qw: { configured: false, host: '', auth: 'api', kid: '', iss: '', sub: '', mode: 'auto', budget: 60, keys: [], modes: { auto: '自动' } },
    step: { revision: 0, kind: '', state: 'ready', message: '' },
    calendarOperation: { busy: false },
    places: [],
    calendar: { enabled: false },
    layout: { enabled: false },
    management: { enabled: true },
  };

  const html = buildX08ePortalHtml(model);
  const server = http.createServer(async (req, res) => {
    if (req.method === 'GET') {
      res.writeHead(200, { 'content-type': 'text/html; charset=utf-8' });
      res.end(html);
      return;
    }
    const chunks = [];
    for await (const c of req) chunks.push(c);
    const params = new URLSearchParams(Buffer.concat(chunks).toString('utf8'));
    const action = params.get('_action');
    if (action === 'management_state' && params.get('module') === 'courses') {
      res.writeHead(200, { 'content-type': 'application/json; charset=utf-8' });
      res.end(
        JSON.stringify({
          coursesPanel: true,
          version: 'v1',
          detail: serverActive ? '已连接协同服务器 · 自动合并同步' : '已开启共享',
          canSync: true,
          webDavConfigured: true,
          editable: true,
          sources: [],
          profiles: [],
          serverSync: serverActive
            ? {
                active: true,
                canConnect: false,
                canDisconnect: true,
                defaultUrl: 'http://100.93.75.119:8780',
                hasWebDav: true,
                realtimeOnline: true,
                serverUrl: 'http://100.93.75.119:8780',
                spaceName: '我的课表',
                username: 'w',
                revision: 5,
              }
            : {
                active: false,
                canConnect: true,
                canDisconnect: false,
                defaultUrl: 'http://100.93.75.119:8780',
                hasWebDav: true,
                realtimeOnline: false,
              },
        }),
      );
      return;
    }
    if (action === 'management_submit') {
      const key = params.get('key');
      const value = params.get('value');
      submittedOps.push({ module: params.get('module'), key, value });
      if (key === 'serverConnect') serverActive = true;
      if (key === 'serverDisconnect') serverActive = false;
      res.writeHead(200, { 'content-type': 'application/json; charset=utf-8' });
      res.end(
        JSON.stringify({
          receipt: {
            id: params.get('_operation'),
            state: 'success',
            message: key === 'serverConnect' ? '已连接协同服务器' : '已切回 WebDAV 模式',
          },
        }),
      );
      return;
    }
    res.writeHead(200, { 'content-type': 'application/json; charset=utf-8' });
    res.end(JSON.stringify({ ok: true }));
  });

  await new Promise((r) => server.listen(0, '127.0.0.1', r));
  const { port } = server.address();
  let browser = null;
  try {
    try {
      browser = await chromium.launch({ headless: true });
    } catch {
      browser = await chromium.launch({ headless: true, channel: 'msedge' });
    }
    const ctx = await browser.newContext({ viewport: { width: 390, height: 844 } });
    const page = await ctx.newPage();
    const errors = [];
    page.on('pageerror', (err) => {
      errors.push(err.message);
      console.error('PAGEERROR:', err);
    });

    await page.goto(`http://127.0.0.1:${port}/`, { waitUntil: 'networkidle' });
    assert.deepEqual(errors, []);

    // 1. 点击「课程与同步」，必须真正展示 section#courses（不能被同名 checkbox 遮蔽）
    await page.click('button[data-tab="courses"]');
    await page.waitForSelector('section#courses:not([hidden])', { timeout: 5000 });
    assert.equal(await page.locator('section#courses').isVisible(), true);
    await page.waitForSelector('section#courses button:has-text("在 X08E 确认切换并迁移")');

    // 2. 填写 6 位配对码并提交连接
    const inputs = page.locator('section#courses form input');
    assert.equal(await inputs.nth(0).inputValue(), 'http://100.93.75.119:8780');
    await inputs.nth(1).fill('AB34CD');
    await page.click('section#courses button:has-text("在 X08E 确认切换并迁移")');

    // 3. 刷新后应呈现已连接状态与「切回 WebDAV 模式」按钮
    await page.waitForSelector('section#courses button:has-text("切回 WebDAV 模式")');
    assert.equal(submittedOps.length, 1);
    assert.equal(submittedOps[0].key, 'serverConnect');
    const reqJson = JSON.parse(submittedOps[0].value);
    assert.equal(reqJson.code, 'AB34CD');
    assert.equal(reqJson.uploadLocal, true);

    // 4. 点击切回 WebDAV 模式
    await page.click('section#courses button:has-text("切回 WebDAV 模式")');
    await page.waitForSelector('section#courses button:has-text("在 X08E 确认切换并迁移")');
    assert.equal(submittedOps[1].key, 'serverDisconnect');

    assert.deepEqual(errors, []);
    await ctx.close();
  } finally {
    if (browser) await browser.close();
    server.closeAllConnections?.();
    await new Promise((r) => server.close(r));
  }
});
