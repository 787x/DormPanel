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
import { Client } from '@modelcontextprotocol/client';
import { StdioClientTransport } from '@modelcontextprotocol/client/stdio';
import { productivityFixture } from '../test-fixtures/productivity-fixture.mjs';
import { webTodo } from '../src/agent-collaboration.mjs';
import { AgentHub, IPC_PRINCIPAL, upstream } from '../src/agent-hub.mjs';
import { startHubListener } from '../src/agent-hub-listener.mjs';
import { AgentWorkflows } from '../src/agent-workflows.mjs';
import { HubObservation } from '../src/agent-hub-observation.mjs';
import { AgentService } from '../src/agent-service.mjs';
import { Store } from '../src/store.mjs';
import { isNewReceipt, receiptCanArchive, receiptEvidence } from '../web/agent-receipts.js';

const lan = process.env.BRIDGE_TEST_LAN;
const python = process.env.BRIDGE_TEST_PYTHON;
const bridge = fileURLToPath(new URL('../../agent-bridge/', import.meta.url));
const fnos = fileURLToPath(new URL('../', import.meta.url));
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

async function bridgeFixture(t) {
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
    return { ...host, dir, label, serve, rotate:() => execute('--rotate-cert'), issue:() => execute('--issue'), grant:client => execute('--grant', client), revoke:client => execute('--revoke-client', client), emit:kind => execute('--emit', kind), closeUnknown:(owner, op) => execute('--close-unknown', owner, op) };
  }
  return { root, host };
}

test('a refusal needs attempt evidence to archive and cannot supersede a Bridge receipt', () => {
  const refusal = receiptEvidence('interrupt', { state:'notAccepted' });
  assert.equal(refusal.settled, false);
  assert.equal(isNewReceipt({ receiptState:'accepted' }, refusal), false);
  const legacy = { phase:'dispatching', receiptState:'notAccepted', receiptOutcome:'notAccepted', settled:true };
  assert.equal(receiptCanArchive(legacy), false);
  const qualified = { ...legacy, dispatchAttempt:'latest', receiptAttempt:'latest' };
  assert.equal(receiptCanArchive(qualified), true);
  assert.equal(receiptCanArchive({ ...qualified, dispatchAttempt:'next' }), false);
  assert.equal(receiptCanArchive({ ...qualified, priorDispatchUnconfirmed:true }), false);
});

