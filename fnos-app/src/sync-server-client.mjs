import WebSocket from 'ws';
import { existsSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { randomUUID } from 'node:crypto';
import { ensure } from './protocol.mjs';
import { canonical } from './workspace.mjs';
import { emptyState } from './merge.mjs';
import { businessHash } from './v3-protocol.mjs';

const BINDINGS_FILE = 'sync-server-client.json';
const __dirname = dirname(fileURLToPath(import.meta.url));
let cachedFieldMerge = null;

async function getFieldMerge() {
  if (cachedFieldMerge) return cachedFieldMerge;
  const candidates = [
    resolve(__dirname, '../sync-server/src/field-merge.mjs'),
    resolve(__dirname, '../../sync-server/src/field-merge.mjs'),
  ];
  for (const p of candidates) {
    if (existsSync(p)) {
      const mod = await import(pathToFileURL(p).href);
      if (typeof mod.fieldMerge === 'function') {
        cachedFieldMerge = mod.fieldMerge;
        return cachedFieldMerge;
      }
    }
  }
  return null;
}

function normalizeUrl(raw) {
  ensure(typeof raw === 'string' && raw.trim().length > 0, '请填写协同服务器地址');
  const trimmed = raw.trim().replace(/\/+$/, '');
  let parsed;
  try {
    parsed = new URL(trimmed);
  } catch {
    throw new Error('协同服务器地址格式无效');
  }
  ensure(['http:', 'https:'].includes(parsed.protocol), '协同服务器地址必须以 http:// 或 https:// 开头');
  ensure(!parsed.username && !parsed.password, '服务器地址不能包含内嵌账号密码');
  return parsed.origin + parsed.pathname.replace(/\/+$/, '');
}

function serializeForServer(state) {
  const clean = canonical(structuredClone(state));
  return JSON.parse(
    JSON.stringify(
      {
        events: clean.events,
        entries: clean.entries,
        sources: clean.sources,
        imported: clean.imported,
        dayAdjustments: clean.dayAdjustments,
        classOverrides: clean.classOverrides,
        profiles: clean.profiles,
        customProfileKeys: clean.customProfileKeys,
        sharedRecords: clean.sharedRecords ?? [],
      },
      (_k, v) => (typeof v === 'bigint' ? v.toString() : v),
    ),
  );
}

function deserializeFromServer(raw, preserveSharedArray) {
  const base = emptyState();
  const next = {
    events: (raw?.events ?? base.events).map((e) => ({
      ...e,
      start: BigInt(e.start),
      end: BigInt(e.end),
    })),
    entries: raw?.entries ?? base.entries,
    sources: (raw?.sources ?? base.sources).map((s) => ({
      ...s,
      importedAt: BigInt(s.importedAt ?? 0),
      firstStart: BigInt(s.firstStart ?? 0),
      lastEnd: BigInt(s.lastEnd ?? 0),
    })),
    imported: (raw?.imported ?? base.imported).map((o) => ({
      ...o,
      originalStart: BigInt(o.originalStart),
      start: BigInt(o.start),
      end: BigInt(o.end),
    })),
    dayAdjustments: raw?.dayAdjustments ?? base.dayAdjustments,
    classOverrides: raw?.classOverrides ?? base.classOverrides,
    profiles: raw?.profiles ?? base.profiles,
    customProfileKeys: raw?.customProfileKeys ?? base.customProfileKeys,
  };
  const incomingShared = Array.isArray(raw?.sharedRecords) ? raw.sharedRecords : [];
  if (preserveSharedArray || incomingShared.length > 0) {
    next.sharedRecords = incomingShared;
  }
  return canonical(next);
}

async function fetchJson(url, { method = 'GET', bearer = null, body = undefined, timeoutMs = 20_000 } = {}) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), timeoutMs);
  try {
    const headers = {};
    if (body !== undefined) headers['content-type'] = 'application/json';
    if (bearer) headers.authorization = `Bearer ${bearer}`;
    const res = await fetch(url, {
      method,
      headers,
      body: body !== undefined ? JSON.stringify(body) : undefined,
      signal: controller.signal,
    });
    const text = await res.text();
    let data = {};
    try {
      data = text ? JSON.parse(text) : {};
    } catch {
      data = { raw: text };
    }
    if (!res.ok) {
      throw new Error(data?.error || `协同服务器返回 ${res.status}`);
    }
    return data;
  } catch (err) {
    if (err?.name === 'AbortError') throw new Error('连接协同服务器超时');
    throw err;
  } finally {
    clearTimeout(timer);
  }
}

