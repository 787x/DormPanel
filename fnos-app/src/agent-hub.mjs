import { isNewReceipt, receiptCanArchive, receiptEvidence } from '../web/agent-receipts.js';
import { readdir } from 'node:fs/promises';
import { createHash, randomBytes, randomUUID, X509Certificate } from 'node:crypto';
import { request } from 'node:https';
import { checkServerIdentity } from 'node:tls';
import { join } from 'node:path';
import { unlink } from 'node:fs/promises';
import { Store } from './store.mjs';
import { ensure } from './protocol.mjs';
import WebSocket from 'ws';

const identity = /^[a-zA-Z0-9_.:-]{1,128}$/;
const operationId = /^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/;
const actions = new Set(['create', 'cancel', 'interrupt', 'verify', 'retry', 'priority', 'steer',
  'decide', 'answer', 'worktreeCreate', 'worktreeRemove']);
const routes = new Map([
  ['snapshot', 'snapshot'], ['history', 'tasks'], ['statistics', 'statistics'], ['control', 'control'],
  ['queue', 'control/tasks'], ['receipts', 'control/receipts'], ['audit', 'control/audit'],
]);
const resourceRoutes = new Map([
  ['task', 'control/tasks'], ['receipt', 'control/receipts'], ['workspace', 'control/workspaces'],
]);
const observation = new Set(['snapshot', 'history', 'statistics']);
const windowMs = 3 * 24 * 60 * 60_000;
const importantActions = new Set(['interrupt', 'cancel', 'decide', 'answer']);
const archiveBucketBytes = 16 * 1024;
const normalJournalLimit = 15_360;
const journalLimit = 16_384;
const issuedAt = id => Number.parseInt(id.slice(0, 8) + id.slice(9, 13), 16);
const archiveName = id => 'operations-' + id.slice(-3) + '.json';
const frameSize = 2 * 1024 * 1024;
const own = (obj, key) => Object.hasOwn(obj, key) ? obj[key] : undefined;
export const IPC_PRINCIPAL = 'agent-package-os';

export function bridgeAddress(value) {
  const url = new URL(value);
  const [a, b] = url.hostname.split('.').map(Number);
  ensure(/^https:\/\/\d{1,3}(?:\.\d{1,3}){3}:\d{1,5}\/?$/.test(value) && url.port &&
    (a === 10 || a === 172 && b >= 16 && b <= 31 || a === 192 && b === 168), 'Bridge 需要明确的私网 IPv4 HTTPS 地址与端口');
  return url.origin;
}

function certIdentity(cert, pin) {
  const certificate = new X509Certificate(cert);
  ensure(certificate.fingerprint256.replaceAll(':', '').toLowerCase() === pin, '证书指纹不匹配');
  return certificate.toString();
}

const digest = value => createHash('sha256').update(value).digest('hex');
function tls(host) {
  return {
    ca: host.cert,
    checkServerIdentity(name, cert) {
      return checkServerIdentity(name, cert) ||
        (cert.fingerprint256?.replaceAll(':', '').toLowerCase() !== host.pin ? new Error('Bridge TLS pin changed') : undefined);
    },
  };
}

export function bridgeStream(host, grant, query) {
  const url = new URL('/v1/events', host.url);
  url.protocol = 'wss:';
  url.search = new URLSearchParams(query);
  return new WebSocket(url, {
    ...tls(host), followRedirects: false, handshakeTimeout: 8_000, maxPayload: 65_536,
    perMessageDeflate: false, headers: { Authorization: 'Bearer ' + grant.token },
  });
}