test('real admission retry protects the original route before POST and across a lost response', {
  skip:!(lan && python), timeout:65_000,
}, async t => {
  const { root, host } = await bridgeFixture(t);
  const source = await host('retry-admission', Number(process.env.BRIDGE_TEST_PORT ?? 27715) + 12);
  const data = join(root, 'retry-hub');
  let hub = await AgentHub.open(data);
  await hub.admin('1', { mode:'configure', enabled:true });
  await hub.admin('1', { ...source, mode:'add', host:source.id, code:source.issue() });
  await hub.admin('1', { mode:'bind', host:source.id, code:source.issue() });
  const grant = hub.grant(hub.state.hosts[source.id], '1');
  const binding = hub.binding('1', source.id);
  source.grant(grant.clientId);
  const send = payload => hub.command('1', source.id, payload, undefined, binding);
  const read = (view, id) => hub.call('1', { host:source.id, view, id, binding });
  const touch = name => writeFile(join(source.dir, name), '');
  const waitFor = name => until(async () => (await readFile(join(source.dir, name))) !== null);
  const sendCount = async id => (await readFile(join(source.dir, 'http-interrupts'), 'utf8'))
    .split(/\r?\n/).filter(line => line === id).length;
  const compact = async () => {
    const now = Date.now;
    try {
      Date.now = () => now() + 35 * 86_400_000;
      hub.archiveBucketLimit = 0;
      await hub.admin('1', { mode:'compactJournal' });
    } finally { Date.now = now; }
  };
  const create = { operationId:makeUuid7(), action:'create', title:'Interrupt retry admission',
    prompt:'Deterministic admission fixture', workspace:'fixture', provider:'codex' };
  const created = (await send(create)).body;
  assert.equal(created.state, 'received');
  assert.equal((await send(create)).body.target, created.target);
  assert.equal(hub.state.operations[create.operationId].receiptState, 'received');
  assert.equal((await read('queue')).body.items.filter(task => task.title === create.title).length, 1);
  await until(async () => (await read('task', created.target)).body.state === 'running');

  const command = () => ({ operationId:makeUuid7(), action:'interrupt', task:created.target });
  const refused = command(), legacy = command(), retry = command(), lostCheckpoint = command();
  for (const input of [refused, refused, legacy]) assert.equal((await send(input)).body.admission, 'notAccepted');
  const lastRefusal = hub.state.operations[refused.operationId];
  assert.equal(lastRefusal.receiptAttempt, lastRefusal.dispatchAttempt);
  assert.equal(receiptCanArchive(lastRefusal), true);
  const oldRow = { ...hub.state.operations[legacy.operationId] };
  delete oldRow.dispatchAttempt;
  delete oldRow.receiptAttempt;
  await hub.persist({ ...hub.state, operations:{ ...hub.state.operations, [legacy.operationId]:oldRow } });

  const initialPersist = hub.persist.bind(hub);
  hub.persist = async state => {
    if (state.operations[lostCheckpoint.operationId]?.receiptState === 'notAccepted')
      throw new Error('first refusal could not be saved');
    return initialPersist(state);
  };
  try {
    assert.equal((await send(lostCheckpoint)).body.admission, 'notAccepted');
    assert.equal(hub.state.operations[lostCheckpoint.operationId].receiptState, undefined);
  } finally { hub.persist = initialPersist; }
  assert.equal((await send(lostCheckpoint)).body.admission, 'notAccepted');
  const unconfirmed = hub.state.operations[lostCheckpoint.operationId];
  assert.equal(unconfirmed.receiptAttempt, unconfirmed.dispatchAttempt);
  assert.equal(unconfirmed.priorDispatchUnconfirmed, true);
  assert.equal(receiptCanArchive(unconfirmed), false);

  const checkpoint = Promise.withResolvers(), resume = Promise.withResolvers();
  const record = AgentHub.prototype.recordReceipt;
  hub.recordReceipt = async function (...args) {
    if (args[3] === retry.operationId && args[4].body.admission === 'notAccepted') {
      checkpoint.resolve(args);
      await resume.promise;
    }
    return record.apply(this, args);
  };
  const first = send(retry);
  const delayed = await checkpoint.promise;
  try {
    const joined = send(retry);
    await hub.change(() => {});
    assert.equal(await sendCount(retry.operationId), 1);
    resume.resolve();
    assert.deepEqual(await joined, await first);
  } finally { resume.resolve(); }
  const prior = hub.state.operations[retry.operationId];
  assert.equal(prior.receiptState, 'notAccepted');
  assert.equal(receiptCanArchive(prior), true);
  hub.recordReceipt = record;

  await touch('allow-interrupt');
  await waitFor('interrupt-ready');
  const persist = hub.persist.bind(hub);
  hub.persist = async state => {
    if (state.operations[retry.operationId].dispatchAttempt !== prior.dispatchAttempt)
      throw new Error('retry intent write failed');
    return persist(state);
  };
  try {
    await assert.rejects(send(retry), /retry intent write failed/);
    assert.equal(await sendCount(retry.operationId), 1);
    assert.equal((await read('receipt', retry.operationId)).status, 404);
  } finally { hub.persist = persist; }

  await touch('hold-interrupt-response');
  const retried = send(retry);
  try {
    await waitFor('retry-arrived');
    const pending = (await hub.store.read('hub.json')).operations[retry.operationId];
    assert.notEqual(pending.dispatchAttempt, prior.dispatchAttempt);
    for (const key of ['owner','hostId','clientId','action','fingerprint']) assert.equal(pending[key], prior[key]);
    assert.equal(pending.receiptState, null);
    assert.equal(receiptCanArchive(pending), false);
    await record.apply(hub, delayed);
    assert.equal(hub.state.operations[retry.operationId].receiptState, null);
    await compact();
    assert.ok(hub.state.operations[retry.operationId]);
    assert.ok(await hub.operation(legacy.operationId));
    assert.ok(await hub.operation(lostCheckpoint.operationId));
    assert.equal(await hub.operation(refused.operationId), undefined);
    await touch('allow-retry-dispatch');
    await waitFor('retry-admitted');
  } finally {
    await touch('allow-retry-dispatch');
    await touch('lose-retry-response');
  }
  assert.equal((await retried).status, 503);
  assert.equal(await sendCount(retry.operationId), 2);
  hub = await AgentHub.open(data);
  await compact();
  assert.equal(hub.state.operations[retry.operationId].receiptState, null);
  const accepted = await read('receipt', retry.operationId);
  assert.equal(accepted.body.operationId, retry.operationId);
  assert.equal(accepted.body.state, 'accepted');
  await record.apply(hub, delayed);
  assert.equal(hub.state.operations[retry.operationId].receiptState, 'accepted');
  assert.equal(receiptCanArchive(hub.state.operations[retry.operationId]), false);
  assert.equal(hub.grant(hub.state.hosts[source.id], '1').clientId, grant.clientId);
  assert.equal((await send(retry)).body.state, 'accepted');
  assert.equal(await sendCount(retry.operationId), 2);
  assert.equal((await readFile(join(source.dir, 'provider-interrupts'), 'utf8')).trim(), 'interrupt');
  await touch('release-' + created.target);
  await until(async () => (await read('receipt', retry.operationId)).body.state === 'observed');
  await compact();
  assert.equal(await hub.operation(retry.operationId), undefined);
  assert.equal((await send(retry)).body.detail, 'hub_window_closed');
  assert.equal(await sendCount(retry.operationId), 2);
});