/**
 * fnOS FPK 协同服务器客户端管理器。
 * 按工作区保存独立绑定（不覆盖原 WebDAV / NAS 本地连接与数据），所有本地写入均通过 Workspace.tx 事务保护。
 */
export class SyncServerClientManager {
  constructor({ store, catalog = null, getCatalog = null }) {
    this.store = store;
    this._catalog = catalog;
    this._getCatalog = getCatalog;
    this.bindings = {};
    this.sockets = new Map(); // workspaceId -> { ws, online, timer }
    this.autoTimers = new Map(); // workspaceId -> Timeout
    this.syncing = new Map(); // workspaceId -> Promise
    this.closed = false;
  }

  get catalog() {
    return this._getCatalog ? this._getCatalog() : this._catalog;
  }

  async init() {
    await this.reloadBindings();
    return this;
  }

  async reloadBindings() {
    for (const id of [...this.sockets.keys()]) this._closeSocket(id);
    for (const timer of this.autoTimers.values()) clearTimeout(timer);
    this.autoTimers.clear();
    this.bindings = {};
    const saved = await this.store.read(BINDINGS_FILE);
    if (saved && saved.schema === 1 && saved.bindings && typeof saved.bindings === 'object') {
      this.bindings = saved.bindings;
    }
    const activeId = this.catalog?.manifest?.activeId;
    if (activeId && this.bindings[activeId]) {
      this.ensureSocket(activeId);
    }
  }

  scheduleAutoSync(workspaceId, delayMs = 600) {
    if (this.closed || !workspaceId || !this.bindings[workspaceId]) return;
    const prev = this.autoTimers.get(workspaceId);
    if (prev) clearTimeout(prev);
    const timer = setTimeout(() => {
      this.autoTimers.delete(workspaceId);
      if (this.closed || !this.bindings[workspaceId]) return;
      this.syncWorkspace(workspaceId, 'fnOS 自动同步').catch(() => {});
    }, delayMs);
    timer.unref?.();
    this.autoTimers.set(workspaceId, timer);
  }

  async _persist() {
    await this.store.save(BINDINGS_FILE, { schema: 1, bindings: this.bindings });
  }

  getBinding(workspaceId) {
    return this.bindings[workspaceId] ?? null;
  }

  publicStatus(workspaceId) {
    const b = this.bindings[workspaceId];
    if (!b) return { connected: false, realtimeOnline: false };
    const sock = this.sockets.get(workspaceId);
    return {
      connected: true,
      serverUrl: b.serverUrl,
      spaceId: b.spaceId,
      spaceName: b.spaceName,
      username: b.username,
      deviceId: b.deviceId,
      baseRevision: b.baseRevision ?? 0,
      businessHash: b.businessHash ?? '',
      lastSyncAt: b.lastSyncAt ?? 0,
      lastMergeNote: b.lastMergeNote ?? '',
      lastError: b.lastError ?? '',
      realtimeOnline: Boolean(sock?.online),
    };
  }

