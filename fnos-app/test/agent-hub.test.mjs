import test from 'node:test';
import assert from 'node:assert/strict';
import { spawn, execFileSync } from 'node:child_process';
import { once } from 'node:events';
import { mkdtemp, readFile, writeFile, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { fileURLToPath } from 'node:url';
import { join } from 'node:path';
import { randomUUID, X509Certificate } from 'node:crypto';
import { setTimeout as sleep } from 'node:timers/promises';
import WebSocket from 'ws';
import { AgentHub, IPC_PRINCIPAL, upstream } from '../src/agent-hub.mjs';
import { startHubListener } from '../src/agent-hub-listener.mjs';
import { AgentWorkflows } from '../src/agent-workflows.mjs';
import { HubObservation } from '../src/agent-hub-observation.mjs';
import { AgentService } from '../src/agent-service.mjs';
import { Store } from '../src/store.mjs';

const lan = process.env.BRIDGE_TEST_LAN;
const python = process.env.BRIDGE_TEST_PYTHON;
const bridge = fileURLToPath(new URL('../../agent-bridge/', import.meta.url));
const fixture = join(bridge, 'tests', 'hub_host.py');
const makeUuid7 = () => {
  const stamp = Date.now().toString(16).padStart(12, '0');
  return stamp.slice(0,8) + '-' + stamp.slice(8) + '-7' + randomUUID().slice(15);
};

async function until(check, timeout = 12_000) {
  const end = Date.now() + timeout;
  let problem;
  while (Date.now() < end) {
    try { const result = await check(); if (result) return result; }
    catch (error) { problem = error; }
    await sleep(150);
  }
  throw new Error('Condition not observed', { cause:problem });
}

test('Bridge target restrictions and Hub route with independent principals, durable receipts and a real two-host DAG', {
  skip: !(lan && python), timeout:60_000,
}, async t => {
  const root = await mkdtemp(join(tmpdir(), 'dormpanel-hub-'));
  const servers = [];
  t.after(async () => {
    await Promise.all(servers.map(async child => {
      if (child.exitCode == null && child.signalCode == null) {
        const closed = once(child, 'exit');
        child.kill();
        await closed;
      }
    }));
    await rm(root, { recursive:true, force:true });
  });
  async function host(label, port) {
    const dir = join(root, label);
    const args = [fixture, dir, lan, String(port)];
    const env = { ...process.env, PYTHONPATH:bridge };
    const serve = spawn(python, args, { cwd:bridge, env, stdio:['ignore','ignore','pipe'], windowsHide:true });
    servers.push(serve);
    let logs = '';
    serve.stderr.on('data', chunk => { logs += chunk; });
    const url = 'https://' + lan + ':' + port;
    const host = await until(async () => {
      if (serve.exitCode != null) throw new Error(logs);
      const cert = await readFile(join(dir, 'tls.pem'), 'utf8');
      const pin = new X509Certificate(cert).fingerprint256.replaceAll(':', '').toLowerCase();
      const health = await upstream({ url, cert, pin }, 'health');
      return health.status === 200 && { id:health.body.hostId, url, cert, pin };
    });
    const execute = (...fields) => execFileSync(python, [...args, ...fields], { env, cwd:bridge, encoding:'utf8' }).trim();
    return { ...host, dir, label, serve, rotate:() => execute('--rotate-cert'), issue:() => execute('--issue'), grant:client => execute('--grant', client) };
  }
  const port = Number(process.env.BRIDGE_TEST_PORT ?? 27715);
  const [left, right] = await Promise.all([host('left', port), host('right', port + 1)]);
  assert.notEqual(left.id, right.id);
  const data = join(root, 'nas');
  let hub = await AgentHub.open(data);
  const config = { mode:'configure', enabled:true };
  assert.equal(hub.status('1').enabled, false);
  await hub.admin('1', config);
  for (const host of [left, right]) {
    await hub.admin('1', { ...host, mode:'add', host:host.id, code:host.issue() });
    await hub.admin('1', { mode:'bind', host:host.id, code:host.issue() });
    host.grant('fnOS-admin-1');
  }
  assert.equal(hub.status('1').hosts.length, 2);
  await assert.rejects(hub.admin('1', { ...left, mode:'add', host:'synthetic', url:'https://127.0.0.1:9999', code:'a'.repeat(24) }));
  await assert.rejects(hub.call('2', { host:left.id, view:'control' }));
  const snapshots = new HubObservation(hub);
  snapshots.start();
  t.after(() => snapshots.stop());
  await until(() => hub.observed.get(left.id)?.current && hub.observed.get(right.id)?.current);

  const command = { operationId:makeUuid7(), action:'create', title:'Lost response fixture', prompt:'Fixture', workspace:'fixture', provider:'codex' };
  const created = await hub.command('1', left.id, command);
  assert.equal(created.status, 503, JSON.stringify(created));
  assert.equal(created.body.admission, undefined);
  snapshots.stop();
  hub = await AgentHub.open(data);
  const receipt = await hub.call('1', { host:left.id, view:'receipt', id:command.operationId });
  assert.ok(receipt.body.target);
  await assert.rejects(hub.command('1', right.id, command), /已绑定/);
  await assert.rejects(hub.command('1', left.id, { ...command, title:'changed' }), /已绑定/);
  const repeated = await hub.command('1', left.id, command);
  assert.equal(repeated.body.target, receipt.body.target);
  const queue = await hub.call('1', { host:left.id, view:'queue' });
  assert.equal(queue.body.items.filter(row => row.id === receipt.body.target).length, 1);
  await hub.admin('2', { mode:'bind', host:left.id, code:left.issue() });
  left.grant('fnOS-admin-2');
  const hidden = await hub.call('2', { host:left.id, view:'task', id:receipt.body.target });
  assert.notEqual(hidden.status, 200);

  let workflows = new AgentWorkflows(hub);
  const row = { workspace:'fixture', provider:'codex', title:'Fixture workflow', prompt:'Test' };
  const creation = { operationId:makeUuid7(), title:'Two hosts', steps:[
    { ...row, host:left.id, after:[], acceptance:true },
    { ...row, host:right.id, after:[0] },
  ] };
  const flow = await workflows.create('1', creation);
  const recovered = new AgentWorkflows(await AgentHub.open(data));
  assert.deepEqual(await recovered.getCreation('1', creation.operationId), { found:true, workflow:flow });
  assert.deepEqual(await recovered.create('1', creation), flow);
  await assert.rejects(recovered.create('1', { ...creation, title:'Mismatch' }), /不同/);
  assert.equal((await recovered.getCreation('2', creation.operationId)).found, false);
  assert.equal(recovered.list('1').items.length, 1);
  await until(async () => {
    await workflows.tick();
    return workflows.list('1').items[0].steps[0].state === 'review';
  });
  assert.equal(workflows.list('1').items[0].steps[1].state, 'pending');
  await workflows.modify('1', { workflow:flow.id, action:'accept', index:0, summary:'Reviewed fixture result' });
  await until(async () => {
    await workflows.tick();
    return workflows.list('1').items[0].state === 'complete';
  });
  assert.deepEqual(workflows.list('2').items, []);
  const finished = workflows.list('1').items[0];
  await workflows.modify('1', { workflow:flow.id, action:'archive' });
  assert.equal(workflows.list('1').capacity.active, 0);
  const archived = await workflows.create('1', creation);
  assert.equal(archived.id, flow.id);
  assert.deepEqual(archived.steps.map(step => step.taskId), finished.steps.map(step => step.taskId));
  for (const [index, host] of [left, right].entries()) {
    const tasks = await hub.call('1', { host:host.id, view:'queue' });
    assert.equal(tasks.body.items.filter(task => task.id === finished.steps[index].taskId).length, 1);
  }

  // Faults at three distinct durable images: step only, step plus relay record,
  // and a remote receipt whose target hasn't yet been written to the workflow.
  for (const checkpoint of ['step', 'relay', 'before request', 'response', 'receipt']) {
    const title = 'Recovery at ' + checkpoint;
    const intent = { operationId:makeUuid7(), title, steps:[
      { ...row, title, host:left.id, after:[], acceptance:true },
      { ...row, host:right.id, after:[0] },
    ] };
    const pending = await workflows.create('1', intent);
    const save = hub.persist.bind(hub);
    if (checkpoint === 'receipt') {
      workflows.applyReceipt = () => { throw new Error('checkpoint'); };
    } else if (checkpoint !== 'response') {
      hub.persist = async state => {
        await save(state);
        const operation = state.workflows[pending.id]?.steps[0].operationId;
        if (operation && (checkpoint === 'step' || state.operations[operation]?.phase ===
          (checkpoint === 'relay' ? 'reserved' : 'dispatching'))) {
          throw new Error('checkpoint');
        }
      };
    }
    if (checkpoint === 'response') await workflows.tick();
    else await assert.rejects(workflows.tick(), /checkpoint/);
    hub = await AgentHub.open(data);
    workflows = new AgentWorkflows(hub);
    const stopped = (await workflows.getCreation('1', intent.operationId)).workflow;
    const operation = stopped.steps[0].operationId;
    assert.equal(Boolean(hub.state.operations[operation]), checkpoint !== 'step');
    assert.equal(stopped.steps[1].state, 'pending');
    if (checkpoint === 'response') assert.equal(stopped.steps[0].state, 'unknown');
    await workflows.modify('1', { workflow:pending.id, action:'pause' });
    await workflows.tick();
    assert.equal((await workflows.getCreation('1', intent.operationId)).workflow.steps[1].state, 'pending');
    await workflows.modify('1', { workflow:pending.id, action:'resume' });
    const recovered = await until(async () => {
      await workflows.tick();
      const workflow = (await workflows.getCreation('1', intent.operationId)).workflow;
      return workflow.steps[0].state === 'review' && workflow;
    });
    assert.equal(recovered.steps[0].operationId, operation);
    assert.equal(recovered.steps[1].state, 'pending');
    const real = await hub.call('1', { host:left.id, view:'queue' });
    assert.deepEqual(real.body.items.filter(task => task.title === title).map(task => task.id), [recovered.steps[0].taskId]);
    await workflows.modify('1', { workflow:pending.id, action:'cancel' });
    await workflows.modify('1', { workflow:pending.id, action:'archive' });
  }

  // A trusted connection refresh retains the original receipt binding and cannot inherit onto a different Bridge.
  await hub.admin('1', { ...left, mode:'updateHost', host:left.id, label:'Left renamed' });
  assert.equal(hub.status('1').hosts.find(row => row.id === left.id).label, 'Left renamed');
  assert.equal((await hub.call('1', { host:left.id, view:'receipt', id:command.operationId })).body.target, receipt.body.target);
  await assert.rejects(hub.admin('1', { ...right, mode:'updateHost', host:left.id, label:'Wrong source' }), /不匹配/);
  assert.equal(hub.status('1').hosts.find(row => row.id === left.id).url, left.url);

  const listener = { ...left, url:'https://' + lan + ':' + (port + 2) };
  await hub.store.save('listener.json', { enabled:true, url:listener.url });
  await writeFile(join(hub.store.dir, 'listener.pem'), left.cert);
  await writeFile(join(hub.store.dir, 'listener.key'), await readFile(join(left.dir, 'tls.key')), { mode:0o600 });
  hub.mobileListener = await startHubListener(hub);
  t.after(() => hub.mobileListener?.close());
  const material = await hub.admin('1', { mode:'mobileInvite', host:left.id, label:'Phone', code:left.issue(),
    collaborate:true });
  const client = await hub.mobilePair(left.id, material.code);
  await assert.rejects(hub.mobilePair(left.id, material.code));
  assert.equal(hub.mobileAuth(right.id, client.token), null);
  const bound = hub.mobileAuth(left.id, client.token);
  left.grant('fnOS-mobile-' + client.clientId);
  const mobileCreate = await hub.command('mobile:' + client.clientId, left.id,
    { ...row, action:'create', operationId:makeUuid7() });
  assert.equal(mobileCreate.status, 200);
  const collabPath = '../hub/v1/' + left.id + '/v1/collaboration';
  const requestCollab = payload => upstream(listener, collabPath, { grant:client, payload });
  const task = mobileCreate.body.target;
  const link = { dataset:randomUUID(), owner:randomUUID(), task:randomUUID(), occurrence:null };
  const forged = await requestCollab({ action:'saveTodo', id:task, revision:0, link });
  assert.notEqual(forged.status, 200);
  hub.validateTodo = async input => assert.deepEqual(input, link);
  const linked = await requestCollab({ action:'saveTodo', id:task, revision:0, link });
  assert.deepEqual(linked.body, { revision:1, link });
  const unlinked = await requestCollab({ action:'saveTodo', id:task, revision:1, link:null });
  assert.deepEqual(unlinked.body, { revision:2, link:null });
  const stale = await requestCollab({ action:'saveTodo', id:task, revision:1, link });
  assert.deepEqual(stale.body, { conflict:true, revision:2, link:null });
  const { body } = await upstream(left, 'snapshot', { grant:bound.client.grant });
  const url = new URL(material.url + '/v1/events');
  url.protocol = 'wss:';
  url.search = new URLSearchParams({ epoch:body.epoch, cursor:body.cursor });
  const socket = new WebSocket(url, { ca:left.cert, headers:{ Authorization:'Bearer ' + client.token } });
  const [frame] = await once(socket, 'message');
  assert.equal(JSON.parse(frame).hostId, left.id);
  const closed = once(socket, 'close');
  await hub.admin('1', { mode:'mobileRevoke', host:left.id, client:client.clientId });
  assert.equal((await closed)[0], 4401);

  await hub.admin('1', { mode:'enableIpcObservation', host:left.id, enabled:true });
  await hub.admin('1', { mode:'bindIpc', host:left.id, code:left.issue() });
  left.grant('fnOS-CLI-MCP');
  const store = await new Store(join(root, 'service')).init();
  const agents = await AgentService.open({ store, hub, catalog:() => { throw new Error('AI touched Writer'); } });
  const input = { ...row, host:left.id };
  const originalOperationId = Date.now() + '-' + randomUUID();
  const req = { operation:'ai.tasks.create', input, operationId:originalOperationId };
  assert.equal((await agents.execute(req, 'mcp')).error.code, 'PERMISSION');
  await agents.admin({ action:'permissions', permissions:['ai-control'] }, '1', true);
  assert.equal((await agents.execute(req, 'mcp')).error.code, 'APPROVAL');
  const request = await agents.execute({ operation:'ai.approvals.request', input:{
    operation:req.operation, input, targetOperationId:originalOperationId,
  }, operationId:Date.now() + '-' + randomUUID() }, 'mcp');
  assert.ok(request.ok, JSON.stringify(request));
  await assert.rejects(agents.admin({ action:'approve', id:request.data.approvalId }, '1'));
  await agents.admin({ action:'approve', id:request.data.approvalId }, '1', true);
  const sent = await agents.execute({ ...req, approvalId:request.data.approvalId }, 'mcp');
  assert.ok(sent.ok, JSON.stringify(sent));
  const replay = await agents.execute(req, 'cli');
  assert.deepEqual(replay, sent);
  const remote = await agents.execute({ operation:'ai.receipts.get', input:{ host:left.id, originalOperationId } }, 'cli');
  assert.equal(remote.data.target, sent.data.bridgeReceipt.target);
  await assert.rejects(hub.command(IPC_PRINCIPAL, left.id,
    { action:'decide', operationId:makeUuid7(), task:receipt.body.target, approve:true }), /未授权/);

  for (let i = 0; i < 34; i++) {
    const input = { ...creation, operationId:makeUuid7(), title:'Archive capacity ' + i };
    const created = await workflows.create('1', input);
    await workflows.modify('1', { workflow:created.id, action:'cancel' });
    await workflows.modify('1', { workflow:created.id, action:'archive' });
    assert.equal((await workflows.create('1', input)).id, created.id);
  }
  assert.equal(workflows.list('1').capacity.active, 0);
  assert.ok((await workflows.history('1')).next);

  const closeRight = once(right.serve, 'exit');
  right.serve.kill();
  await closeRight;
  right.rotate();
  const moved = await host('right', port + 3);
  assert.equal(moved.id, right.id);
  assert.notEqual(moved.pin, right.pin);
  await hub.admin('1', { ...moved, mode:'updateHost', host:right.id, label:'Rotated right' });
  const rightReceipt = await hub.call('1', { host:right.id, view:'receipt', id:finished.steps[1].operationId });
  assert.equal(rightReceipt.body.target, finished.steps[1].taskId);

  const stamp = (Date.now() - 4 * 86_400_000).toString(16).padStart(12, '0');
  const expired = stamp.slice(0,8) + '-' + stamp.slice(8) + '-7' + randomUUID().slice(15);
  const now = Date.now;
  try {
    Date.now = () => now() + 4 * 86_400_000;
    await hub.admin('1', { mode:'compactJournal' });
  } finally {
    Date.now = now;
  }
  assert.equal(hub.state.operations[command.operationId], undefined);
  assert.equal((await hub.operation(command.operationId)).hostId, left.id);
  const coldReplay = await hub.command('1', left.id, command);
  assert.equal(coldReplay.body.target, receipt.body.target);
  const expiredResult = await hub.command('1', left.id, { ...command, operationId:expired });
  assert.equal(expiredResult.status, 410);
  assert.equal(expiredResult.body.admission, undefined);
  assert.equal(hub.state.operations[expired], undefined);
  await assert.rejects(workflows.create('1', { ...creation, operationId:expired }), /接收窗口/);
});