test('Bridge target restrictions and Hub route with independent principals, durable receipts and a real two-host DAG', {
  skip: !(lan && python), timeout:115_000,
}, async t => {
  const { root, host } = await bridgeFixture(t);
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
  assert.equal(hub.state.operations[command.operationId].settled, undefined);
  const write = hub.store.save.bind(hub.store);
  const viewReceipt = { host:left.id, view:'receipt', id:command.operationId };
  hub.store.save = async (name, value) => {
    if (name === 'hub.json' && value.operations[command.operationId]?.settled) throw new Error('checkpoint failed');
    await write(name, value);
  };
  assert.ok((await hub.call('1', viewReceipt)).body.target);
  assert.equal(hub.state.operations[command.operationId].settled, undefined);
  hub.store.save = write;
  const receipt = await hub.call('1', { host:left.id, view:'receipt', id:command.operationId });
  assert.ok(receipt.body.target);
  assert.equal(hub.state.operations[command.operationId].settled, true);
  hub = await AgentHub.open(data);
  assert.equal(hub.state.operations[command.operationId].settled, true);
  assert.equal((await hub.call('1', viewReceipt)).body.target, receipt.body.target);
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

  const oldWebGrant = hub.grant(hub.state.hosts[left.id], '2');
  const oldWebBinding = hub.binding('2', left.id);
  const lateCommand = { ...command, operationId:makeUuid7(), title:'Late authorization fixture' };
  const late = hub.command('2', left.id, lateCommand, undefined, oldWebBinding);
  await until(() => readFile(join(left.dir, 'late-receipt-ready')).then(() => true));
  const audited = await hub.call('2', { host:left.id, view:'receipt', id:lateCommand.operationId, binding:oldWebBinding });
  assert.ok(audited.body.target);
  await hub.admin('2', { mode:'bind', host:left.id, code:left.issue() });
  left.grant(hub.grant(hub.state.hosts[left.id], '2').clientId);
  await writeFile(join(left.dir, 'late-receipt-release'), '');
  assert.equal((await late).body.detail, 'bridge_outcome_unknown');
  assert.equal(hub.state.operations[lateCommand.operationId].clientId, oldWebGrant.clientId);
  assert.equal(hub.state.operations[lateCommand.operationId].settled, true);
  await assert.rejects(hub.call('2', { host:left.id, view:'receipt', id:lateCommand.operationId }));
  await assert.rejects(hub.command('2', left.id, lateCommand, undefined, hub.binding('2', left.id)));
  const oldQueue = await upstream(left, 'control/tasks', { grant:oldWebGrant });
  assert.deepEqual(oldQueue.body.items.filter(row => row.title === lateCommand.title).map(row => row.id), [audited.body.target]);

  let workflows = new AgentWorkflows(hub);
  const row = { workspace:'fixture', provider:'codex', title:'Fixture workflow', prompt:'Test' };
  const creation = { operationId:makeUuid7(), title:'Two hosts', steps:[
    { ...row, host:left.id, after:[], acceptance:true },
    { ...row, host:right.id, after:[0] },
  ] };
  await hub.admin('2', { mode:'bind', host:right.id, code:right.issue() });
  right.grant(hub.grant(hub.state.hosts[right.id], '2').clientId);
  const expected = Object.fromEntries([left,right].map(host => [host.id, hub.binding('2', host.id)]));
  const call = hub.call.bind(hub);
  hub.call = async (owner, request) => {
    const result = await call(owner, request);
    if (owner === '2' && request.host === right.id && request.view === 'control') {
      hub.call = call;
      await hub.admin('2', { mode:'bind', host:right.id, code:right.issue() });
      right.grant(hub.grant(hub.state.hosts[right.id], '2').clientId);
    }
    return result;
  };
  await assert.rejects(workflows.create('2', { ...creation, mode:'workflowCreate', bindings:expected }), /授权已变化/);
  assert.equal(workflows.list('2').items.length, 0);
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
  const saveArchive = hub.store.save.bind(hub.store);
  hub.store.save = async (name, value) => {
    if (name === 'workflow-' + flow.id + '.json') throw new Error('archive interrupted');
    await saveArchive(name, value);
  };
  await assert.rejects(workflows.modify('1', { workflow:flow.id, action:'archive' }), /archive interrupted/);
  assert.equal((await workflows.get('1', flow.id)).state, 'complete');
  hub.store.save = saveArchive;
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
  hub.validateTodo = async () => { throw new Error('Todo no longer exists'); };
  const unlinked = await requestCollab({ action:'saveTodo', id:task, revision:1, link:null });
  assert.deepEqual(unlinked.body, { revision:2, link:null });
  const stale = await requestCollab({ action:'saveTodo', id:task, revision:1, link });
  assert.deepEqual(stale.body, { conflict:true, revision:2, link:null });
  const adminScope = { mode:'clearTodoReference', host:left.id, id:task, revision:2, confirm:true };
  await assert.rejects(webTodo(hub, '2', { ...adminScope, revision:0 }), /没有可解除/);
  assert.deepEqual(await webTodo(hub, '1', adminScope), { revision:2, link:null });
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

  const cleanup = { host:left.id, id:receipt.body.target, binding:hub.binding('1', left.id) };
  const savedReference = await webTodo(hub, '1', { ...cleanup, mode:'saveSharedTodo', revision:0, link }, async () => {});
  assert.equal(savedReference.revision, 1);
  await hub.admin('1', { mode:'enable', host:left.id, enabled:false });
  assert.equal((await webTodo(hub, '1', { ...cleanup, mode:'listTodoReferences' })).items.length, 1);
  assert.equal((await webTodo(hub, '2', { ...cleanup, mode:'listTodoReferences' })).items.length, 0);
  assert.deepEqual(await webTodo(hub, '1', { ...cleanup, mode:'clearTodoReference', revision:1, confirm:true }), { revision:2, link:null });
  await hub.admin('1', { mode:'enable', host:left.id, enabled:true });

  const business = await productivityFixture(t);
  const validate = (link, context) => business.app.hub.validateTodo(link, context);
  const cases = [
    ['task deletion', async ({ id }) => business.edit('todo.deleteTask', { id })],
    ['list deletion', async ({ id, listId }) => business.edit('todo.deleteList', { id:listId, taskIds:[id] })],
    ['advance occurrence', async ({ id }) => business.edit('todo.setCompleted', { id, completed:true, occurrence:0 })],
    ['switch dataset', async () => { await business.createWorkspace('Another isolated workspace'); return { status:200 }; }],
  ];
  for (const [label, expire] of cases) {
    const listId = randomUUID(), id = randomUUID();
    assert.equal((await business.edit('todo.createList', { id:listId, name:label })).status, 200);
    const repeat = label === 'advance occurrence';
    const plan = repeat ? { anchor:{ date:'2026-12-10', time:null, offset:null }, repeat:'DAILY',
      priority:'NORMAL', rule:{ interval:1, weekdays:0, monthEnd:false, until:null, count:null, zone:null } } : undefined;
    const todo = await business.edit('todo.createTask', { id, listId, text:label, ...(plan && { plan }) });
    assert.equal(todo.status, 200, JSON.stringify(todo.data));
    const link = { dataset:business.ctx().datasetId, owner:listId, task:id, occurrence:repeat ? 0 : null };
    const prior = await webTodo(hub, '1', { ...cleanup, mode:'sharedTodo' });
    const published = await webTodo(hub, '1', { ...cleanup, mode:'saveSharedTodo', revision:prior.revision, link },
      candidate => validate(candidate, business.ctx()));
    assert.equal(published.revision, prior.revision + 1);
    const changed = await expire({ id, listId });
    assert.equal(changed.status, 200, label + ': ' + JSON.stringify(changed.data));
    const snapshot = await business.read('todo.lists');
    const removed = await webTodo(hub, '1', { ...cleanup, mode:'saveSharedTodo', revision:published.revision, link:null },
      candidate => validate(candidate, business.ctx()));
    assert.equal(removed.revision, published.revision + 1);
    assert.deepEqual((await business.read('todo.lists')).data, snapshot.data);
    const stale = await webTodo(hub, '1', { ...cleanup, mode:'saveSharedTodo', revision:published.revision, link }, async () => {
      throw new Error('stale revision should be rejected before touching the writer');
    });
    assert.deepEqual(stale, { conflict:true, ...removed });
  }

  await hub.admin('1', { mode:'enableIpcObservation', host:left.id, enabled:true });
  await hub.admin('1', { mode:'bindIpc', host:left.id, code:left.issue() });
  left.grant('fnOS-CLI-MCP');
  const store = await new Store(join(root, 'service')).init();
  const agents = await AgentService.open({ store, hub, workflows, catalog:() => { throw new Error('AI touched Writer'); } });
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

  const socketPath = process.platform === 'win32' ? '\\\\.\\pipe\\dp-hub-ipc-' + randomUUID() : join(root, 'agent.sock');
  const ipc = agents.createServer();
  await new Promise(resolve => ipc.listen(socketPath, resolve));
  const env = { ...process.env, DORMPANEL_AGENT_SOCKET:socketPath };
  const mcp = new Client({ name:'hub-workflow-test', version:'1' });
  await mcp.connect(new StdioClientTransport({ command:process.execPath, args:['src/mcp.mjs'], cwd:fnos, env, stderr:'pipe' }));
  t.after(async () => { await mcp.close(); await new Promise(resolve => ipc.close(resolve)); });
  const cli = async (name, input) => {
    const child = spawn(process.execPath, ['src/cli.mjs', name, '--json'], { cwd:fnos, env });
    const closed = once(child, 'close');
    let output = '';
    child.stdout.setEncoding('utf8').on('data', chunk => { output += chunk; });
    child.stdin.end(JSON.stringify(input));
    await closed;
    return JSON.parse(output);
  };
  const mcpTool = async (name, args) => (await mcp.callTool({ name, arguments:args })).structuredContent;
  assert.ok((await mcp.listTools()).tools.some(row => row.name === 'ai_workflows_get'));
  const propose = async (operation, input) => {
    const operationId = Date.now() + '-' + randomUUID();
    const request = await mcpTool('ai_approvals_request', { operation, input, targetOperationId:operationId,
      operationId:Date.now() + '-' + randomUUID() });
    assert.ok(request.ok, JSON.stringify(request));
    return { operationId, approvalId:request.data.approvalId };
  };
  const bind = async host => {
    await hub.admin('1', { mode:'bindIpc', host:host.id, code:host.issue() });
    host.grant(hub.grant(hub.state.hosts[host.id], IPC_PRINCIPAL).clientId);
  };
  await hub.admin('1', { mode:'enableIpcObservation', host:right.id, enabled:true });
  await bind(right);

  const old = await propose('ai.tasks.create', { ...input, title:'Stale approval fixture' });
  await bind(left);
  await assert.rejects(agents.admin({ action:'approve', id:old.approvalId }, '1', true), /STALE/);
  const approved = await propose('ai.tasks.create', { ...input, title:'Consumed approval fixture' });
  await agents.admin({ action:'approve', id:approved.approvalId }, '1', true);
  const writeIntent = agents.save.bind(agents);
  agents.save = async () => {
    await writeIntent();
    if (agents.state.receipts.some(row => row.operationId === approved.operationId && !row.result)) {
      agents.save = writeIntent;
      await bind(left);
    }
  };
  const stopped = await mcpTool('ai_tasks_create', { ...input, title:'Consumed approval fixture', ...approved });
  assert.equal(stopped.ok, false);
  assert.ok(agents.state.receipts.find(row => row.operationId === approved.operationId).upstream);
  assert.equal(hub.state.operations[agents.bridgeId(approved.operationId)], undefined);
  const currentQueue = await hub.call(IPC_PRINCIPAL, { host:left.id, view:'queue' });
  assert.ok(currentQueue.body.items.every(row => row.title !== 'Consumed approval fixture'));

  const workflowInput = { title:'IPC workflow', steps:creation.steps.map(step => ({ ...step, acceptance:false })) };
  const staleWorkflow = await propose('ai.workflows.create', workflowInput);
  await agents.admin({ action:'approve', id:staleWorkflow.approvalId }, '1', true);
  await bind(right);
  assert.equal((await mcpTool('ai_workflows_create', { ...workflowInput, ...staleWorkflow })).error.code, 'STALE');

  const validWorkflow = await propose('ai.workflows.create', workflowInput);
  await agents.admin({ action:'approve', id:validWorkflow.approvalId }, '1', true);
  const ipcFlow = await mcpTool('ai_workflows_create', { ...workflowInput, ...validWorkflow });
  assert.ok(ipcFlow.ok, JSON.stringify(ipcFlow));
  const workflow = ipcFlow.data.id;
  assert.match(workflow, /^[0-9a-f]{64}$/);
  assert.equal((await cli('ai.workflows.get', { workflow })).data.id, workflow);
  assert.equal(await workflows.get('1', workflow), null);
  workflows.ipcAllowed = () => agents.state.permissions.includes('ai-control');
  await until(async () => {
    await workflows.tick();
    return (await workflows.get(IPC_PRINCIPAL, workflow))?.state === 'complete';
  });
  await workflows.modify(IPC_PRINCIPAL, { workflow, action:'archive' });
  assert.equal((await mcpTool('ai_workflows_get', { workflow })).data.id, workflow);
  const legacyWorkflow = randomUUID();
  await hub.persist({ ...hub.state, workflowArchive:{ ...hub.state.workflowArchive,
    [legacyWorkflow]:{ ...ipcFlow.data, id:legacyWorkflow, owner:IPC_PRINCIPAL, archivedAt:Date.now() } } });
  assert.equal((await cli('ai.workflows.get', { workflow:legacyWorkflow })).data.id, legacyWorkflow);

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
  const active = await workflows.create('1', { ...creation, operationId:makeUuid7() });
  const protectedId = makeUuid7();
  await hub.persist({ ...hub.state, operations:{ ...hub.state.operations,
    [protectedId]:{ phase:'dispatching', receiptState:'unknown', settled:false } } });
  workflows.historyLimit = 2;
  hub.archiveBucketLimit = 1;
  try {
    Date.now = () => now() + 35 * 86_400_000;
    await workflows.compact();
    await hub.admin('1', { mode:'compactJournal' });
  } finally {
    Date.now = now;
  }
  assert.equal(await workflows.get('1', flow.id), null);
  assert.equal((await workflows.get('1', active.id)).id, active.id);
  assert.ok(hub.state.operations[protectedId]);
  assert.equal(await hub.operation(command.operationId), undefined);
  assert.equal((await hub.call('1', viewReceipt)).body.detail, 'hub_receipt_history_unavailable');
  assert.equal((await hub.command('1', left.id, command)).status, 410);
  await assert.rejects(workflows.create('1', creation), /接收窗口/);
});