export function upstream(host, path, { grant, payload, query } = {}) {
  const url = new URL('/v1/' + path, host.url);
  if (query) url.search = new URLSearchParams(query);
  const data = payload === undefined ? undefined : JSON.stringify(payload);
  ensure(data === undefined || Buffer.byteLength(data) <= 64 * 1024, '命令超出大小限制');
  return new Promise((resolve, reject) => {
    const abort = AbortSignal.timeout(8_000);
    const req = request(url, {
      method: data === undefined ? 'GET' : 'POST', agent: false, ...tls(host), signal: abort,
      headers: {
        ...(grant && { Authorization: 'Bearer ' + grant.token }),
        ...(data !== undefined && { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(data) }),
      },
    }, res => {
      let size = 0;
      const chunks = [];
      res.on('error', reject);
      res.on('data', bytes => {
        size += bytes.length;
        if (size > frameSize) req.destroy(new Error('Bridge response too large'));
        else chunks.push(bytes);
      });
      res.on('end', () => {
        try {
          const body = chunks.length ? JSON.parse(Buffer.concat(chunks)) : {};
          resolve({ status: res.statusCode, body });
        } catch (error) { reject(error); }
      });
    });
    req.on('error', reject);
    req.end(data);
  });
}

function canonical(value) {
  if (Array.isArray(value)) return value.map(canonical);
  if (value != null && typeof value === 'object')
    return Object.fromEntries(Object.keys(value).sort().map(key => [key, canonical(value[key])]));
  return value;
}

export function sameObservation(left, right) {
  return left.id === right.id && left.url === right.url && left.pin === right.pin &&
    left.observe?.clientId === right.observe?.clientId;
}

async function verifyBridge(host) {
  const hostname = new URL(host.url).hostname;
  ensure(new X509Certificate(host.cert).checkIP(hostname) === hostname, '证书 IP SAN 不匹配');
  const health = await upstream(host, 'health');
  ensure(health.status === 200 && health.body.version === 1 && health.body.healthy &&
    health.body.hostId === host.id, 'Bridge 身份或协议不匹配');
}

async function pair(host, code, label) {
  ensure(/^[a-zA-Z0-9_-]{24}$/.test(code), '配对码格式错误');
  await verifyBridge(host);
  const { status, body } = await upstream(host, 'pair', { payload: { code, label } });
  ensure(status === 200 && body.version === 1 && body.hostId === host.id &&
    identity.test(body.clientId ?? '') && /^[a-zA-Z0-9_-]{43,128}$/.test(body.token ?? '') &&
    body.scopes?.includes('observe'), 'Bridge 配对失败');
  return { clientId: body.clientId, token: body.token, scopes: body.scopes };
}

export class AgentHub {
  static async open(dataDir) {
    const store = new Store(join(dataDir, 'agent-hub'));
    const state = await store.read('hub.json') ?? { version: 1, enabled: false, hosts: {}, operations: {} };
    ensure(state.version === 1, '未知的 Agent Hub 配置版本');
    return new AgentHub(store, state);
  }

  constructor(store, state) {
    this.store = store;
    this.state = state;
    this.queue = Promise.resolve();
    this.waiting = 0;
    this.observed = new Map();
    this.dispatches = new Map();
    this.archiveBucketLimit = 16;
    this.changed = new Set();
    this.mobileListener = null;
  }

  change(fn) {
    ensure(this.waiting < 8, 'Agent Hub 忙，请稍后重试');
    this.waiting++;
    const next = this.queue.then(fn).finally(() => { this.waiting--; });
    this.queue = next.catch(() => {});
    return next;
  }

  async persist(state) {
    await this.store.save('hub.json', state);
    this.state = state;
    for (const callback of this.changed) callback();
  }

  status(owner) {
    const operations = Object.values(this.state.operations);
    return { version: 1, principal:digest(JSON.stringify(['web', owner])), enabled: this.state.enabled, capacity:{ operations:operations.length, ordinaryLimit:normalJournalLimit,
      limit:journalLimit, archiveBuckets:4096, archiveBucketLimit:this.archiveBucketLimit, archiveBucketBytes, unknown:operations.filter(row => !receiptCanArchive(row)).length,
      closedBefore:this.state.commandClosedBefore ?? 0 }, lan: Boolean(this.mobileListener), hosts: Object.values(this.state.hosts).map(host => ({
      id: host.id, label: host.label, url: host.url, enabled: host.enabled, pin: host.pin,
      observationState:host.enabled && this.state.enabled ?
        this.observed.get(host.id)?.status ?? (host.observationRevoked === host.observe.clientId ? 'authorization_revoked' : 'connecting') : 'disabled',
      controlPaired: !!own(host.grants, owner), controlBinding:this.binding(owner, host.id), ipcObserve: host.ipcObserve === true,
      ipcControlPaired: !!own(host.grants, IPC_PRINCIPAL), lastSynchronizedAt: this.observed.get(host.id)?.time ?? null,
      mobileClients: Object.values(this.state.mobile ?? {}).filter(row => row.hostId === host.id)
        .map(({ id, label, owner, tokenHash }) => ({ id, label, owner, paired: Boolean(tokenHash) })),
    })) };
  }