  ensureSocket(workspaceId) {
    if (this.closed) return;
    const b = this.bindings[workspaceId];
    if (!b) return;
    const existing = this.sockets.get(workspaceId);
    if (existing?.ws && existing.ws.readyState <= 1) return;
    this._closeSocket(workspaceId);

    const wsBase = b.serverUrl.replace(/^https:\/\//, 'wss://').replace(/^http:\/\//, 'ws://');
    const url = `${wsBase}/api/ws?spaceId=${encodeURIComponent(b.spaceId)}`;
    const entry = { ws: null, online: false, timer: null };
    this.sockets.set(workspaceId, entry);

    let ws;
    try {
      ws = new WebSocket(url, { headers: { authorization: `Bearer ${b.deviceToken}` } });
    } catch {
      return;
    }
    entry.ws = ws;
    ws.on('open', () => {
      entry.online = true;
    });
    ws.on('message', (raw) => {
      try {
        const msg = JSON.parse(String(raw));
        if (msg?.type === 'revision_updated' && Number(msg.revision) > (this.bindings[workspaceId]?.baseRevision ?? 0)) {
          this.syncWorkspace(workspaceId, '自动同步').catch(() => {});
        } else if (msg?.type === 'device_revoked') {
          this.disconnectWorkspace(workspaceId).catch(() => {});
        }
      } catch {
        // ignore
      }
    });
    ws.on('close', () => {
      entry.online = false;
      if (!this.closed && this.bindings[workspaceId] && this.sockets.get(workspaceId) === entry) {
        entry.timer = setTimeout(() => this.ensureSocket(workspaceId), 5000);
        entry.timer.unref?.();
      }
    });
    ws.on('error', () => {
      entry.online = false;
    });
  }

  _closeSocket(workspaceId) {
    const entry = this.sockets.get(workspaceId);
    if (!entry) return;
    clearTimeout(entry.timer);
    if (entry.ws) {
      try {
        entry.ws.close(1000, 'close');
      } catch {
        // ignore
      }
    }
    this.sockets.delete(workspaceId);
  }

  close() {
    this.closed = true;
    for (const timer of this.autoTimers.values()) clearTimeout(timer);
    this.autoTimers.clear();
    for (const id of [...this.sockets.keys()]) {
      this._closeSocket(id);
    }
  }

  async connectByPairing(workspaceId, { serverUrl, code, deviceName = 'fnOS Schedule Manager', uploadLocalFirst = true }) {
    const base = normalizeUrl(serverUrl);
    const cleanCode = String(code || '').trim().toUpperCase();
    ensure(/^[A-Z0-9]{6}$/.test(cleanCode), '请输入 6 位配对码');
    const pair = await fetchJson(`${base}/api/pair/exchange`, {
      method: 'POST',
      body: { code: cleanCode, deviceName: String(deviceName || 'fnOS').slice(0, 64), platform: 'fnos' },
    });
    const binding = {
      serverUrl: base,
      spaceId: pair.space.id,
      spaceName: pair.space.name,
      username: pair.user.username,
      deviceId: pair.device.id,
      deviceToken: pair.deviceToken,
      baseRevision: uploadLocalFirst ? 0 : Number(pair.space.currentRevision || 0),
      businessHash: pair.space.businessHash || '',
      lastSyncAt: 0,
      lastMergeNote: '',
      lastError: '',
      pendingMutationId: null,
    };
    this.bindings[workspaceId] = binding;
    await this._persist();

    const result = uploadLocalFirst
      ? await this.syncWorkspace(workspaceId, 'fnOS 首次上传并合并')
      : await this.pullOnly(workspaceId);
    this.ensureSocket(workspaceId);
    return result;
  }

  async connectByLogin(workspaceId, { serverUrl, username, password, deviceName = 'fnOS Schedule Manager', createSpaceName = '', uploadLocalFirst = true }) {
    const base = normalizeUrl(serverUrl);
    const login = await fetchJson(`${base}/api/auth/login`, {
      method: 'POST',
      body: {
        username: String(username || '').trim(),
        password: String(password || ''),
        mode: 'device',
        deviceName: String(deviceName || 'fnOS').slice(0, 64),
        platform: 'fnos',
      },
    });
    const db = await this.catalog.load(workspaceId);
    let targetSpace = null;
    const newName = String(createSpaceName || '').trim();
    const hasExistingSpaces = Array.isArray(login.spaces) && login.spaces.length > 0;
    const createdNew = Boolean(newName) || !hasExistingSpaces;
    if (newName) {
      const created = await fetchJson(`${base}/api/spaces`, {
        method: 'POST',
        bearer: login.deviceToken,
        body: { name: newName, initialState: serializeForServer(db.snapshot().local) },
      });
      targetSpace = created.space;
    } else if (hasExistingSpaces) {
      targetSpace = login.spaces[0];
    } else {
      const created = await fetchJson(`${base}/api/spaces`, {
        method: 'POST',
        bearer: login.deviceToken,
        body: { name: '我的课表', initialState: serializeForServer(db.snapshot().local) },
      });
      targetSpace = created.space;
    }

    const binding = {
      serverUrl: base,
      spaceId: targetSpace.id,
      spaceName: targetSpace.name,
      username: login.user.username,
      deviceId: login.device.id,
      deviceToken: login.deviceToken,
      baseRevision: createdNew ? Number(targetSpace.currentRevision || 1) : uploadLocalFirst ? 0 : Number(targetSpace.currentRevision || 0),
      businessHash: targetSpace.businessHash || '',
      lastSyncAt: createdNew ? Date.now() : 0,
      lastMergeNote: '',
      lastError: '',
      pendingMutationId: null,
    };
    this.bindings[workspaceId] = binding;
    await this._persist();

    const result = createdNew
      ? { status: this.publicStatus(workspaceId), revision: binding.baseRevision, merged: false, mergeNote: '' }
      : uploadLocalFirst
        ? await this.syncWorkspace(workspaceId, 'fnOS 登录上传并合并')
        : await this.pullOnly(workspaceId);
    this.ensureSocket(workspaceId);
    return result;
  }

  async pullOnly(workspaceId) {
    const b = this.bindings[workspaceId];
    ensure(b, '当前工作区尚未连接协同服务器');
    const db = await this.catalog.load(workspaceId);
    const pulled = await fetchJson(`${b.serverUrl}/api/spaces/${encodeURIComponent(b.spaceId)}/state`, {
      bearer: b.deviceToken,
    });
    if (!pulled.upToDate && pulled.state) {
      const preserveShared = db.snapshot().version === 2 || db.snapshot().local.sharedRecords !== undefined;
      const nextLocal = deserializeFromServer(pulled.state, preserveShared);
      await db.tx((frame) => {
        frame.local = nextLocal;
      });
    }
    b.baseRevision = Number(pulled.revision ?? b.baseRevision);
    b.businessHash = pulled.businessHash ?? b.businessHash;
    b.lastSyncAt = Date.now();
    b.lastError = '';
    b.pendingMutationId = null;
    await this._persist();
    return { status: this.publicStatus(workspaceId), revision: b.baseRevision, merged: false, mergeNote: '' };
  }

  async syncWorkspace(workspaceId, summary = 'fnOS 同步') {
    const b = this.bindings[workspaceId];
    ensure(b, '当前工作区尚未连接协同服务器');
    if (this.syncing.has(workspaceId)) {
      return this.syncing.get(workspaceId);
    }
    const task = (async () => {
      try {
        const db = await this.catalog.load(workspaceId);
        const snap = db.snapshot();
        const capturedState = snap.local;
        const capturedHash = businessHash(capturedState);

        // 若本地与上次同步的业务哈希完全一致，先轻量化拉取即可
        if (b.baseRevision > 0 && b.businessHash && capturedHash === b.businessHash) {
          const pulled = await fetchJson(
            `${b.serverUrl}/api/spaces/${encodeURIComponent(b.spaceId)}/state?sinceRevision=${b.baseRevision}`,
            { bearer: b.deviceToken },
          );
          if (pulled.upToDate) {
            b.lastSyncAt = Date.now();
            b.lastError = '';
            await this._persist();
            return { status: this.publicStatus(workspaceId), revision: b.baseRevision, merged: false, mergeNote: '' };
          }
          if (pulled.state) {
            const preserveShared = snap.version === 2 || snap.local.sharedRecords !== undefined;
            const nextLocal = deserializeFromServer(pulled.state, preserveShared);
            const mergeFn = await getFieldMerge();
            let stillDirty = false;
            await db.tx((frame) => {
              if (businessHash(frame.local) === capturedHash) {
                frame.local = nextLocal;
              } else {
                stillDirty = true;
                if (mergeFn) {
                  const replayed = mergeFn(capturedState, frame.local, nextLocal).state;
                  frame.local = preserveShared || replayed.sharedRecords?.length
                    ? replayed
                    : canonical({ ...replayed, sharedRecords: undefined });
                }
              }
            });
            b.baseRevision = Number(pulled.revision ?? b.baseRevision);
            b.businessHash = pulled.businessHash ?? b.businessHash;
            b.lastSyncAt = Date.now();
            b.lastError = '';
            await this._persist();
            if (stillDirty) this.scheduleAutoSync(workspaceId, 250);
            return { status: this.publicStatus(workspaceId), revision: b.baseRevision, merged: false, mergeNote: '' };
          }
        }

        if (!b.pendingMutationId) {
          b.pendingMutationId = randomUUID();
          await this._persist();
        }
        const res = await fetchJson(`${b.serverUrl}/api/spaces/${encodeURIComponent(b.spaceId)}/sync`, {
          method: 'POST',
          bearer: b.deviceToken,
          body: {
            baseRevision: b.baseRevision ?? 0,
            clientMutationId: b.pendingMutationId,
            summary,
            state: serializeForServer(capturedState),
          },
        });
        let stillDirty = false;
        if (res.state) {
          const preserveShared = snap.version === 2 || snap.local.sharedRecords !== undefined;
          const nextLocal = deserializeFromServer(res.state, preserveShared);
          const mergeFn = await getFieldMerge();
          await db.tx((frame) => {
            if (businessHash(frame.local) === capturedHash) {
              frame.local = nextLocal;
            } else {
              // 上传期间本地产生了新编辑：将 (captured -> frame.local) 无损重放到服务端结果上，随后自动续传
              stillDirty = true;
              if (mergeFn) {
                const replayed = mergeFn(capturedState, frame.local, nextLocal).state;
                frame.local = preserveShared || replayed.sharedRecords?.length
                  ? replayed
                  : canonical({ ...replayed, sharedRecords: undefined });
              }
            }
          });
        }
        b.baseRevision = Number(res.revision ?? b.baseRevision);
        b.businessHash = res.businessHash ?? b.businessHash;
        b.lastSyncAt = Date.now();
        b.lastMergeNote = res.mergeNote || '';
        b.lastError = '';
        b.pendingMutationId = null;
        await this._persist();
        this.ensureSocket(workspaceId);
        if (stillDirty) this.scheduleAutoSync(workspaceId, 250);
        return {
          status: this.publicStatus(workspaceId),
          revision: b.baseRevision,
          merged: Boolean(res.merged),
          mergeNote: b.lastMergeNote,
        };
      } catch (error) {
        b.lastError = error.message || '同步失败';
        await this._persist().catch(() => {});
        throw error;
      } finally {
        this.syncing.delete(workspaceId);
      }
    })();
    this.syncing.set(workspaceId, task);
    return task;
  }

  async disconnectWorkspace(workspaceId) {
    const timer = this.autoTimers.get(workspaceId);
    if (timer) {
      clearTimeout(timer);
      this.autoTimers.delete(workspaceId);
    }
    this._closeSocket(workspaceId);
    delete this.bindings[workspaceId];
    await this._persist();
    return { status: this.publicStatus(workspaceId) };
  }
}