test('real interrupt, expiry and parked workflow evidence protect the original routes', {
  skip:!(lan && python), timeout:75_000,
}, async t => {
  const { root, host } = await bridgeFixture(t);
  const bridge = await host('lifecycle', Number(process.env.BRIDGE_TEST_PORT ?? 27715) + 10);
  const data = join(root, 'lifecycle-hub');
  let hub = await AgentHub.open(data);
  await hub.admin('1', { mode:'configure', enabled:true });
  await hub.admin('1', { ...bridge, mode:'add', host:bridge.id, code:bridge.issue() });
  await hub.admin('1', { mode:'bind', host:bridge.id, code:bridge.issue() });
  bridge.grant(hub.grant(hub.state.hosts[bridge.id], '1').clientId);
  const row = { workspace:'fixture', provider:'codex', prompt:'Fixture lifecycle' };
  const send = command => hub.command('1', bridge.id, { operationId:makeUuid7(), ...command });
  const read = (view, id) => hub.call('1', { host:bridge.id, view, id });
  const run = async (title, workspace = row.workspace) => {
    const reply = await send({ ...row, workspace, action:'create', title });
    assert.equal(reply.body.state, 'received', JSON.stringify(reply));
    return reply.body.target;
  };
  const pending = [];
  for (const outcome of ['unknown','observed']) {
    const task = await run('Interrupt ' + outcome, outcome === 'unknown' ? 'fixture' : 'fixture-observed');
    await until(async () => (await read('task', task)).body.state === 'running');
    const result = await send({ action:'interrupt', task });
    assert.equal(result.body.state, 'accepted', JSON.stringify(result));
    assert.equal(hub.state.operations[result.body.operationId].settled, false);
    pending.push({ task, outcome, id:result.body.operationId });
  }
  // Emulate an upgraded v2 entry with the old incorrect settled flag.
  const legacy = hub.state.operations[pending[0].id];
  await hub.persist({ ...hub.state, operations:{ ...hub.state.operations,
    [pending[0].id]:{ ...legacy, settled:true, receiptOutcome:undefined, receiptUpdated:undefined } } });
  const expiryTask = await run('Expiry fixture node', 'fixture-expiry');
  const request = await until(async () => (await read('task', expiryTask)).body.requests?.[0]);
  const outdated = { action:'decide', task:expiryTask, request:request.id, fingerprint:request.fingerprint, approve:false };
  const expiry = await send(outdated);
  const expiryId = expiry.body.operationId;
  const expired = await until(async () => {
    const result = await read('receipt', expiryId);
    return result.body.state === 'expired' && result;
  });
  assert.equal(hub.state.operations[expiryId].settled, true);
  assert.equal((await send({ ...outdated, operationId:expiryId })).body.state, 'expired');
  assert.notEqual((await send(outdated)).status, 200);

  let workflows = new AgentWorkflows(hub);
  const input = { title:'Parked lifecycle', operationId:makeUuid7(), steps:[
    { ...row, workspace:'fixture-park', host:bridge.id, title:'Parked pending', after:[] },
    { ...row, host:bridge.id, title:'Must stay cancelled', after:[0] },
  ] };
  const flow = await workflows.create('1', input);
  await workflows.tick();
  const unknown = (await workflows.get('1', flow.id)).steps[0];
  assert.equal(unknown.state, 'unknown');
  await workflows.modify('1', { workflow:flow.id, action:'cancel' });
  await workflows.modify('1', { workflow:flow.id, action:'park' });
  const known = await workflows.reconcileParked('1', flow.id, 0, unknown.operationId);
  assert.equal(known.steps[0].state, 'unknown');
  assert.ok(known.steps[0].taskId);
  assert.deepEqual(hub.state.workflowArchive[flow.id].protectedOperations, [unknown.operationId]);
  await assert.rejects(workflows.reconcileParked('2', flow.id, 0, unknown.operationId));
  await writeFile(join(bridge.dir, 'release-' + known.steps[0].taskId), '');
  await until(async () => (await read('task', known.steps[0].taskId)).body.state === 'succeeded');
  const persistIndex = hub.persist.bind(hub);
  hub.persist = async value => {
    if (value.workflowArchive?.[flow.id]?.unresolved === false) throw new Error('archive index write interrupted');
    return persistIndex(value);
  };
  await assert.rejects(workflows.reconcileParked('1', flow.id, 0, unknown.operationId), /index write interrupted/);
  hub = await AgentHub.open(data);
  workflows = new AgentWorkflows(hub);
  assert.equal((await workflows.get('1', flow.id)).steps[0].state, 'unknown');
  const finished = await workflows.reconcileParked('1', flow.id, 0, unknown.operationId);
  assert.equal(finished.steps[0].state, 'complete');
  assert.equal(finished.steps[1].state, 'cancelled');
  assert.equal(hub.state.workflowArchive[flow.id].protectedOperations, undefined);
  await workflows.tick();
  assert.equal((await read('queue')).body.items.some(task => task.title === 'Must stay cancelled'), false);

  const now = Date.now;
  try {
    Date.now = () => now() + 35 * 86_400_000;
    await hub.admin('1', { mode:'compactJournal' });
    await workflows.compact();
  } finally { Date.now = now; }
  assert.equal(await workflows.get('1', flow.id), null);
  await assert.rejects(workflows.create('1', input), /接收窗口/);
  assert.equal(hub.state.operations[expiryId], undefined);
  for (const { task, id } of pending) {
    assert.ok(await hub.operation(id));
    assert.equal((await read('receipt', id)).body.state, 'accepted');
    await writeFile(join(bridge.dir, 'release-' + task), '');
  }
  for (const { id, outcome } of pending) {
    const result = await until(async () => {
      const receipt = await read('receipt', id);
      return receipt.body.state === outcome && receipt;
    });
    assert.equal(result.body.operationId, id);
    assert.equal(hub.state.operations[id].settled, outcome === 'observed');
  }
  hub = await AgentHub.open(data);
  assert.equal(hub.state.operations[pending[0].id].receiptState, 'unknown');
  bridge.closeUnknown(hub.grant(hub.state.hosts[bridge.id], '1').clientId, pending[0].id);
  const closedReceipt = await read('receipt', pending[0].id);
  assert.equal(closedReceipt.body.reason, 'operator_closed_unknown');
  assert.equal(hub.state.operations[pending[0].id].receiptOutcome, 'operatorClosed');
  assert.equal(hub.state.operations[pending[0].id].settled, false);
  hub.archiveBucketLimit = 0;
  try {
    Date.now = () => now() + 35 * 86_400_000;
    await hub.admin('1', { mode:'compactJournal' });
  } finally { Date.now = now; }
  assert.ok(await hub.operation(pending[0].id));
  assert.equal(await hub.operation(pending[1].id), undefined);
  assert.equal((await read('receipt', pending[1].id)).body.detail, 'hub_receipt_history_unavailable');
});