  async admin(owner, input) {
    if (input.mode === 'status') return this.status(owner);
    if (input.mode === 'compactJournal') return this.change(async () => {
      await this.compactJournal(true);
      return this.status(owner);
    });
    return this.change(async () => {
      const state = structuredClone(this.state);
      if (input.mode === 'configure') {
        ensure(typeof input.enabled === 'boolean', '启用状态无效');
        state.enabled = input.enabled;
        await this.persist(state);
        if (!state.enabled) this.observed.clear();
        return this.status(owner);
      }
      ensure(state.enabled && typeof input.host === 'string' && identity.test(input.host), 'Agent Hub 已关闭或主机无效');
      const host = own(state.hosts, input.host);
      state.mobile ??= {};
      switch (input.mode) {
        case 'add': {
          ensure(!host && Object.keys(state.hosts).length < 8 && typeof input.label === 'string' &&
            input.label.trim().length > 0 && input.label.length <= 64 && typeof input.cert === 'string' &&
            input.cert.length <= 8192 && /^[0-9a-f]{64}$/.test(input.pin), '主机资料不完整、重复或超过容量');
          const added = { id: input.host, url: bridgeAddress(input.url), label: input.label.trim(),
            pin: input.pin, cert: certIdentity(input.cert, input.pin), enabled: true, grants: {} };
          added.observe = await pair(added, input.code, 'fnOS-observer');
          ensure(added.observe.scopes.length === 1 && added.observe.scopes[0] === 'observe',
            '聚合配对需要仅观察配对码');
          state.hosts = { ...state.hosts, [added.id]: added };
          break;
        }
        case 'updateHost': {
          ensure(host && typeof input.label === 'string' && input.label.trim().length > 0 &&
            input.label.trim().length <= 64, '主机显示名称无效');
          const url = bridgeAddress(input.url);
          ensure(typeof input.cert === 'string' && input.cert.length <= 8192 &&
            /^[0-9a-f]{64}$/.test(input.pin), '需要核对公开证书及 SHA-256 指纹');
          const candidate = { ...host, url, pin:input.pin, cert:certIdentity(input.cert, input.pin), label:input.label.trim() };
          await verifyBridge(candidate);
          const verified = await upstream(candidate, 'snapshot', { grant:host.observe });
          ensure(verified.status === 200 && verified.body.hostId === host.id && verified.body.version === 1,
            '原观察身份无法通过新连接核验');
          state.hosts[host.id] = candidate;
          break;
        }
        case 'rebindObservation': {
          ensure(host?.enabled, '观察主机不可用');
          const grant = await pair(host, input.code, 'fnOS-observer');
          ensure(grant.scopes.length === 1 && grant.scopes[0] === 'observe', '聚合配对需要仅观察配对码');
          const verified = await upstream(host, 'snapshot', { grant });
          ensure(verified.status === 200 && verified.body.hostId === host.id && verified.body.version === 1,
            '无法核验新观察身份');
          host.observe = grant;
          delete host.observationRevoked;
          break;
        }
        case 'bind':
          ensure(host?.enabled, '主机不可用');
          ensure(Object.keys(host.grants).length < 16 || own(host.grants, owner), '控制配对数已达上限');
          host.grants[owner] = await pair(host, input.code, 'fnOS-admin-' + owner);
          break;
        case 'unbind':
          ensure(host, '主机不存在');
          delete host.grants[owner];
          break;
        case 'enableIpcObservation':
          ensure(host && typeof input.enabled === 'boolean', '主机设置无效');
          if (host.ipcObserve !== input.enabled) host.ipcGeneration = randomUUID();
          host.ipcObserve = input.enabled;
          break;
        case 'bindIpc':
          ensure(host?.enabled && host.ipcObserve, '请先授权本机 CLI/MCP 观察');
          host.grants[IPC_PRINCIPAL] = await pair(host, input.code, 'fnOS-CLI-MCP');
          break;
        case 'unbindIpc':
          ensure(host, '主机不存在');
          delete host.grants[IPC_PRINCIPAL];
          break;
        case 'mobileInvite': {
          ensure(this.mobileListener && host?.enabled && typeof input.label === 'string' &&
            input.label.trim().length > 0 && input.label.length <= 64, '移动监听、主机或设备名称不可用');
          const now = Date.now();
          state.mobile = Object.fromEntries(Object.entries(state.mobile).filter(([, row]) =>
            row.tokenHash || row.expires > now));
          ensure(Object.keys(state.mobile).length < 24, '移动客户端数量已达上限');
          const id = randomUUID();
          const code = randomBytes(18).toString('base64url');
          const grant = await pair(host, input.code, 'fnOS-mobile-' + id);
          const expires = now + 300_000;
          state.mobile[id] = { id, owner, hostId:host.id, label:input.label.trim(), codeHash:digest(code), expires, grant,
            collaborate:input.collaborate === true, businessEvents:input.businessEvents === true };
          await this.persist(state);
          return this.mobileListener.material(host.id, code);
        }
        case 'mobileRevoke': {
          const row = own(state.mobile, input.client);
          ensure(row?.hostId === host.id && row.owner === owner, '仅配对签发者可解除设备');
          delete state.mobile[row.id];
          break;
        }
        case 'enable':
          ensure(host && typeof input.enabled === 'boolean', '主机设置无效');
          host.enabled = input.enabled;
          break;
        case 'remove':
          ensure(host, '主机不存在');
          delete state.hosts[input.host];
          state.mobile = Object.fromEntries(Object.entries(state.mobile).filter(([, row]) => row.hostId !== input.host));
          break;
        default: throw new Error('不支持的管理操作');
      }
      await this.persist(state);
      if (input.mode === 'remove') {
        const file = 'state-' + Buffer.from(input.host).toString('base64url') + '.json';
        await unlink(join(this.store.dir, file)).catch(() => {});
      }
      if (input.mode === 'remove' || input.mode === 'enable' && !input.enabled) this.observed.delete(input.host);
      return this.status(owner);
    });
  }

