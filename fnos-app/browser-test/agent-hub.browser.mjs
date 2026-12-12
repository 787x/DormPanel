import test from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { createHash, randomUUID, X509Certificate } from 'node:crypto';
import http from 'node:http';
import https from 'node:https';
import { readFile } from 'node:fs/promises';
import { join } from 'node:path';
import { chromium } from 'playwright';
import { expect } from 'playwright/test';
import { PREFIX } from '../src/server.mjs';
import { productivityFixture } from '../test-fixtures/productivity-fixture.mjs';

const fixture = process.env.DORMPANEL_BRIDGE_UI_FIXTURE;
test('AI 智能体正式导航、观察撤权与原操作恢复', { skip:!fixture, timeout:150_000 }, async t => {
  const business = await productivityFixture(t);
  const { app, web:socket } = business;
  const [cert, key, pairing] = await Promise.all(['tls.pem','tls.key','browser-pair.json']
    .map(name => readFile(join(fixture, name))));
  // This proxy simulates the fnOS gateway for the isolated fixture.
  let committed;
  let dropMode;
  const proxy = https.createServer({ key, cert }, (req, res) => {
    const chunks = [];
    if (dropMode && req.url.endsWith('/api/agent-hub')) {
      req.on('data', bytes => chunks.push(bytes));
    }
    const request = http.request({ socketPath:socket, path:req.url, method:req.method,
      headers:{ ...req.headers, 'x-trim-userid':'1000', 'x-trim-isadmin':'true' },
    }, answer => {
      if (chunks.length && JSON.parse(Buffer.concat(chunks)).mode === dropMode) {
        const body = [];
        answer.on('data', bytes => body.push(bytes));
        answer.on('end', () => {
          committed = JSON.parse(Buffer.concat(body));
          dropMode = null;
          res.destroy();
        });
        return;
      }
      res.writeHead(answer.statusCode, answer.headers);
      answer.pipe(res);
    });
    request.on('error', () => { res.writeHead(502); res.end(); });
    req.pipe(request);
  });
  await new Promise(resolve => proxy.listen(0, '127.0.0.1', resolve));
  const pin = createHash('sha256').update(new X509Certificate(cert).publicKey.export({ type:'spki', format:'der' })).digest('base64');
  const launch = () => chromium.launchPersistentContext(join(fixture, 'edge-profile'), {
    channel:process.env.BROWSER_CHANNEL || (process.platform === 'win32' ? 'msedge' : 'chromium'),
    args:['--ignore-certificate-errors-spki-list=' + pin],
    viewport:{ width:1280, height:800 },
  });
  let context = await launch();
  t.after(async () => {
    await context.close();
    await new Promise(resolve => proxy.close(resolve));
  });
  let page = context.pages()[0];
  const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  const base = 'https://127.0.0.1:' + proxy.address().port + PREFIX + '/';
  await page.goto(base);
  await page.getByRole('link', { name:'AI 智能体' }).click();
  await expect(page.getByRole('heading', { name:'Agent Hub 已关闭' })).toBeVisible();
  await page.getByRole('button', { name:'启用 Agent Hub' }).click();
  await page.getByRole('button', { name:'添加主机' }).click();
  await page.getByLabel('显示名称').fill('Windows · 开发主机');
  await page.getByLabel('Bridge 短期配对 JSON').fill(pairing.toString());
  await page.getByLabel('Bridge TLS 公共证书（PEM）').fill(cert.toString());
  await page.getByRole('button', { name:'确认', exact:true }).click();
  await page.getByRole('button', { name:'Windows · 开发主机' }).click();
  await expect(page.getByRole('heading', { name:'Windows · 开发主机' })).toBeVisible();
  await expect(page.getByRole('button', { name:'绑定个人控制配对' })).toBeVisible();
  await expect(page.getByRole('button', { name:'托管队列' })).toHaveCount(0);
  const python = process.env.BRIDGE_TEST_PYTHON;
  if (python) {
    const bridge = fileURLToPath(new URL('../../agent-bridge/', import.meta.url));
    const { url, hostId } = JSON.parse(pairing);
    const address = new URL(url);
    const bridgeCommand = (...args) => execFileSync(python, [join(bridge, 'tests/hub_host.py'),
      fixture, address.hostname, address.port, ...args], { cwd:bridge, env:{ ...process.env, PYTHONPATH:bridge },
      encoding:'utf8' }).trim();
    const emit = kind => execFileSync(python, [join(bridge, 'tests/hub_host.py'), fixture,
      address.hostname, address.port, '--emit', kind], { cwd:bridge, env:{ ...process.env, PYTHONPATH:bridge } });
    await expect(page.getByText('同步于', { exact:false })).toBeVisible({ timeout:25_000 });
    await page.getByRole('button', { name:'更新地址或证书' }).click();
    await page.getByLabel('显示名称').fill('尚未提交的草稿');
    emit('start');
    emit('wait');
    await expect(page.locator('#hub-content')).toContainText('WAITING_USER', { timeout:25_000 });
    await expect(page.getByLabel('显示名称')).toHaveValue('尚未提交的草稿');
    await page.getByRole('button', { name:'关闭', exact:true }).click();
    const observer = app.hub.state.hosts[hostId].observe.clientId;
    bridgeCommand('--revoke-client', observer);
    await expect(page.locator('#hub-hosts')).toContainText('观察授权已失效，请重新配对', { timeout:25_000 });
    await expect(page.locator('#hub-content')).not.toContainText('WAITING_USER');
    await page.getByRole('button', { name:'重新配对观察身份' }).click();
    await page.getByLabel('Bridge 新签发的仅观察配对码').fill(bridgeCommand('--issue'));
    await page.getByRole('button', { name:'确认', exact:true }).click();
    await expect(page.locator('#hub-content')).toContainText('WAITING_USER', { timeout:25_000 });
    assert.notEqual(app.hub.state.hosts[hostId].observe.clientId, observer);
    emit('finish');
    await expect(page.locator('#hub-hosts')).toContainText('活动 0', { timeout:25_000 });
    await page.getByRole('button', { name:'绑定个人控制配对' }).click();
    await page.getByLabel('Bridge 新签发的配对码').fill(bridgeCommand('--issue'));
    await page.getByRole('button', { name:'确认', exact:true }).click();
    await expect(page.getByRole('button', { name:'托管队列' })).toBeVisible();
    bridgeCommand('--grant', 'fnOS-admin-1000');
    await page.getByRole('button', { name:'跨主机工作流', exact:true }).click();
    await page.getByRole('button', { name:'新建工作流' }).click();
    await page.getByLabel('工作流名称').fill('浏览器响应丢失验收');
    await page.getByRole('button', { name:'确认', exact:true }).click();
    for (const step of ['Browser first', 'Browser second']) {
      await page.getByLabel('步骤标题').fill(step);
      await page.getByLabel('步骤指令').fill('Deterministic fixture');
      await page.getByRole('button', { name:'确认', exact:true }).click();
    }
    await page.getByRole('button', { name:'提交已有步骤', exact:false }).click();
    dropMode = 'workflowCreate';
    await page.getByRole('button', { name:'确认', exact:true }).click();
    await expect.poll(() => committed?.id).toMatch(/^[a-f0-9]{64}$/);
    await page.reload();
    await page.getByRole('button', { name:'恢复原操作' }).click();
    await page.getByRole('button', { name:/^工作流 · / }).click();
    await expect(page.getByRole('dialog')).toContainText(committed.id);
    await page.getByRole('button', { name:'关闭', exact:true }).click();
    await page.getByRole('button', { name:'跨主机工作流', exact:true }).click();
    await expect(page.getByRole('heading', { name:'浏览器响应丢失验收', exact:true })).toHaveCount(1);

    await page.getByRole('button', { name:'Windows · 开发主机' }).click();
    await page.getByRole('button', { name:'托管队列' }).click();
    const waiting = page.getByRole('button', { name:'Browser first · waiting', exact:true });
    await expect(waiting).toBeVisible({ timeout:20_000 });
    await waiting.click();
    await page.getByRole('button', { name:'核对权限请求' }).click();
    await expect(page.getByRole('dialog')).toContainText('Fixture private permission');
    bridgeCommand('--revoke', 'fnOS-admin-1000');
    await expect(page.getByRole('dialog')).not.toBeVisible({ timeout:20_000 });
    await expect(page.getByText('Fixture private permission')).toHaveCount(0);

    const a = app.hub.grant(app.hub.state.hosts[hostId], '1000');
    bridgeCommand('--grant', a.clientId);
    const openProjects = async () => {
      await page.getByRole('button', { name:'Windows · 开发主机' }).click();
      await page.getByRole('button', { name:'项目与工作区' }).click();
    };
    await page.reload();
    await openProjects();
    await page.getByRole('button', { name:'新建任务' }).first().click();
    await page.getByLabel('标题', { exact:true }).fill('Old authority fixture');
    await page.getByLabel('指令', { exact:true }).fill('Should never be sent');
    await app.hub.admin('1000', { mode:'bind', host:hostId, code:bridgeCommand('--issue') });
    const b = app.hub.grant(app.hub.state.hosts[hostId], '1000');
    assert.notEqual(a.clientId, b.clientId);
    bridgeCommand('--grant', b.clientId);
    await page.getByRole('button', { name:'确认', exact:true }).click();
    await expect(page.locator('#hub-feedback')).toContainText(/授权已(失效|变化)/);
    await expect(page.getByLabel('指令', { exact:true })).toHaveValue('Should never be sent');
    assert.ok((await app.hub.call('1000', { host:hostId, view:'queue' })).body.items.every(task =>
      task.title !== 'Old authority fixture'));

    const list = randomUUID(), task = randomUUID();
    assert.equal((await business.edit('todo.createList', { id:list, name:'Agent Todo fixture' })).status, 200);
    assert.equal((await business.edit('todo.createTask', { id:task, listId:list, text:'恢复原 Todo 业务测试' })).status, 200);
    const openTodoCreate = async () => {
      await page.goto(base);
      await page.getByRole('button', { name:'Todo', exact:true }).click();
      await page.getByRole('button', { name:'关联 AI 任务', exact:true }).click();
      await expect(page.getByRole('heading', { name:'Todo · AI 任务' })).toBeVisible();
      await page.getByRole('button', { name:'选择任务 · Windows · 开发主机' }).click();
      await page.getByRole('button', { name:'新建任务' }).first().click();
    };
    await openTodoCreate();
    committed = null;
    dropMode = 'command';
    await page.getByRole('button', { name:'确认', exact:true }).click();
    await expect.poll(() => committed?.target).toBeTruthy();
    const target = committed.target, operation = committed.operationId;
    const recoverTodo = async () => {
      await page.reload();
      await page.getByRole('button', { name:'恢复原操作' }).click();
      await page.getByRole('button', { name:'控制 · ' + operation, exact:true }).click();
      await page.getByRole('button', { name:'恢复原 Todo 关联', exact:true }).click();
    };
    await recoverTodo();
    await openTodoCreate();
    await page.getByRole('button', { name:'确认', exact:true }).click();
    await expect(page.getByRole('dialog')).toContainText(target);
    committed = null;
    dropMode = 'saveSharedTodo';
    await page.getByRole('button', { name:'确认', exact:true }).click();
    await expect.poll(() => committed?.revision).toBe(1);
    await recoverTodo();
    await page.getByRole('button', { name:'确认', exact:true }).click();
    await expect(page.getByRole('dialog')).not.toBeVisible();
    const published = await app.hub.call('1000', { host:hostId, view:'queue' });
    assert.deepEqual(published.body.items.filter(row => row.title === '恢复原 Todo 业务测试').map(row => row.id), [target]);
    assert.equal((await business.read('todo.task', { id:task })).data.task.text, '恢复原 Todo 业务测试');

    await page.goto(base);
    await page.getByRole('link', { name:'AI 智能体' }).click();
    const recoveryIndex = current => current.evaluate(() => JSON.parse(localStorage.getItem('dormpanel.agent.operations.v1')));
    const reserveTask = async title => {
      await openProjects();
      await page.getByRole('button', { name:'新建任务' }).last().click();
      await page.getByLabel('标题', { exact:true }).fill(title);
      await page.getByLabel('指令', { exact:true }).fill('Deterministic receipt fixture');
    };
    await reserveTask('Expiry fixture browser');
    await page.getByRole('button', { name:'确认', exact:true }).click();
    await page.getByRole('button', { name:'托管队列' }).click();
    await page.getByRole('button', { name:'Expiry fixture browser · waiting', exact:true }).click({ timeout:20_000 });
    await page.getByRole('button', { name:'核对权限请求' }).click();
    committed = null;
    dropMode = 'command';
    await page.getByRole('button', { name:'拒绝本次' }).click();
    await expect.poll(() => committed?.operationId).toBeTruthy();
    const expiry = committed.operationId;
    await page.reload();
    await page.getByRole('button', { name:'恢复原操作' }).click();
    await page.getByRole('button', { name:'控制 · ' + expiry, exact:true }).click();
    await expect(page.getByRole('dialog')).toContainText('原请求已过期');
    assert.equal((await recoveryIndex(page)).find(row => row.id === expiry).confirmed, true);
    await page.getByRole('button', { name:'关闭', exact:true }).click();

    const lostTitle = 'Browser detached operation';
    await reserveTask(lostTitle);
    committed = null;
    dropMode = 'command';
    await page.getByRole('button', { name:'确认', exact:true }).click();
    await expect.poll(() => committed?.target).toBeTruthy();
    const lost = committed.operationId;
    await app.hub.admin('1000', { mode:'bind', host:hostId, code:bridgeCommand('--issue') });
    bridgeCommand('--grant', app.hub.grant(app.hub.state.hosts[hostId], '1000').clientId);
    const other = await page.context().newPage();
    await other.goto(base);
    await other.getByRole('link', { name:'AI 智能体' }).click();
    const openRecovery = async (tab, id) => {
      await tab.getByRole('button', { name:'恢复原操作' }).click();
      await tab.getByRole('button', { name:'控制 · ' + id, exact:true }).click();
    };
    await openRecovery(other, lost);
    await expect(other.getByRole('dialog')).toContainText('原授权已失效');
    await other.getByRole('button', { name:'停止本机重试' }).click();
    await other.getByRole('button', { name:'控制 · ' + lost, exact:true }).click();
    await other.getByRole('button', { name:'解除本地重试关联' }).click();
    await other.getByRole('button', { name:'确认', exact:true }).click();
    await expect.poll(async () => (await recoveryIndex(page)).find(row => row.id === lost)?.detached).toBe(true);
    await context.close();
    context = await launch();
    page = context.pages()[0];
    page.on('pageerror', error => errors.push(error.message));
    await page.goto(base);
    await page.getByRole('link', { name:'AI 智能体' }).click();
    await reserveTask(lostTitle);
    const refused = new Promise(resolve => page.once('dialog', async dialog => {
      await dialog.dismiss();
      resolve(dialog.message());
    }));
    await page.getByRole('button', { name:'确认', exact:true }).click();
    assert.match(await refused, /原操作可能已经执行/);
    assert.equal((await recoveryIndex(page)).filter(row => row.id === lost).length, 1);
    assert.ok((await app.hub.call('1000', { host:hostId, view:'queue' })).body.items.every(row => row.title !== lostTitle));
    await page.getByRole('button', { name:'关闭', exact:true }).click();
    await reserveTask('Browser independent operation');
    await page.getByRole('button', { name:'确认', exact:true }).click();
    await expect.poll(async () => (await app.hub.call('1000', { host:hostId, view:'queue' })).body.items
      .filter(row => row.title === 'Browser independent operation').length).toBe(1);
  }
  assert.deepEqual(errors, []);
  if (process.env.DORMPANEL_HUB_SCREENSHOT) await page.screenshot({ path:process.env.DORMPANEL_HUB_SCREENSHOT });
});