test('real observation revocation suppresses cached authority even when invalidation cannot be persisted', {
  skip:!(lan && python), timeout:70_000,
}, async t => {
  const { root, host } = await bridgeFixture(t);
  const port = Number(process.env.BRIDGE_TEST_PORT ?? 27715) + 11;
  let bridge = await host('observation', port);
  const data = join(root, 'observation-hub');
  let hub = await AgentHub.open(data);
  await hub.admin('1', { mode:'configure', enabled:true });
  await hub.admin('1', { ...bridge, mode:'add', host:bridge.id, code:bridge.issue() });
  await hub.admin('1', { mode:'bind', host:bridge.id, code:bridge.issue() });
  bridge.grant(hub.grant(hub.state.hosts[bridge.id], '1').clientId);
  const originalBinding = hub.binding('1', bridge.id);
  let observation = new HubObservation(hub);
  observation.start();
  t.after(() => observation.stop());
  bridge.emit('start');
  await until(() => hub.observed.get(bridge.id)?.snapshot?.tasks.length);
  const cache = 'state-' + Buffer.from(bridge.id).toString('base64url') + '.json';
  await until(async () => (await hub.store.read(cache))?.snapshot);
  const stopped = once(bridge.serve, 'exit');
  bridge.serve.kill();
  await stopped;
  await until(() => hub.observed.get(bridge.id)?.status === 'offline');
  assert.ok(hub.observed.get(bridge.id).snapshot.tasks.length);
  bridge = await host('observation', port);
  await until(() => hub.observed.get(bridge.id)?.current);

  const oldGrant = hub.state.hosts[bridge.id].observe;
  const readSnapshot = observation.snapshot.bind(observation);
  const deferredSnapshot = Promise.withResolvers();
  const releaseSnapshot = Promise.withResolvers();
  t.after(() => releaseSnapshot.resolve());
  observation.snapshot = async source => {
    const body = await readSnapshot(source);
    deferredSnapshot.resolve(body);
    await releaseSnapshot.promise;
    return body;
  };
  bridge.emit('wait');
  assert.ok((await deferredSnapshot.promise).tasks.length);
  const write = hub.store.save.bind(hub.store);
  hub.store.save = async (name, value) => {
    if (value.hosts?.[bridge.id]?.observationRevoked || name === cache) throw new Error('invalidation storage unavailable');
    await write(name, value);
  };
  const route = new URL('/v1/events', bridge.url);
  route.protocol = 'wss:';
  const snapshot = (await upstream(bridge, 'snapshot', { grant:oldGrant })).body;
  route.search = new URLSearchParams({ epoch:snapshot.epoch, cursor:snapshot.cursor });
  const stream = new WebSocket(route, { ca:bridge.cert, headers:{ Authorization:'Bearer ' + oldGrant.token } });
  await once(stream, 'message');
  const closed = once(stream, 'close');
  bridge.revoke(oldGrant.clientId);
  assert.equal((await closed)[0], 4401);
  assert.equal((await upstream(bridge, 'snapshot', { grant:oldGrant })).status, 401);
  await until(() => hub.observed.get(bridge.id)?.status === 'authorization_revoked');
  releaseSnapshot.resolve();
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(hub.observed.get(bridge.id).snapshot, undefined);
  assert.ok((await hub.store.read(cache)).snapshot);
  observation.stop();
  hub = await AgentHub.open(data);
  observation = new HubObservation(hub);
  observation.start();
  assert.equal(hub.observed.get(bridge.id)?.snapshot, undefined);
  await until(() => hub.observed.get(bridge.id)?.status === 'authorization_revoked');
  assert.equal(hub.observed.get(bridge.id).snapshot, undefined);
  await hub.admin('1', { mode:'rebindObservation', host:bridge.id, code:bridge.issue() });
  await until(() => hub.observed.get(bridge.id)?.current);
  assert.notEqual(hub.state.hosts[bridge.id].observe.clientId, oldGrant.clientId);
  assert.equal(hub.binding('1', bridge.id), originalBinding);
  assert.equal((await hub.call('1', { host:bridge.id, view:'control' })).status, 200);
});