  mobileAuth(hostId, token) {
    if (!this.state.enabled || !/^[a-zA-Z0-9_-]{43}$/.test(token ?? '')) return null;
    const host = own(this.state.hosts, hostId);
    if (!host?.enabled) return null;
    const hash = digest(token);
    const client = Object.values(this.state.mobile ?? {}).find(row => row.hostId === hostId && row.tokenHash === hash);
    return client ? { host, client } : null;
  }

  mobilePair(hostId, code) {
    return this.change(async () => {
      ensure(this.state.enabled && own(this.state.hosts, hostId)?.enabled &&
        typeof code === 'string' && /^[a-zA-Z0-9_-]{24}$/.test(code), '配对不可用');
      const hash = digest(code);
      const client = Object.values(this.state.mobile ?? {}).find(row =>
        row.hostId === hostId && row.codeHash === hash && row.expires > Date.now());
      ensure(client, '配对不可用');
      const token = randomBytes(32).toString('base64url');
      const row = { id:client.id, owner:client.owner, hostId, label:client.label, grant:client.grant, tokenHash:digest(token),
        collaborate:client.collaborate, businessEvents:client.businessEvents };
      await this.persist({ ...this.state, mobile: { ...this.state.mobile, [row.id]: row } });
      return { version: 1, hubVersion: 1, hostId, clientId:row.id, token,
        scopes:[...row.grant.scopes, ...(row.collaborate ? ['collaboration'] : []),
          ...(row.businessEvents ? ['business_events'] : [])] };
    });
  }

  grant(host, owner) {
    if (!host) return null;
    if (!owner.startsWith('mobile:')) return own(host.grants, owner);
    const row = own(this.state.mobile ?? {}, owner.slice(7));
    return row?.hostId === host.id && row.tokenHash ? row.grant : null;
  }

