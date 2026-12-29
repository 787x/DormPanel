import http from 'node:http';
import { readFile } from 'node:fs/promises';
import { extname, join, resolve } from 'node:path';
import { randomUUID } from 'node:crypto';
import { SyncDatabase } from './db.mjs';
import {
  hashPassword,
  verifyPassword,
  issueSession,
  issueDeviceToken,
  issuePairing,
  authenticateRequest,
  verifyCsrf,
  buildSessionCookie,
  clearSessionCookie,
  validateUsername,
  FailureRateLimiter,
} from './auth.mjs';
import {
  emptyState,
  parseAndValidateState,
  toPublicState,
  computeBusinessHash,
  projectWeek,
  monday,
  date,
  zone,
  previewImport,
  commitImport,
  exportIcs,
  ensure,
  courseColors,
} from './domain.mjs';
import { fieldMerge, fieldMergeStale } from './field-merge.mjs';
import {
  upsertLocalEntry,
  deleteLocalEntry,
  upsertOverride,
  setCourseColor,
  upsertEvent,
  deleteEvent,
  upsertDayAdjustment,
  upsertProfile,
  deleteSource,
  applyProductivityEdit,
  readProductivityData,
  summarizeDiff,
} from './state-ops.mjs';
import { SyncWsHub } from './ws.mjs';

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.ico': 'image/x-icon',
  '.webmanifest': 'application/manifest+json; charset=utf-8',
};

const MAX_BODY = 16 * 1024 * 1024;

async function readJsonBody(req, limit = MAX_BODY) {
  let size = 0;
  const chunks = [];
  for await (const chunk of req) {
    size += chunk.length;
    if (size > limit) throw Object.assign(new Error('请求体过大'), { status: 413 });
    chunks.push(chunk);
  }
  if (size === 0) return {};
  try {
    const parsed = JSON.parse(Buffer.concat(chunks).toString('utf8'));
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
      throw new Error('JSON 必须是对象');
    }
    return parsed;
  } catch (err) {
    throw Object.assign(new Error(`无效的 JSON 请求: ${err.message}`), { status: 400 });
  }
}

function sendJson(res, status, data, headers = {}) {
  const payload = JSON.stringify(data);
  res.writeHead(status, {
    'content-type': 'application/json; charset=utf-8',
    'cache-control': 'no-store',
    ...headers,
  });
  res.end(payload);
}

function httpError(status, message) {
  return Object.assign(new Error(message), { status });
}

