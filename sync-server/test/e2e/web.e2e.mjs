import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { createSyncServer } from '../../src/server.mjs';

const here = dirname(fileURLToPath(import.meta.url));
const playwrightUrl = pathToFileURL(join(here, '../../../fnos-app/node_modules/playwright/index.mjs')).href;
const { chromium } = await import(playwrightUrl);

test('Web UI E2E: iPhone 竖屏、iPad、X08E 与桌面多视口响应式交互与无错渲染', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'dp-sync-e2e-'));
  const app = await createSyncServer({
    dbPath: join(dir, 'e2e.sqlite'),
    webDir: join(here, '../../web'),
    publicUrl: 'http://100.93.75.119:8780',
  });
  const addr = await app.listen(0, '127.0.0.1');
  const baseUrl = `http://127.0.0.1:${addr.port}`;
  let browser = null;
  try {
    try {
      browser = await chromium.launch({ headless: true });
    } catch {
      browser = await chromium.launch({ headless: true, channel: 'msedge' });
    }
    // 1. iPhone 竖屏 (390x844) 全流程测试
    const mobileCtx = await browser.newContext({ viewport: { width: 390, height: 844 } });
    const page = await mobileCtx.newPage();
    const errors = [];
    page.on('pageerror', (e) => errors.push(e.message));

    await page.goto(baseUrl, { waitUntil: 'networkidle' });
    // 首次初始化管理员
    await page.fill('input[placeholder*="用户名"]', 'alice');
    await page.fill('input[placeholder*="昵称"]', 'Alice');
    await page.fill('input[type="password"]', 'secret123');
    await page.click('button[type="submit"]');
    await page.waitForSelector('.bottom-nav');

    // 验证移动端显示底部导航，隐藏桌面侧边栏
    assert.equal(await page.locator('.bottom-nav').isVisible(), true);
    assert.equal(await page.locator('.sidebar').isVisible(), false);

    // 新增课程并验证周视图卡片
    await page.click('button:has-text("+ 课程")');
    await page.fill('input[placeholder*="高等数学"]', '离散数学');
    await page.fill('input[placeholder*="教一"]', '博学楼 205');
    await page.click('.sheet-actions button.primary');
    await page.waitForSelector('.course-card:has-text("离散数学")');

    // 点击课程卡片打开底部抽屉详情
    await page.click('.course-card:has-text("离散数学")');
    await page.waitForSelector('.sheet-header h2:has-text("离散数学")');
    await page.click('.sheet-header button[aria-label="关闭"]');

    // 切换底部 Tab: Todo -> 备忘 -> 作业 -> 管理
    await page.click('.bottom-nav button[data-tab="todo"]');
    await page.click('button:has-text("创建第一个清单")');
    await page.fill('.sheet-panel input', '期末复习');
    await page.click('.sheet-actions button.primary');
    await page.waitForSelector('.pill:has-text("期末复习")');

    await page.click('.bottom-nav button[data-tab="settings"]');
    await page.click('button:has-text("生成 6 位设备配对码")');
    await page.waitForSelector('.pair-code');
    const code = (await page.locator('.pair-code').textContent()).trim();
    assert.match(code, /^[A-Z0-9]{6}$/);

    // 检查移动端无横向溢出
    const overflowMobile = await page.evaluate(() => document.documentElement.scrollWidth > window.innerWidth);
    assert.equal(overflowMobile, false);
    assert.deepEqual(errors, []);

    // 2. 验证 iPad (820x1180)、X08E (1280x800)、桌面 (1440x900) 响应式切换与无溢出
    for (const vp of [
      { width: 820, height: 1180 },
      { width: 1280, height: 800 },
      { width: 1440, height: 900 },
    ]) {
      await page.setViewportSize(vp);
      await page.click('.sidebar button[data-tab="schedule"]');
      await page.waitForSelector('.course-card:has-text("离散数学")');
      assert.equal(await page.locator('.sidebar').isVisible(), true);
      assert.equal(await page.locator('.bottom-nav').isVisible(), false);
      const overflow = await page.evaluate(() => document.documentElement.scrollWidth > window.innerWidth);
      assert.equal(overflow, false, `Viewport ${vp.width}x${vp.height} has horizontal overflow`);
    }

    await mobileCtx.close();
  } finally {
    if (browser) await browser.close();
    await app.close();
    rmSync(dir, { recursive: true, force: true });
  }
});