  binding(owner, hostId) {
    const host = own(this.state.hosts, hostId);
    const grant = this.grant(host, owner);
    if (!grant || !host.enabled || !this.state.enabled) return null;
    if (owner === IPC_PRINCIPAL) {
      if (!host.ipcObserve || !this.ipcMayControl?.()) return null;
      return digest(JSON.stringify([hostId, owner, grant.clientId, host.ipcGeneration ?? null,
        this.ipcGeneration?.() ?? null]));
    }
    return digest(JSON.stringify([hostId, owner, grant.clientId]));
  }

  requireBindings(owner, bindings) {
    for (const [host, binding] of Object.entries(bindings))
      ensure(typeof binding === 'string' && binding === this.binding(owner, host), '原上游授权已变化');
  }

  workflowAuthorized(owner, steps) {
    return steps.every(step => {
      const host = own(this.state.hosts, step.host);
      const binding = this.binding(owner, step.host);
      return binding && this.grant(host, owner)?.clientId === step.clientId &&
        (step.binding ? step.binding === binding : owner !== IPC_PRINCIPAL);
    });
  }

  sameRoute(owner, host, grant, readOnly = false) {
    const current = own(this.state.hosts, host.id);
    return this.state.enabled && current?.enabled && current.url === host.url && current.pin === host.pin &&
      (owner !== IPC_PRINCIPAL || current.ipcObserve) &&
      (readOnly ? current.observe.clientId : this.grant(current, owner)?.clientId) === grant.clientId;
  }

  async recordReceipt(owner, host, grant, id, result, fingerprint, binding, attempt) {
    const { status, body } = result;
    if (body?.operationId !== id) return;
    const rejected = attempt && status >= 400 && status < 600 && status !== 410 && body.admission === 'notAccepted';
    let evidence = receiptEvidence(body.action, status === 200 ? body : rejected ? { ...body, state:'notAccepted' } : null);
    if (!evidence || evidence.state === 'notAccepted' && !rejected) return;
    if (body.action === 'steer' && body.state === 'accepted' && !attempt && identity.test(body.target ?? '')) {
      // A successful end of the original run leaves a steer receipt accepted. Read the receipt
      // again after checking the task, so a concurrent transition to unknown wins.
      try {
        const task = await upstream(host, 'control/tasks/' + encodeURIComponent(body.target), { grant });
        if (task.status === 200 && task.body.id === body.target &&
          ['succeeded','failed','cancelled'].includes(task.body.state)) {
          const current = await upstream(host, 'control/receipts/' + id, { grant });
          if (current.status === 200 && current.body.operationId === id && current.body.action === 'steer' &&
            current.body.target === body.target) evidence = receiptEvidence('steer', { ...current.body, effectKnown:true }) ?? evidence;
        }
      } catch { /* Absence of task evidence keeps the route protected. */ }
    }
    await this.change(async () => {
      if (!this.sameRoute(owner, host, grant) || binding !== undefined &&
        binding !== this.binding(owner, host.id)) return;
      const hot = own(this.state.operations, id);
      const archive = hot ? null : await this.store.read(archiveName(id));
      if (!this.sameRoute(owner, host, grant) || binding !== undefined &&
        binding !== this.binding(owner, host.id)) return;
      const row = hot ?? own(archive ?? {}, id);
      if (!row?.fingerprint || row.owner !== owner || row.hostId !== host.id ||
        row.clientId !== grant.clientId || row.fingerprint !== fingerprint ||
        rejected && row.dispatchAttempt !== attempt ||
        status === 200 && row.action && row.action !== body.action || !isNewReceipt(row, evidence)) return;
      const updated = { ...row, receiptState:evidence.state, receiptReason:evidence.reason,
        receiptUpdated:evidence.updated, receiptOutcome:evidence.outcome, receiptAttempt:rejected ? attempt : null,
        settled:rejected ? !row.priorDispatchUnconfirmed : evidence.settled };
      if (hot) {
        await this.persist({ ...this.state, operations:{ ...this.state.operations, [id]:updated } });
      } else {
        await this.store.save(archiveName(id), { ...archive, [id]:updated });
      }
    }).catch(() => {}); // A failed checkpoint retains the original route for another GET.
  }