export async function createSyncServer({
  dbPath,
  webDir,
  publicUrl = 'http://100.93.75.119:8780',
  secureCookie = false,
  bootstrapAdmin = null,
  rateLimitMaxFailures = 15,
}) {
  const db = new SyncDatabase(dbPath);
  const wsHub = new SyncWsHub(db, { publicUrl });
  const authLimiter = new FailureRateLimiter({ maxFailures: rateLimitMaxFailures });

  function clientKey(req, scope) {
    const ip = req.socket?.remoteAddress || 'unknown';
    return `${scope}:${ip}`;
  }

  if (bootstrapAdmin && db.userCount() === 0) {
    const username = validateUsername(bootstrapAdmin.username);
    db.createUser({
      username,
      displayName: bootstrapAdmin.displayName || username,
      passwordHash: hashPassword(bootstrapAdmin.password),
      role: 'admin',
    });
  }

  function requireAuth(req, { write = false, admin = false, sessionOnly = false } = {}) {
    const auth = authenticateRequest(db, req);
    if (!auth) throw httpError(401, '未登录或令牌已失效');
    if (write && !verifyCsrf(auth, req)) throw httpError(403, 'CSRF 校验失败，请刷新页面重试');
    if ((admin || sessionOnly) && auth.kind !== 'session') {
      throw httpError(403, '设备令牌无权执行此管理操作，请在网页端登录后操作');
    }
    if (admin && auth.role !== 'admin') throw httpError(403, '需要管理员权限');
    return auth;
  }

  function requireOwnedSpace(spaceId, auth) {
    const space = db.getSpace(spaceId);
    if (!space) throw httpError(404, '课表空间不存在');
    if (space.ownerUserId !== auth.userId) throw httpError(403, '无权访问该课表空间');
    if (auth.kind === 'device' && auth.boundSpaceId && auth.boundSpaceId !== spaceId) {
      throw httpError(403, '当前设备令牌仅限访问已绑定的课表空间');
    }
    return space;
  }

  function mutateSpace({ spaceId, auth, summary, mutator }) {
    const committed = db.transaction(() => {
      const space = requireOwnedSpace(spaceId, auth);
      const nextState = mutator(space.state, space);
      const nextHash = computeBusinessHash(nextState);
      if (nextHash === space.businessHash) {
        return {
          unchanged: true,
          revision: space.currentRevision,
          businessHash: space.businessHash,
          updatedAt: space.updatedAt,
          state: space.state,
          summary: '',
          mergeNote: '',
        };
      }
      return {
        unchanged: false,
        ...db.commitSpaceRevision({
          spaceId: space.id,
          parentRevision: space.currentRevision,
          authorUserId: auth.userId,
          deviceId: auth.deviceId,
          summary,
          nextState,
        }),
      };
    });
    if (!committed.unchanged) {
      wsHub.broadcastSpaceUpdate(spaceId, {
        revision: committed.revision,
        businessHash: committed.businessHash,
        updatedAt: committed.updatedAt,
        summary: committed.summary,
        mergeNote: committed.mergeNote,
        authorDevice: auth.deviceName,
      });
    }
    return committed;
  }

  async function handleApi(req, res, url) {
    const method = req.method || 'GET';
    const path = url.pathname;

    // 1. Health & Bootstrap
    if (method === 'GET' && path === '/api/health') {
      return sendJson(res, 200, { ok: true, version: '1.0.0', time: Date.now() });
    }
    if (method === 'GET' && path === '/api/bootstrap') {
      const auth = authenticateRequest(db, req);
      const needsSetup = db.userCount() === 0;
      const allowRegistration = db.getSetting('allow_registration') === 'true';
      return sendJson(res, 200, {
        needsSetup,
        allowRegistration,
        publicUrl,
        authenticated: Boolean(auth),
        user: auth
          ? {
              id: auth.userId,
              username: auth.username,
              displayName: auth.displayName,
              role: auth.role,
              csrfToken: auth.csrfToken,
            }
          : null,
        spaces: auth ? db.listSpacesForUser(auth.userId) : [],
      });
    }

    // 2. First-time Admin Setup
    if (method === 'POST' && path === '/api/setup') {
      if (db.userCount() > 0) throw httpError(409, '服务器已完成初始化');
      const body = await readJsonBody(req, 64 * 1024);
      const username = validateUsername(body.username);
      const passwordHash = hashPassword(body.password);
      const displayName = String(body.displayName || username).trim().slice(0, 64) || username;
      const created = db.createUser({ username, displayName, passwordHash, role: 'admin' });
      const { token, session } = issueSession(db, created.user.id);
      return sendJson(
        res,
        201,
        {
          user: { ...created.user, csrfToken: session.csrfToken },
          spaces: [created.defaultSpace],
        },
        { 'set-cookie': buildSessionCookie(token, { secure: secureCookie }) },
      );
    }

    // 3. Auth (Login / Register / Logout / Me / Device Login)
    if (method === 'POST' && path === '/api/auth/login') {
      const limitKey = clientKey(req, 'login');
      if (authLimiter.isBlocked(limitKey)) {
        throw httpError(429, '登录失败次数过多，请稍后再试');
      }
      const body = await readJsonBody(req, 64 * 1024);
      const user = db.getUserWithPasswordByUsername(String(body.username || '').trim());
      if (!user || user.disabled || !verifyPassword(String(body.password || ''), user.passwordHash)) {
        authLimiter.recordFailure(limitKey);
        throw httpError(401, '用户名或密码错误');
      }
      authLimiter.reset(limitKey);
      if (body.mode === 'device') {
        const spaces = db.listSpacesForUser(user.id);
        const requestedSpaceId = body.spaceId ? String(body.spaceId) : null;
        if (requestedSpaceId && !spaces.some((s) => s.id === requestedSpaceId)) {
          throw httpError(403, '指定的课表空间不存在或无权访问');
        }
        const { token, device } = issueDeviceToken(db, {
          userId: user.id,
          spaceId: requestedSpaceId,
          name: String(body.deviceName || 'DormPanel 设备').trim().slice(0, 64),
          platform: String(body.platform || 'phone').slice(0, 24),
        });
        return sendJson(res, 200, {
          deviceToken: token,
          device,
          user: { id: user.id, username: user.username, displayName: user.displayName, role: user.role },
          spaces,
        });
      }
      const { token, session } = issueSession(db, user.id);
      return sendJson(
        res,
        200,
        {
          user: {
            id: user.id,
            username: user.username,
            displayName: user.displayName,
            role: user.role,
            csrfToken: session.csrfToken,
          },
          spaces: db.listSpacesForUser(user.id),
        },
        { 'set-cookie': buildSessionCookie(token, { secure: secureCookie }) },
      );
    }

    if (method === 'POST' && path === '/api/auth/register') {
      if (db.userCount() === 0) throw httpError(400, '请先完成管理员初始化');
      if (db.getSetting('allow_registration') !== 'true') throw httpError(403, '当前服务器已关闭自助注册，请联系管理员创建账号');
      const body = await readJsonBody(req, 64 * 1024);
      const username = validateUsername(body.username);
      if (db.getUserWithPasswordByUsername(username)) throw httpError(409, '用户名已存在');
      const passwordHash = hashPassword(body.password);
      const displayName = String(body.displayName || username).trim().slice(0, 64) || username;
      const created = db.createUser({ username, displayName, passwordHash, role: 'user' });
      const { token, session } = issueSession(db, created.user.id);
      return sendJson(
        res,
        201,
        {
          user: { ...created.user, csrfToken: session.csrfToken },
          spaces: [created.defaultSpace],
        },
        { 'set-cookie': buildSessionCookie(token, { secure: secureCookie }) },
      );
    }

    if (method === 'POST' && path === '/api/auth/logout') {
      const auth = authenticateRequest(db, req);
      if (auth?.kind === 'session') db.deleteSession(auth.sessionId);
      return sendJson(res, 200, { ok: true }, { 'set-cookie': clearSessionCookie({ secure: secureCookie }) });
    }

    if (method === 'GET' && path === '/api/auth/me') {
      const auth = requireAuth(req);
      return sendJson(res, 200, {
        user: {
          id: auth.userId,
          username: auth.username,
          displayName: auth.displayName,
          role: auth.role,
          csrfToken: auth.csrfToken,
        },
        spaces: db.listSpacesForUser(auth.userId),
      });
    }

    // 4. Pairing Exchange (unauthenticated endpoint using one-time 6-char code)
    if (method === 'POST' && path === '/api/pair/exchange') {
      const limitKey = clientKey(req, 'pair');
      if (authLimiter.isBlocked(limitKey)) {
        throw httpError(429, '配对码尝试次数过多，请稍后再试');
      }
      const body = await readJsonBody(req, 64 * 1024);
      const code = String(body.code || '').trim().toUpperCase();
      if (!/^[A-Z0-9]{6}$/.test(code)) {
        authLimiter.recordFailure(limitKey);
        throw httpError(400, '配对码格式无效');
      }
      const pairing = db.consumePairingCode(code);
      if (!pairing) {
        authLimiter.recordFailure(limitKey);
        throw httpError(404, '配对码无效或已过期');
      }
      authLimiter.reset(limitKey);
      const { token, device } = issueDeviceToken(db, {
        userId: pairing.userId,
        spaceId: pairing.spaceId,
        name: String(body.deviceName || 'DormPanel 设备').trim().slice(0, 64),
        platform: String(body.platform || 'phone').slice(0, 24),
      });
      const space = db.getSpace(pairing.spaceId);
      return sendJson(res, 200, {
        deviceToken: token,
        device,
        user: { id: pairing.userId, username: pairing.username, displayName: pairing.displayName },
        space: {
          id: space.id,
          name: space.name,
          currentRevision: space.currentRevision,
          businessHash: space.businessHash,
        },
      });
    }

    // 5. Spaces CRUD
    if (method === 'GET' && path === '/api/spaces') {
      const auth = requireAuth(req);
      return sendJson(res, 200, { spaces: db.listSpacesForUser(auth.userId) });
    }
    if (method === 'POST' && path === '/api/spaces') {
      const auth = requireAuth(req, { write: true });
      if (auth.kind === 'device' && auth.boundSpaceId) {
        throw httpError(403, '已绑定单个空间的设备令牌不能创建新空间');
      }
      const body = await readJsonBody(req);
      const name = String(body.name || '新课表').trim().slice(0, 64);
      ensure(name.length > 0, '空间名称不能为空');
      const initialState = body.initialState ? parseAndValidateState(body.initialState) : emptyState();
      const space = db.createSpace({
        ownerUserId: auth.userId,
        name,
        initialState,
        authorUserId: auth.userId,
        deviceId: auth.deviceId,
        summary: body.initialState ? '从设备上传初始化空间' : '新建空白空间',
      });
      if (auth.kind === 'device' && auth.deviceId && !auth.boundSpaceId) {
        db.bindDeviceSpace(auth.deviceId, space.id);
      }
      return sendJson(res, 201, { space });
    }

    const spaceMatch = /^\/api\/spaces\/([^/]+)(?:\/(.*))?$/.exec(path);
    if (spaceMatch) {
      const spaceId = decodeURIComponent(spaceMatch[1]);
      const sub = spaceMatch[2] || '';

      if (method === 'PATCH' && sub === '') {
        const auth = requireAuth(req, { write: true, sessionOnly: true });
        requireOwnedSpace(spaceId, auth);
        const body = await readJsonBody(req, 64 * 1024);
        const name = String(body.name || '').trim().slice(0, 64);
        ensure(name.length > 0, '空间名称不能为空');
        return sendJson(res, 200, { space: db.renameSpace(spaceId, name) });
      }

      if (method === 'DELETE' && sub === '') {
        const auth = requireAuth(req, { write: true, sessionOnly: true });
        requireOwnedSpace(spaceId, auth);
        const spaces = db.listSpacesForUser(auth.userId);
        if (spaces.length <= 1) throw httpError(400, '至少保留一个课表空间');
        db.deleteSpace(spaceId);
        return sendJson(res, 200, { ok: true });
      }

      // Pairing Code Generation
      if (method === 'POST' && sub === 'pairing') {
        const auth = requireAuth(req, { write: true, sessionOnly: true });
        const space = requireOwnedSpace(spaceId, auth);
        const pairing = issuePairing(db, { userId: auth.userId, spaceId: space.id });
        const origin = req.headers.origin || publicUrl;
        return sendJson(res, 201, {
          code: pairing.code,
          expiresAt: pairing.expiresAt,
          spaceId: space.id,
          spaceName: space.name,
          serverUrl: origin,
          qrPayload: JSON.stringify({
            type: 'dormpanel-server-pair',
            v: 1,
            serverUrl: origin,
            code: pairing.code,
            spaceName: space.name,
          }),
        });
      }

      // Core Sync Protocol: GET state & POST sync
      if (method === 'GET' && sub === 'state') {
        const auth = requireAuth(req);
        const space = requireOwnedSpace(spaceId, auth);
        const since = url.searchParams.get('sinceRevision');
        if (since !== null && Number(since) === space.currentRevision) {
          return sendJson(res, 200, {
            upToDate: true,
            spaceId: space.id,
            spaceName: space.name,
            revision: space.currentRevision,
            businessHash: space.businessHash,
            updatedAt: space.updatedAt,
          });
        }
        return sendJson(res, 200, {
          upToDate: false,
          spaceId: space.id,
          spaceName: space.name,
          revision: space.currentRevision,
          businessHash: space.businessHash,
          updatedAt: space.updatedAt,
          state: toPublicState(space.state),
        });
      }

      if (method === 'POST' && sub === 'sync') {
        const auth = requireAuth(req, { write: true });
        const body = await readJsonBody(req);
        const baseRevision = Number(body.baseRevision ?? 0);
        const clientMutationId = body.clientMutationId ? String(body.clientMutationId).slice(0, 128) : null;
        const summary = String(body.summary || '设备同步').slice(0, 120);
        const incomingState = parseAndValidateState(body.state);

        const result = db.transaction(() => {
          const space = requireOwnedSpace(spaceId, auth);
          if (clientMutationId) {
            const existing = db.findMutation(space.id, clientMutationId);
            if (existing) {
              return {
                idempotent: true,
                merged: false,
                unchanged: false,
                revision: space.currentRevision,
                businessHash: space.businessHash,
                updatedAt: space.updatedAt,
                mergeNote: existing.mergeNote,
                state: space.state,
              };
            }
          }

          let nextState = incomingState;
          let mergeNote = '';
          let merged = false;

          if (baseRevision === space.currentRevision) {
            nextState = incomingState;
          } else if (baseRevision > 0) {
            const baseRev = db.getRevision(space.id, baseRevision);
            const mergedResult = baseRev
              ? fieldMerge(baseRev.state, incomingState, space.state)
              : fieldMergeStale(incomingState, space.state);
            nextState = mergedResult.state;
            mergeNote = mergedResult.notes.join('；');
            merged = true;
          } else {
            // baseRevision === 0：首次将本机课表并入目标空间
            const mergedResult = fieldMerge(emptyState(), incomingState, space.state);
            nextState = mergedResult.state;
            mergeNote = mergedResult.notes.join('；');
            merged = true;
          }

          const nextHash = computeBusinessHash(nextState);
          if (nextHash === space.businessHash) {
            return {
              idempotent: false,
              merged,
              unchanged: true,
              revision: space.currentRevision,
              businessHash: space.businessHash,
              updatedAt: space.updatedAt,
              mergeNote,
              state: space.state,
            };
          }

          const committed = db.commitSpaceRevision({
            spaceId: space.id,
            parentRevision: space.currentRevision,
            authorUserId: auth.userId,
            deviceId: auth.deviceId,
            clientMutationId,
            summary,
            mergeNote,
            nextState,
          });
          return {
            idempotent: false,
            merged,
            unchanged: false,
            ...committed,
          };
        });

        if (!result.unchanged && !result.idempotent) {
          wsHub.broadcastSpaceUpdate(spaceId, {
            revision: result.revision,
            businessHash: result.businessHash,
            updatedAt: result.updatedAt,
            summary: result.summary,
            mergeNote: result.mergeNote,
            authorDevice: auth.deviceName,
          });
        }

        return sendJson(res, 200, {
          spaceId,
          revision: result.revision,
          businessHash: result.businessHash,
          updatedAt: result.updatedAt,
          merged: result.merged,
          mergeNote: result.mergeNote,
          idempotent: result.idempotent,
          state: toPublicState(result.state),
        });
      }

      // History & One-Click Revert
      if (method === 'GET' && sub === 'revisions') {
        const auth = requireAuth(req);
        requireOwnedSpace(spaceId, auth);
        const limit = Number(url.searchParams.get('limit') || 50);
        const before = url.searchParams.get('before') ? Number(url.searchParams.get('before')) : null;
        return sendJson(res, 200, { revisions: db.listRevisions(spaceId, { limit, beforeRevision: before }) });
      }

      const revMatch = /^revisions\/(\d+)$/.exec(sub);
      if (method === 'GET' && revMatch) {
        const auth = requireAuth(req);
        const space = requireOwnedSpace(spaceId, auth);
        const target = db.getRevision(spaceId, Number(revMatch[1]));
        if (!target) throw httpError(404, '历史版本不存在或已清理');
        return sendJson(res, 200, {
          revision: target.revision,
          parentRevision: target.parentRevision,
          summary: target.summary,
          mergeNote: target.mergeNote,
          businessHash: target.businessHash,
          createdAt: target.createdAt,
          diffAgainstCurrent: summarizeDiff(space.state, target.state),
        });
      }

      if (method === 'POST' && sub === 'revert') {
        const auth = requireAuth(req, { write: true });
        const body = await readJsonBody(req, 64 * 1024);
        const targetRevNum = Number(body.revision);
        const target = db.getRevision(spaceId, targetRevNum);
        if (!target) throw httpError(404, '目标历史版本不存在');
        const committed = mutateSpace({
          spaceId,
          auth,
          summary: `回退到版本 #${targetRevNum}`,
          mutator: () => target.state,
        });
        return sendJson(res, 200, {
          revision: committed.revision,
          businessHash: committed.businessHash,
          state: toPublicState(committed.state),
        });
      }

      // Week Projection (used by Web UI for exact cross-platform parity)
      if (method === 'GET' && sub === 'week') {
        const auth = requireAuth(req);
        const space = requireOwnedSpace(spaceId, auth);
        const targetDate = url.searchParams.get('date') || new Date().toISOString().slice(0, 10);
        date(targetDate);
        const tz = zone(url.searchParams.get('zone') || 'Asia/Shanghai');
        const first = monday(targetDate);
        const occurrences = projectWeek(space.state, first, tz);
        return sendJson(res, 200, {
          monday: first,
          zone: tz,
          revision: space.currentRevision,
          businessHash: space.businessHash,
          occurrences,
          profiles: space.state.profiles,
          dayAdjustments: space.state.dayAdjustments,
          events: toPublicState(space.state).events,
        });
      }

      // Web Schedule Editing Endpoints
      if (method === 'POST' && sub === 'entries') {
        const auth = requireAuth(req, { write: true });
        const body = await readJsonBody(req, 256 * 1024);
        let entryId = null;
        const committed = mutateSpace({
          spaceId,
          auth,
          summary: body.id ? `编辑课程：${body.title || ''}` : `新增课程：${body.title || ''}`,
          mutator: (state) => {
            const resObj = upsertLocalEntry(state, body);
            entryId = resObj.id;
            return resObj.state;
          },
        });
        return sendJson(res, 200, { id: entryId, revision: committed.revision, state: toPublicState(committed.state) });
      }

      const entryDelMatch = /^entries\/([^/]+)$/.exec(sub);
      if (method === 'DELETE' && entryDelMatch) {
        const auth = requireAuth(req, { write: true });
        const id = decodeURIComponent(entryDelMatch[1]);
        const committed = mutateSpace({
          spaceId,
          auth,
          summary: '删除课程',
          mutator: (state) => deleteLocalEntry(state, id),
        });
        return sendJson(res, 200, { revision: committed.revision, state: toPublicState(committed.state) });
      }

      if (method === 'POST' && sub === 'overrides') {
        const auth = requireAuth(req, { write: true });
        const body = await readJsonBody(req, 256 * 1024);
        const committed = mutateSpace({
          spaceId,
          auth,
          summary: body.reset ? '重置课程修改' : body.anchorDate ? '修改单周课程' : '修改全周课程',
          mutator: (state) => upsertOverride(state, body),
        });
        return sendJson(res, 200, { revision: committed.revision, state: toPublicState(committed.state) });
      }

      if (method === 'POST' && sub === 'course-color') {
        const auth = requireAuth(req, { write: true });
        const body = await readJsonBody(req, 64 * 1024);
        const committed = mutateSpace({
          spaceId,
          auth,
          summary: '修改课程颜色',
          mutator: (state) => setCourseColor(state, body),
        });
        return sendJson(res, 200, {
          revision: committed.revision,
          color: courseColors.display(committed.state, body.sourceId ?? null, String(body.seriesId)),
          state: toPublicState(committed.state),
        });
      }

      if (method === 'POST' && sub === 'events') {
        const auth = requireAuth(req, { write: true });
        const body = await readJsonBody(req, 256 * 1024);
        let eventId = null;
        const committed = mutateSpace({
          spaceId,
          auth,
          summary: body.id ? `编辑事件：${body.title || ''}` : `新增事件：${body.title || ''}`,
          mutator: (state) => {
            const resObj = upsertEvent(state, body);
            eventId = resObj.id;
            return resObj.state;
          },
        });
        return sendJson(res, 200, { id: eventId, revision: committed.revision, state: toPublicState(committed.state) });
      }

      const eventDelMatch = /^events\/([^/]+)$/.exec(sub);
      if (method === 'DELETE' && eventDelMatch) {
        const auth = requireAuth(req, { write: true });
        const id = decodeURIComponent(eventDelMatch[1]);
        const committed = mutateSpace({
          spaceId,
          auth,
          summary: '删除事件',
          mutator: (state) => deleteEvent(state, id),
        });
        return sendJson(res, 200, { revision: committed.revision, state: toPublicState(committed.state) });
      }

      if (method === 'POST' && sub === 'day-adjustments') {
        const auth = requireAuth(req, { write: true });
        const body = await readJsonBody(req, 64 * 1024);
        const committed = mutateSpace({
          spaceId,
          auth,
          summary: body.remove ? `取消日期调整 ${body.date}` : `日期调整 ${body.date}`,
          mutator: (state) => upsertDayAdjustment(state, body),
        });
        return sendJson(res, 200, { revision: committed.revision, state: toPublicState(committed.state) });
      }

      if (method === 'POST' && sub === 'profiles') {
        const auth = requireAuth(req, { write: true });
        const body = await readJsonBody(req, 256 * 1024);
        const committed = mutateSpace({
          spaceId,
          auth,
          summary: body.remove ? `删除学期配置 ${body.termKey}` : `保存学期配置 ${body.termKey}`,
          mutator: (state) => upsertProfile(state, body),
        });
        return sendJson(res, 200, { revision: committed.revision, state: toPublicState(committed.state) });
      }

      const sourceDelMatch = /^sources\/([^/]+)$/.exec(sub);
      if (method === 'DELETE' && sourceDelMatch) {
        const auth = requireAuth(req, { write: true });
        const id = decodeURIComponent(sourceDelMatch[1]);
        const committed = mutateSpace({
          spaceId,
          auth,
          summary: '删除导入来源',
          mutator: (state) => deleteSource(state, id),
        });
        return sendJson(res, 200, { revision: committed.revision, state: toPublicState(committed.state) });
      }

      // Import Preview / Commit & ICS Export
      if (method === 'POST' && sub === 'import/preview') {
        const auth = requireAuth(req, { write: true });
        const space = requireOwnedSpace(spaceId, auth);
        const body = await readJsonBody(req, 8 * 1024 * 1024);
        const filename = String(body.filename || 'schedule.ics');
        const bytes = Buffer.from(String(body.contentBase64 || ''), 'base64');
        const preview = previewImport(bytes, filename, space.state);
        return sendJson(res, 200, { preview });
      }

      if (method === 'POST' && sub === 'import/commit') {
        const auth = requireAuth(req, { write: true });
        const body = await readJsonBody(req, 8 * 1024 * 1024);
        const filename = String(body.filename || 'schedule.ics');
        const bytes = Buffer.from(String(body.contentBase64 || ''), 'base64');
        const committed = mutateSpace({
          spaceId,
          auth,
          summary: `导入课表：${filename}`,
          mutator: (state) => {
            const next = parseAndValidateState(state);
            const preview = previewImport(bytes, filename, next);
            commitImport(next, preview, body.displayName || filename, body.replaceSourceId || null);
            return parseAndValidateState(next);
          },
        });
        return sendJson(res, 200, { revision: committed.revision, state: toPublicState(committed.state) });
      }

      if (method === 'GET' && sub === 'export.ics') {
        const auth = requireAuth(req);
        const space = requireOwnedSpace(spaceId, auth);
        const today = new Date().toISOString().slice(0, 10);
        const start = url.searchParams.get('start') || today;
        const end = url.searchParams.get('end') || start;
        date(start);
        date(end);
        const tz = url.searchParams.get('zone') || 'Asia/Shanghai';
        const includeEvents = url.searchParams.get('includeEvents') === 'true';
        const ics = exportIcs(space.state, { start, end, zone: tz, includeEvents });
        res.writeHead(200, {
          'content-type': 'text/calendar; charset=utf-8',
          'content-disposition': `attachment; filename="dormpanel-${start}.ics"`,
        });
        res.end(ics.bytes);
        return;
      }

      // Productivity Endpoints (Todo, Memo, Academic)
      if (method === 'GET' && sub === 'productivity') {
        const auth = requireAuth(req);
        const space = requireOwnedSpace(spaceId, auth);
        return sendJson(res, 200, {
          revision: space.currentRevision,
          productivity: readProductivityData(space.state),
        });
      }

      if (method === 'POST' && sub === 'productivity/edit') {
        const auth = requireAuth(req, { write: true });
        const body = await readJsonBody(req, 512 * 1024);
        const edit = { ...body };
        if (edit.action === 'create' && edit.value && !edit.value.id) {
          edit.value = { ...edit.value, id: randomUUID() };
        }
        const committed = mutateSpace({
          spaceId,
          auth,
          summary: `效率变更：${edit.action || 'edit'}`,
          mutator: (state) => applyProductivityEdit(state, edit),
        });
        return sendJson(res, 200, {
          revision: committed.revision,
          productivity: readProductivityData(committed.state),
        });
      }
    }

    // 6. Devices Management
    if (method === 'GET' && path === '/api/devices') {
      const auth = requireAuth(req, { sessionOnly: true });
      return sendJson(res, 200, { devices: db.listDevicesForUser(auth.userId) });
    }
    const devMatch = /^\/api\/devices\/([^/]+)$/.exec(path);
    if (method === 'DELETE' && devMatch) {
      const auth = requireAuth(req, { write: true, sessionOnly: true });
      const deviceId = decodeURIComponent(devMatch[1]);
      const ok = db.revokeDevice(deviceId, auth.userId);
      if (!ok) throw httpError(404, '设备不存在或已吊销');
      wsHub.kickDevice(deviceId);
      return sendJson(res, 200, { ok: true });
    }

    // 7. Admin User Management & Server Settings
    if (method === 'GET' && path === '/api/admin/users') {
      requireAuth(req, { admin: true });
      return sendJson(res, 200, {
        users: db.listUsers(),
        allowRegistration: db.getSetting('allow_registration') === 'true',
      });
    }
    if (method === 'POST' && path === '/api/admin/users') {
      requireAuth(req, { write: true, admin: true });
      const body = await readJsonBody(req, 64 * 1024);
      const username = validateUsername(body.username);
      if (db.getUserWithPasswordByUsername(username)) throw httpError(409, '用户名已存在');
      const role = body.role === 'admin' ? 'admin' : 'user';
      const created = db.createUser({
        username,
        displayName: String(body.displayName || username).trim().slice(0, 64) || username,
        passwordHash: hashPassword(body.password),
        role,
      });
      return sendJson(res, 201, { user: created.user });
    }
    const adminUserMatch = /^\/api\/admin\/users\/([^/]+)$/.exec(path);
    if (method === 'PATCH' && adminUserMatch) {
      const auth = requireAuth(req, { write: true, admin: true });
      const targetId = decodeURIComponent(adminUserMatch[1]);
      const body = await readJsonBody(req, 64 * 1024);
      if (targetId === auth.userId && body.disabled === true) {
        throw httpError(400, '不能禁用当前登录的管理员账号');
      }
      const updated = db.updateUser(targetId, {
        displayName: body.displayName !== undefined ? String(body.displayName).trim().slice(0, 64) : undefined,
        role: body.role === 'admin' || body.role === 'user' ? body.role : undefined,
        disabled: body.disabled !== undefined ? Boolean(body.disabled) : undefined,
        passwordHash: body.password ? hashPassword(body.password) : undefined,
      });
      if (!updated) throw httpError(404, '用户不存在');
      return sendJson(res, 200, { user: updated });
    }
    if (method === 'PATCH' && path === '/api/admin/settings') {
      requireAuth(req, { write: true, admin: true });
      const body = await readJsonBody(req, 64 * 1024);
      if (body.allowRegistration !== undefined) {
        db.setSetting('allow_registration', body.allowRegistration ? 'true' : 'false');
      }
      return sendJson(res, 200, {
        allowRegistration: db.getSetting('allow_registration') === 'true',
      });
    }

    throw httpError(404, '接口不存在');
  }

  async function handleStatic(req, res, url) {
    const clean = url.pathname === '/' ? '/index.html' : url.pathname;
    const baseDir = resolve(webDir);
    const target = resolve(baseDir, `.${clean}`);
    if (!target.startsWith(baseDir)) {
      res.writeHead(403);
      res.end('Forbidden');
      return;
    }
    try {
      const content = await readFile(target);
      const mime = MIME[extname(target)] || 'application/octet-stream';
      res.writeHead(200, { 'content-type': mime, 'cache-control': extname(target) === '.html' ? 'no-cache' : 'public, max-age=300' });
      res.end(content);
    } catch {
      // SPA fallback
      try {
        const indexHtml = await readFile(join(baseDir, 'index.html'));
        res.writeHead(200, { 'content-type': 'text/html; charset=utf-8', 'cache-control': 'no-cache' });
        res.end(indexHtml);
      } catch {
        res.writeHead(404);
        res.end('Not Found');
      }
    }
  }

  const server = http.createServer(async (req, res) => {
    const url = new URL(req.url || '/', 'http://localhost');
    try {
      if (url.pathname.startsWith('/api/')) {
        await handleApi(req, res, url);
      } else {
        await handleStatic(req, res, url);
      }
    } catch (error) {
      if (!res.headersSent) {
        const status = error.status && Number.isInteger(error.status) ? error.status : 400;
        sendJson(res, status, { error: error.message || '服务器处理失败' });
      } else {
        res.end();
      }
    }
  });

  server.on('upgrade', (req, socket, head) => {
    wsHub.handleUpgrade(req, socket, head);
  });

  return {
    server,
    db,
    wsHub,
    listen(port, host = '0.0.0.0') {
      return new Promise((resolvePromise, reject) => {
        server.once('error', reject);
        server.listen(port, host, () => {
          server.off('error', reject);
          resolvePromise(server.address());
        });
      });
    },
    async close() {
      wsHub.close();
      const closed = new Promise((resolvePromise) => server.close(() => resolvePromise()));
      server.closeIdleConnections?.();
      server.closeAllConnections?.();
      await closed;
      db.close();
    },
  };
}