  async call(owner, { host: hostId, view, id, before, diff, zone, binding }) {
    ensure(this.state.enabled && typeof hostId === 'string' && identity.test(hostId), 'Agent Hub 已关闭或主机无效');
    const host = own(this.state.hosts, hostId);
    ensure(host?.enabled, '主机不可用');
    ensure(owner !== IPC_PRINCIPAL || host.ipcObserve, '此主机未授权本机 CLI/MCP');
    const readOnly = observation.has(view);
    if (readOnly && (host.observationRevoked === host.observe.clientId ||
      this.observed.get(hostId)?.status === 'authorization_revoked'))
      return { status:403, body:{ detail:'observation_authorization_revoked' } };
    const grant = readOnly ? host.observe : this.grant(host, owner);
    ensure(grant, '当前管理员需要独立配对');
    if (binding !== undefined) this.requireBindings(owner, { [hostId]:binding });
    if (view === 'journal') {
      return { status:200, body:{ items:Object.entries(this.state.operations)
        .filter(([, row]) => row.owner === owner && row.hostId === hostId && row.clientId === grant.clientId)
        .slice(-64).reverse().map(([operationId, row]) => ({ operationId, action:row.action ?? null, time:row.time ?? null })) } };
    }
    const path = routes.get(view) ?? (resourceRoutes.has(view) && typeof id === 'string' && identity.test(id)
      ? resourceRoutes.get(view) + '/' + encodeURIComponent(id) : null);
    ensure(path, '查询类型无效');
    const query = {};
    if (before !== undefined && ['history', 'queue', 'receipts'].includes(view)) {
      ensure(typeof before === 'string' && before.length <= 256, '分页游标无效');
      query.before = before;
    }
    if (view === 'workspace' && diff === true) query.diff = 'true';
    if (view === 'statistics' && typeof zone === 'string' && zone.length <= 64) query.zone = zone;
    let receipt;
    if (view === 'receipt') {
      receipt = await this.operation(id);
      if (!receipt && operationId.test(id ?? '') && issuedAt(id) <= (this.state.commandClosedBefore ?? 0))
        return { status:410, body:{ operationId:id, detail:'hub_receipt_history_unavailable' } };
      ensure(receipt && receipt.owner === owner && receipt.hostId === hostId && receipt.clientId === grant.clientId, '原始回执路由不可用');
    }
    ensure(this.sameRoute(owner, host, grant, readOnly), '连接或授权已变更');
    const result = await upstream(host, path, { grant, query });
    if (readOnly) {
      if ([401,403].includes(result.status)) this.rejectObservation?.(host);
      if (this.observed.get(hostId)?.status === 'authorization_revoked')
        return { status:403, body:{ detail:'observation_authorization_revoked' } };
    }
    if (receipt) {
      await this.recordReceipt(owner, host, grant, id, result, receipt.fingerprint, binding);
      if (result.status === 200 && result.body.action === 'steer' && result.body.state === 'accepted') {
        const row = await this.operation(id);
        if (row?.receiptOutcome === 'accepted' && row.receiptUpdated === result.body.updated) result.body.effectKnown = true;
      }
    }
    ensure(this.sameRoute(owner, host, grant, readOnly), '连接或授权已变更');
    if (binding !== undefined) this.requireBindings(owner, { [hostId]:binding });
    if (view === 'snapshot' && result.status === 200) {
      ensure(result.body.hostId === hostId && result.body.version === 1, '源主机响应错误');
    }
    return result;
  }

  async operation(id) {
    if (!operationId.test(id ?? '')) return undefined;
    return own(this.state.operations, id) ?? own(await this.store.read(archiveName(id)) ?? {}, id);
  }

  async compactJournal(sweep = false) {
    const closedBefore = Math.max(this.state.commandClosedBefore ?? 0, Date.now() - windowMs);
    if (closedBefore !== this.state.commandClosedBefore)
      await this.persist({ ...this.state, commandClosedBefore:closedBefore });
    const state = this.state;
    const retained = { ...state.operations };
    const inUse = new Set(Object.values(state.workflows ?? {}).flatMap(flow =>
      flow.steps.flatMap(step => [step.operationId, ...(step.previous ?? []).map(row => row.operationId)])));
    for (const flow of Object.values(state.workflowArchive ?? {})) {
      for (const id of flow.protectedOperations ?? []) inUse.add(id);
    }
    const buckets = new Map();
    for (const [id, row] of Object.entries(state.operations)) {
      if (!receiptCanArchive(row) || inUse.has(id) || issuedAt(id) > closedBefore) continue;
      const name = archiveName(id);
      if (!buckets.has(name)) buckets.set(name, {});
      buckets.get(name)[id] = row;
      if (buckets.size >= 128) break;
    }
    let archiveCursor = state.archiveCursor ?? '';
    if (sweep) {
      const names = (await readdir(this.store.dir)).filter(name => /^operations-[a-f0-9]{3}\.json$/.test(name)).sort();
      const pages = names.filter(name => name > archiveCursor).slice(0, 128);
      archiveCursor = pages.at(-1) ?? '';
      for (const name of pages) if (!buckets.has(name)) buckets.set(name, {});
    }
    for (const [name, rows] of buckets) {
      const archive = { ...await this.store.read(name), ...rows };
      let remaining = Object.keys(archive).length;
      let bytes = Buffer.byteLength(JSON.stringify(archive));
      const removable = Object.keys(archive).filter(id => operationId.test(id) &&
        issuedAt(id) <= closedBefore && !inUse.has(id) &&
        receiptCanArchive(archive[id])).sort();
      for (const id of removable) {
        if (remaining <= this.archiveBucketLimit && bytes <= archiveBucketBytes &&
          Date.now() - issuedAt(id) <= 30 * 86_400_000) break;
        bytes -= Buffer.byteLength(JSON.stringify({ [id]:archive[id] })) - (remaining === 1 ? 2 : 1);
        delete archive[id];
        remaining--;
      }
      // A crash before this copy or the final hot commit leaves the hot route readable.
      await this.store.save(name, archive);
      for (const id of Object.keys(rows)) delete retained[id];
    }
    await this.persist({ ...state, archiveCursor, operations:retained });
  }

  async command(owner, hostId, payload, step, webBinding = undefined) {
    const relay = await this.change(async () => {
      ensure(this.state.enabled && typeof hostId === 'string' && identity.test(hostId) &&
        payload && typeof payload === 'object' && !Array.isArray(payload) && actions.has(payload.action) &&
        typeof payload.operationId === 'string' && operationId.test(payload.operationId), '命令身份或类型无效');
      const host = own(this.state.hosts, hostId);
      ensure(host?.enabled, '主机不可用');
      ensure(owner !== IPC_PRINCIPAL || host.ipcObserve && this.ipcMayControl?.() &&
        ['create', 'cancel', 'interrupt', 'priority'].includes(payload.action),
        '此命令未授权给本机 CLI/MCP');
      const grant = this.grant(host, owner);
      ensure(grant, '当前管理员需要独立配对');
      if (webBinding !== undefined || owner === IPC_PRINCIPAL)
        this.requireBindings(owner, { [hostId]:webBinding ?? step?.binding });
      if (step) {
        const flow = this.state.workflows?.[step.flowId];
        const item = flow?.steps[step.index];
        ensure(flow?.owner === owner && flow.state === 'running' && this.workflowAuthorized(owner, flow.steps) && item.host === hostId &&
          item.state === 'sending' && (!item.binding || item.binding === this.binding(owner, hostId)) && item.operationId === payload.operationId && step.clientId === grant.clientId,
        '工作流已暂停、取消或授权变化');
      }
      const parameters = JSON.stringify(canonical(payload));
      ensure(Buffer.byteLength(parameters) <= 64 * 1024, '命令超出大小限制');
      const fingerprint = createHash('sha256').update(parameters).digest('hex');
      const id = payload.operationId;
      let recorded = own(this.state.operations, id);
      if (issuedAt(id) <= (this.state.commandClosedBefore ?? 0)) {
        recorded ??= await this.operation(id);
        if (!recorded) return { result:{ status:410, body:{ operationId:id, detail:'hub_window_closed' } } };
        ensure(recorded.owner === owner && recorded.hostId === hostId && recorded.clientId === grant.clientId &&
          recorded.fingerprint === fingerprint, '操作已绑定到不同的授权、资源或参数');
        return { receipt:id };
      }
      if (recorded) {
        ensure(recorded.owner === owner && recorded.hostId === hostId && recorded.clientId === grant.clientId &&
          recorded.fingerprint === fingerprint, '操作已绑定到不同的授权、资源或参数');
        // A retry uses the original UUID and original Bridge identity. Bridge alone
        // interprets admission, the persisted clock and the closed-window boundary.
      } else {
        const limit = importantActions.has(payload.action) ? journalLimit : normalJournalLimit;
        if (Object.keys(this.state.operations).length >= limit) await this.compactJournal();
        if (issuedAt(id) <= (this.state.commandClosedBefore ?? 0))
          return { result:{ status:410, body:{ operationId:id, detail:'hub_window_closed' } } };
        ensure(Object.keys(this.state.operations).length < limit, '操作日志已达到容量，请检查待核对记录');
        await this.persist({ ...this.state, operations: { ...this.state.operations,
          [id]: { owner, hostId, clientId: grant.clientId, fingerprint, action:payload.action, time:Date.now(), phase:'reserved' } } });
      }
      const duplicate = this.dispatches.get(id);
      if (duplicate) return duplicate;
      const critical = importantActions.has(payload.action);
      ensure(this.dispatches.size < (critical ? 12 : 8) &&
        [...this.dispatches.values()].filter(row => row.host.id === hostId).length < (critical ? 4 : 2),
      'Bridge 派送繁忙，稍后核对原操作');
      const pending = own(this.state.operations, id);
      const attempt = randomUUID();
      const dispatched = { ...pending, phase:'dispatching', dispatchAttempt:attempt };
      const previousRejection = pending.receiptState === 'notAccepted' || pending.receiptOutcome === 'notAccepted';
      if (!pending.receiptState || previousRejection) {
        // An earlier request without conclusive evidence may still reach Bridge after this attempt.
        dispatched.priorDispatchUnconfirmed = pending.phase !== 'reserved' &&
          !(previousRejection && receiptCanArchive(pending));
      }
      if (previousRejection) Object.assign(dispatched, {
        receiptState:null, receiptOutcome:null, receiptReason:null, receiptUpdated:null, receiptAttempt:null, settled:false,
      });
      await this.persist({ ...this.state, operations:{ ...this.state.operations, [id]:dispatched } });
      // Start the request under the serialization used for pause, cancellation and authorization.
      // Only its asynchronous network wait is outside the state queue.
      if (webBinding !== undefined || owner === IPC_PRINCIPAL)
        this.requireBindings(owner, { [hostId]:webBinding ?? step?.binding });
      if (step) ensure(this.workflowAuthorized(owner, this.state.workflows[step.flowId].steps), '原工作流授权已变化');
      const request = upstream(host, 'control/commands', { grant, payload }).catch(() =>
        ({ status:502, body:{ operationId:id, detail:'bridge_outcome_unknown' } }))
        .then(async result => {
          await this.recordReceipt(owner, host, grant, id, result, fingerprint, webBinding ?? step?.binding, attempt);
          return result;
        }).finally(() => {
          if (this.dispatches.get(id) === flight) this.dispatches.delete(id);
        });
      const flight = { request, host, grant };
      this.dispatches.set(id, flight);
      return flight;
    });
    if (relay.result) return relay.result;
    if (relay.receipt) return this.call(owner, { host:hostId, view:'receipt', id:relay.receipt, binding:webBinding ?? step?.binding });

    const id = payload.operationId;
    const result = await relay.request;
    const latest = own(this.state.hosts, hostId);
    if (!this.state.enabled || !latest?.enabled || latest.url !== relay.host.url || latest.pin !== relay.host.pin ||
      this.grant(latest, owner)?.clientId !== relay.grant.clientId ||
      owner === IPC_PRINCIPAL && (!latest.ipcObserve || !this.ipcMayControl?.()) ||
      (webBinding ?? step?.binding) !== undefined && (webBinding ?? step?.binding) !== this.binding(owner, hostId))
      return { status:502, body:{ operationId:id, detail:'bridge_outcome_unknown' } };
    return result;
  }
}
