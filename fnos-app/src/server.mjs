import {exportIcs} from './ics-export.mjs';
import {courses,previewCourse} from './course-management.mjs';
import {courseEditSchema} from './operations.mjs';
import { V3Maintenance } from './v3-maintenance.mjs';
import { V3EndpointMove } from './v3-endpoint.mjs';
import http from "node:http";
import { Readable } from "node:stream";
import { AgentService } from "./agent-service.mjs";
import { AgentHub } from "./agent-hub.mjs";
import { startHubListener } from "./agent-hub-listener.mjs";
import { HubObservation } from "./agent-hub-observation.mjs";
import { AgentWorkflows } from "./agent-workflows.mjs";
import { todoTasks, webTodo } from "./agent-collaboration.mjs";
import { HistoryManager, cachedGraph, historySummary, commitAt, versionDifferences, differences } from './history.mjs';
import { DatasetMigration } from './migration.mjs';
import { V3DatasetMigration } from './v3-migration.mjs';
import { BackupManager, recoverRestore } from "./backup.mjs";
import { readFile, writeFile, chmod, unlink } from "node:fs/promises";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import { randomBytes, timingSafeEqual, randomUUID, createHash } from "node:crypto";
import { Store, json } from "./store.mjs";
import { Catalog } from "./catalog.mjs";
import { rejectedBeforePersistence } from './workspace.mjs';
import { browseFolders } from './folder-browser.mjs';
import { date, ensure, zone } from "./protocol.mjs";
import { projectWeek, monday, addDays } from "./projection.mjs";
import { mergePlan } from "./merge.mjs";
import { previewImport, commitImport } from "./import.mjs";
import { editProductivity } from './productivity.mjs';
import { productivityRoute, productivityEditRoute, productivityCheckRoute, parseProductivityRead, parseProductivityWrite,
  productivityStatus, readProductivity, validateProductivityContext, productivityEdit,
  productivityExpectation, parseProductivityCheck, checkProductivityExpectation, validateSharedDecision } from './productivity-api.mjs';
import { SyncServerClientManager } from './sync-server-client.mjs';
import { SyncServerHostManager } from './sync-server-host.mjs';

export const PREFIX = "/app/dormpanel-schedule-manager";
export function validatePageOrigin(req, value) {
  const origin = new URL(value), host = new URL('http://' + req.headers.host);
  // fnOS 公网入口可能改写 Host。仅浏览器同源 fetch 的不可脚本设置元数据
  // 允许此代理场景；不信任 Forwarded/X-Forwarded-*，不接受跨源引导。
  const sameOriginFetch = req.headers['sec-fetch-site'] === 'same-origin' &&
    ['cors', 'same-origin'].includes(req.headers['sec-fetch-mode']);
  ensure(!['cross-site', 'same-site'].includes(req.headers['sec-fetch-site']) &&
    origin.origin === value && ['http:', 'https:'].includes(origin.protocol) &&
    !origin.username && !origin.password &&
    (!req.headers.origin || req.headers.origin === value) &&
    (origin.hostname === host.hostname || sameOriginFetch), '页面来源不匹配');
}
export function authorize(req) {
  // Header 仅在 owner-only Socket 边界之内可信；root/包用户已有完整代码与数据权限。
  ensure(req.socket.remoteAddress == null, "拒绝 TCP");
  for (const key of ["x-trim-userid", "x-trim-isadmin"])
    ensure(
      req.rawHeaders.filter((v, i) => i % 2 === 0 && v.toLowerCase() === key)
        .length === 1,
      "身份 Header 缺失或重复",
    );
  ensure(
    /^\d+$/.test(req.headers["x-trim-userid"]) &&
      req.headers["x-trim-isadmin"] === "true",
    "仅允许 NAS 管理员",
  );
  return req.headers["x-trim-userid"];
}
export function csrf(req, token, boundOrigin = null) {
  ensure(
    !["cross-site", "same-site"].includes(req.headers["sec-fetch-site"]),
    "拒绝跨源请求",
  );
  const origin = req.headers.origin;
  // 网关 TLS 终止，不信任 Forwarded；引导 token 绑定完整 Origin，旧调用回退到 Host 检查。
  if (boundOrigin) ensure(origin === boundOrigin, "Origin 不匹配");
  else if (origin) {
    const u = new URL(origin);
    ensure(
      ["http:", "https:"].includes(u.protocol) &&
        u.host === req.headers.host &&
        !u.username &&
        !u.password,
      "Origin 不匹配",
    );
  }
  const supplied = req.headers["x-dormpanel-csrf"];
  ensure(
    typeof supplied === "string" &&
      Buffer.byteLength(supplied) === Buffer.byteLength(token) &&
      timingSafeEqual(Buffer.from(supplied), Buffer.from(token)),
    "CSRF 校验失败",
  );
}
async function body(req) {
  ensure(req.headers["content-type"] === "application/json", "需要 JSON 请求");
  ensure(!req.headers["content-encoding"], "不接受压缩请求");
  ensure(
    !req.headers["content-length"] ||
      Number(req.headers["content-length"]) <= 2 * 1024 * 1024,
    "请求过大",
  );
  let size = 0;
  const chunks = [];
  for await (const b of req) {
    size += b.length;
    ensure(size <= 2 * 1024 * 1024, "请求过大");
    chunks.push(b);
  }
  const parsed = JSON.parse(
    new TextDecoder("utf-8", { fatal: true }).decode(Buffer.concat(chunks)),
  );
  ensure(
    parsed && typeof parsed === "object" && !Array.isArray(parsed),
    "请求无效",
  );
  return parsed;
}
// locator 从不发给浏览器，冲突与导出同样应用。
const publicValue = (value) =>
  JSON.parse(json(value), (key, v) => (key === "locator" ? undefined : v));
export async function createApp({
  dataDir,
  configPath,
  webDir = join(dirname(fileURLToPath(import.meta.url)), "../web"),
  remoteFactory,
  v3RemoteFactory,
  authorizedRoots = [],
}) {
  await recoverRestore(dataDir, configPath);
  const store = await new Store(dataDir).init();
  const hub = await AgentHub.open(store.dir).catch(() => null);
  const hubObservation = hub && new HubObservation(hub);
  const workflows = hub && new AgentWorkflows(hub);
  let catalog = await Catalog.open({ store, configPath, remoteFactory, v3RemoteFactory, authorizedRoots });
  const syncServerClient = await new SyncServerClientManager({ store, getCatalog: () => catalog }).init();
  const syncServerHost = await new SyncServerHostManager({ store, dataDir }).init();
  async function verifyTodo(link, context) {
    const currentCatalog = catalog;
    const workspaceId = context?.workspaceId ?? currentCatalog.manifest.activeId;
    const db = await currentCatalog.load(workspaceId);
    const status = productivityStatus(currentCatalog, db, workspaceId);
    ensure(catalog === currentCatalog && status.datasetId === link.dataset && status.availability === 'ready' &&
      !status.contextBlock && (!context || context.version === status.version &&
        context.catalogVersion === status.catalogVersion), '共享数据集或工作区版本已变化');
    const item = db.productivity().tasks.find(task => task.id === link.task && task.listId === link.owner);
    ensure(item && !item.plan?.ended && (item.plan?.repeat === 'NONE' || !item.plan ? null : item.plan.occurrence) === link.occurrence,
      'Todo 清单、任务或期次已变化');
    return item;
  }
  if (hub) hub.validateTodo = verifyTodo;
  const backups = new BackupManager({ catalog, configPath, reopen: async () => {
    catalog = await Catalog.open({ store, configPath, remoteFactory, v3RemoteFactory, authorizedRoots }); backups.catalog = catalog;
    await syncServerClient.reloadBindings();
    previews.clear(); tokens.clear(); history.tokens.clear();
  } });
  await backups.cleanupStages();
  let requests = 0, writes = 0, historyLock = false, folderReads = 0;
  const v3Previews = new Map();
  const history = new HistoryManager(catalog);
  const tokens = new Map(),
    previews = new Map();
  const conflictReviewKey = randomBytes(32);
  const userToken = (user, origin = null) => {
    const key = user + "\n" + (origin ?? "");
    if (!tokens.has(key)) {
      ensure(tokens.size < 128, "会话数量超限");
      tokens.set(key, randomBytes(32).toString("hex"));
    }
    return tokens.get(key);
  };
  const refresh = options => catalog.network(catalog.manifest.activeId, engine => engine.synchronize(options));
  let agents;
  const handle = async (req, res, internal = false) => {
    requests++; let writing = false, requestPath, coursePersistenceStarted=false;
    let productivityPersistenceStarted = false, sharedDecision = false;
    const productivityWrite = req.method === 'POST' && req.url.split('?')[0] === PREFIX + productivityEditRoute;
    const productivityRejection = productivityWrite ? { writeApplied:false } : {};
    const send = (status, value, type = "application/json; charset=utf-8") => {
      res.writeHead(status, {
        "Content-Type": type,
        "Cache-Control": "no-store",
        "X-Content-Type-Options": "nosniff",
        "Content-Security-Policy":
          "default-src 'self'; script-src 'self'; style-src 'self'; connect-src 'self'; base-uri 'none'; form-action 'none'",
        "Referrer-Policy": "no-referrer",
      });
      res.end(type.startsWith("application/json") ? json(value) : value);
    };
    try {
      let user;
      try {
        user = internal ? 'agent-package-os' : authorize(req);
      } catch {
        send(403, { error: "需要管理员身份及私有 Socket 访问路径", ...productivityRejection });
        return;
      }
      ensure(
        req.url === PREFIX || req.url.startsWith(PREFIX + "/"),
        "非法路由",
      );
      const u = new URL(req.url, "http://unix"),
        path = u.pathname.slice(PREFIX.length);
      requestPath=path;
      if (req.method === "POST") {
        const routes = [
          '/api/endpoint',
          '/api/agent', '/api/agent-hub', '/api/import/cancel',
          '/api/migration', '/api/migration/verify',
          '/api/history/archive-restore', '/api/history/cleanup-preview', '/api/history/cleanup', '/api/history/check', '/api/history/preview', '/api/history/rollback', '/api/history/archive', '/api/history/compact',
          "/api/backups/create", "/api/backups/list", "/api/backups/verify", "/api/backups/restore", "/api/backups/cancel",
          "/api/edit", "/api/courses/preview", "/api/courses/save",
          productivityEditRoute, productivityCheckRoute,
          "/api/refresh",
          "/api/sync",
          "/api/resolve",
          "/api/import/preview",
          "/api/import/confirm",
          "/api/manage",
          "/api/connections/test",
          '/api/connections/browse',
          '/api/sync-server/client/pair',
          '/api/sync-server/client/login',
          '/api/sync-server/client/sync',
          '/api/sync-server/client/disconnect',
          '/api/sync-server/host/config',
          '/api/sync-server/host/setup',
          '/api/sync-server/host/settings',
          '/api/sync-server/host/pairing',
          '/api/sync-server/host/revoke-device',
        ];
        if (!routes.includes(path)) {
          send(405, { error: "不支持的写入路由" });
          return;
        }
        try {
          if (!internal) csrf(
            req,
            userToken(user, req.headers.origin ?? null),
            req.headers.origin ?? null,
          );
        } catch {
          send(403, { error: "CSRF 或同源校验失败", ...productivityRejection });
          return;
        }
        if (path === productivityEditRoute) { writing = true; writes++; }
        const rawInput = await body(req);
        if (path === '/api/agent-hub') {
          ensure(!internal && hub, 'Agent Hub 配置无法读取');
          const origin = req.headers.origin;
          ensure(origin && new URL(origin).protocol === 'https:' &&
            req.headers['sec-fetch-site'] === 'same-origin', '请使用 HTTPS 打开 fnOS 管理界面');
          validatePageOrigin(req, origin);
          try {
            if (rawInput.mode === 'operations') { send(200, agents.observationEvents()); return; }
            if (rawInput.mode === 'ipcApprovals') { send(200, agents.adminSummary(true)); return; }
            if (rawInput.mode === 'ipcManage') { send(200, await agents.admin(rawInput, user, true)); return; }
            if (rawInput.mode === 'workflowList') { send(200, rawInput.archived === true ? await workflows.history(user, rawInput.before) : workflows.list(user)); return; }
            if (rawInput.mode === 'workflowCreation') { send(200, await workflows.getCreation(user, rawInput.operationId)); return; }
            if (rawInput.mode === 'workflowGet') { send(200, await workflows.get(user, rawInput.workflow)); return; }
            if (rawInput.mode === 'workflowCreate') { send(200, await workflows.create(user, rawInput)); return; }
            if (rawInput.mode === 'workflowCompact') { send(200, await workflows.compact()); return; }
            if (rawInput.mode === 'workflowReconcileParked') {
              send(200, await workflows.reconcileParked(user, rawInput.workflow, rawInput.index, rawInput.operationId)); return;
            }
            if (rawInput.mode === 'workflowModify') { send(200, await workflows.modify(user, rawInput)); return; }
            if (['sharedTodo','saveSharedTodo','listTodoReferences','clearTodoReference'].includes(rawInput.mode)) {
              send(200, await webTodo(hub, user, rawInput, link => verifyTodo(link, rawInput.context))); return;
            }
            if (rawInput.mode === 'todoTasks') {
              const todo = await verifyTodo(rawInput.link, rawInput.context);
              send(200, { text:todo.text, items:await todoTasks(hub, user, rawInput.link) }); return;
            }
            if (rawInput.mode === 'aggregate') {
              send(200, { version:1, enabled:hub.state.enabled, hosts:hub.state.enabled ?
                hub.status(user).hosts.map(host => {
                  const cached = hub.observed.get(host.id);
                  return { id:host.id, enabled:host.enabled, status:host.observationState, current:cached?.current === true,
                    time:cached?.time ?? null, snapshot:cached?.snapshot ?? null };
                }) : [] });
              return;
            }
            if (rawInput.mode === 'read' || rawInput.mode === 'command') {
              const result = rawInput.mode === 'read' ? await hub.call(user, rawInput) :
                await hub.command(user, rawInput.host, rawInput.command, undefined, rawInput.binding ?? null);
              send(result.status, result.body);
            } else send(200, await hub.admin(user, rawInput));
          } catch (error) {
            if (error.code) send(503, { error: 'Agent Hub 存储或 Bridge 连接不可用' });
            else throw error;
          }
          return;
        }
        if (path === productivityCheckRoute) {
          // Read-only POST keeps the original text and check data out of URLs.
          if (!Object.hasOwn(rawInput, 'expectation')) {
            const input = parseProductivityWrite(rawInput);
            if (input.plan || input.occurrence !== undefined) {
              ensure(!catalog.maintenance, '正在备份恢复；请稍后重试');
              const db = await catalog.load(input.workspaceId);
              validateProductivityContext(catalog, db, input);
              send(200, productivityExpectation(input, db)); return;
            }
            send(200, productivityExpectation(input)); return;
          }
          const { workspaceId, datasetId, expectation } = parseProductivityCheck(rawInput);
          ensure(!catalog.maintenance, '正在备份恢复；请稍后重试');
          const db = await catalog.load(workspaceId);
          const status = productivityStatus(catalog, db, workspaceId);
          ensure(!writes && !db.writing && !historyLock && !catalog.busy.has(workspaceId) &&
            !catalog.configuring && !status.recovery, '工作区仍在执行操作或等待恢复');
          ensure(status.availability === 'ready' && status.datasetId === datasetId, '原共享数据集未能验证');
          send(200, { workspaceId, datasetId, version:status.version,
            ...checkProductivityExpectation(db.frame, workspaceId, expectation) }); return;
        }
        const input = path === productivityEditRoute ? parseProductivityWrite(rawInput) : rawInput;
        if (path === '/api/connections/browse') {
          ensure(!internal && !catalog.maintenance, '仅管理员页面可浏览；恢复期间请稍后重试');
          const old = input.connectionId ? catalog.connection(input.connectionId) : null;
          const candidate = await catalog.candidate({ ...input, type:'webdav', name:input.name || old?.name || '目录预览' }, old);
          ensure(folderReads < 4, '目录读取繁忙，请稍后重试');
          folderReads++;
          try { send(200, await browseFolders(candidate.config, input.browseUrl ?? candidate.config.url)); }
          finally { folderReads--; }
          return;
        }
        if (path === '/api/agent') { ensure(!internal, 'Agent 不能批准自身'); send(200, await agents.admin(input, user)); return; }
        if (path === '/api/sync-server/host/config') {
          ensure(!internal, '仅管理员页面可启停内置协同服务器');
          const hostStatus = await syncServerHost.configure(input);
          send(200, { ok: true, host: hostStatus });
          return;
        }
        if (path === '/api/sync-server/host/setup') {
          ensure(!internal, '仅管理员页面可初始化内置协同服务器');
          const result = await syncServerHost.setupAdmin(input);
          send(200, { ok: true, ...result });
          return;
        }
        if (path === '/api/sync-server/host/settings') {
          ensure(!internal, '仅管理员页面可修改内置协同服务器设置');
          const hostStatus = await syncServerHost.updateSettings(input);
          send(200, { ok: true, host: hostStatus });
          return;
        }
        if (path === '/api/sync-server/host/pairing') {
          ensure(!internal, '仅管理员页面可生成设备配对码');
          const pairing = await syncServerHost.createPairing(input);
          send(200, { ok: true, pairing });
          return;
        }
        if (path === '/api/sync-server/host/revoke-device') {
          ensure(!internal, '仅管理员页面可吊销设备');
          const hostStatus = await syncServerHost.revokeDevice(String(input.deviceId || ''));
          send(200, { ok: true, host: hostStatus });
          return;
        }
        if (path === '/api/sync-server/client/pair') {
          ensure(!internal, '仅管理员页面可连接协同服务器');
          const targetWs = input.workspaceId ?? catalog.manifest.activeId;
          const result = await syncServerClient.connectByPairing(targetWs, input);
          send(200, { ok: true, workspaceId: targetWs, ...result });
          return;
        }
        if (path === '/api/sync-server/client/login') {
          ensure(!internal, '仅管理员页面可登录连接协同服务器');
          const targetWs = input.workspaceId ?? catalog.manifest.activeId;
          const result = await syncServerClient.connectByLogin(targetWs, input);
          send(200, { ok: true, workspaceId: targetWs, ...result });
          return;
        }
        if (path === '/api/sync-server/client/sync') {
          const targetWs = input.workspaceId ?? catalog.manifest.activeId;
          const result = await syncServerClient.syncWorkspace(targetWs, 'fnOS 手动同步');
          send(200, { ok: true, workspaceId: targetWs, ...result });
          return;
        }
        if (path === '/api/sync-server/client/disconnect') {
          ensure(!internal, '仅管理员页面可断开协同服务器连接');
          const targetWs = input.workspaceId ?? catalog.manifest.activeId;
          const result = await syncServerClient.disconnectWorkspace(targetWs);
          send(200, { ok: true, workspaceId: targetWs, ...result });
          return;
        }
        if (path === '/api/endpoint') {
          ensure(!catalog.maintenance && !catalog.configuring && !catalog.invalidated && !writes && !historyLock && !catalog.busy.size,'存在并发操作或恢复保护');
          const db=await catalog.load(input.workspaceId);await db.queue;
          ensure(!writes && !historyLock && !catalog.configuring,'存在并发操作');
          historyLock=true;catalog.busy.add(input.workspaceId);catalog.endpointTaskOwner=input.workspaceId;
          try {
            catalog.endpointApprovalState=()=>agents.state;
            const service=new V3EndpointMove(catalog,input.workspaceId);
            let result;
            if(input.action==='preview')result=await service.preview(input.candidate,user);
            else if(input.action==='resume')result=await service.resume(input.token,user);
            else if(input.action==='status')result=input.token?service.status(input.token,user):service.latest(user);
            else if(input.action==='cancel')result=await service.cancel(input.token,user);
            else if(input.action==='confirm'){
              catalog.busy.delete(input.workspaceId);result=await service.confirm(input,user);
            } else throw Error('未知端点操作');
            send(200,result);return;
          } finally {historyLock=false;catalog.busy.delete(input.workspaceId);delete catalog.endpointTaskOwner;}
        }
        if ((path === '/api/sync' && input.discover === true) || (path === '/api/migration' && input.action === 'v3.discover')) {
          ensure(!input.bind && !input.create, '发现不可同时创建或绑定');
          send(200, await catalog.discover(input.workspaceId, input.targetConnectionId)); return;
        }
        if (!writing) { writing = true; writes++; }
        ensure(!catalog.maintenance, '正在备份恢复；请稍后重试');
        ensure(!historyLock, '历史操作进行中，请稍后重试');
        if (path.startsWith('/api/backups/')) {
          if (path.endsWith('/restore')) ensure(!catalog.migrations.some(m => m.phase !== 'cancelled'), '换库保护期间及退役后禁止恢复旧应用备份覆盖迁移证据');
          ensure(writes === 1 && !catalog.configuring, '存在其他写入操作，请稍后重试');
          ensure(input.catalogVersion === catalog.manifest.revision, '管理版本过期');
          const action = path.split('/').pop();
          const result = ['verify', 'restore', 'cancel'].includes(action) ? await backups[action](input, user) : await backups[action](input);
          send(200, result); return;
        }
        const workspaceId = input.workspaceId;
        const db = await catalog.load(workspaceId);
        sharedDecision = path === '/api/resolve' && db.frame.v3?.binding?.format === 4;
        if (
          !Number.isSafeInteger(input.version) ||
          input.version !== db.frame.revision
        ) {
          send(409, { error: "请求版本过期，请重新读取", writeApplied:false });
          return;
        }
        ensure(!catalog.configuring && !catalog.manifest.transition, "正在保存配置或等待恢复");
        const network = action => catalog.network(workspaceId, action);
        if (path === '/api/migration' && input.action?.startsWith('v3.')) {
          ensure(writes === 1 && !catalog.busy.size && input.catalogVersion === catalog.manifest.revision, '迁移版本过期或存在并发操作');
          historyLock = true;
          try {
            const service = new V3DatasetMigration(catalog);
            if(input.action==='v3.discover') { send(200,await service.discover(workspaceId,input.targetConnectionId)); return; }
            if (input.action === 'v3.preview') {
              for (const [id,p] of v3Previews) if (p.expires < Date.now()) v3Previews.delete(id);
              ensure(v3Previews.size < 8, '迁移预览数量超限');
              const preview = await service.preview(workspaceId), token = randomUUID();
              v3Previews.set(token, { preview, workspaceId, user, version:db.frame.revision, expires:Date.now()+15*60000 });
              send(200, { token, sourceProtocol:preview.evidence.sourceProtocol,sourceDatasetId:preview.evidence.datasetId, commits:Object.keys(preview.evidence.hashes).length,
                tips:preview.evidence.tips, rawHash:preview.evidence.rawHash, businessHash:preview.evidence.businessHash,
                knownWriterIds:preview.evidence.knownWriterIds, counts:Object.fromEntries(Object.entries(preview.evidence.merged).map(([k,v]) => [k,v.length])),
                sourceHistoryRetained:preview.evidence.sourceProtocol!=='LOCAL', independentBackupVerified:false, unknownWritersStopped:false, serverWriteProhibited:false }); return;
            }
            let result;
            if (input.action === 'v3.prepare') {
              const p = v3Previews.get(input.token);
              ensure(p && p.workspaceId === workspaceId && p.user === user && p.expires > Date.now() && p.version === db.frame.revision, '迁移预览过期');
              ensure(input.confirm === (p.preview.evidence.datasetId ?? 'LOCAL') && input.writersStopped === true, '请确认源身份及已停止已知旧客户端；未知设备无法自动发现');
              ensure(!input.descriptorPath || input.descriptorHash,'请选择完整 Descriptor 身份');
              const m = await service.prepare(workspaceId, p.preview, input.targetConnectionId,input.descriptorPath ? { descriptorPath:input.descriptorPath,descriptorHash:input.descriptorHash } : null); v3Previews.delete(input.token); result = service.summary(m);
            } else {
              const m = catalog.v3Migrations.find(m => m.id === input.migrationId && [m.sourceId,m.targetId].includes(workspaceId));
              ensure(m, '迁移记录或工作区不匹配');
              if (input.action === 'v3.resume') result = await service.resume(m.id);
              else if (input.action === 'v3.cancel') result = await service.cancel(m.id);
              else if (input.action === 'v3.audit') result = await service.audit(m.id);
              else throw Error('不支持的 v3 迁移操作');
            }
            send(200, result); return;
          } finally { historyLock = false; }
        }
        if (db.activeV3 && (path.startsWith('/api/migration') || path.startsWith('/api/history/'))) {
          ensure(path.startsWith('/api/history/'), 'v3 不支持 v2 专属迁移');
          ensure(writes === 1 && !catalog.busy.size && input.catalogVersion === catalog.manifest.revision && workspaceId === catalog.manifest.activeId, '历史版本过期或存在并发操作');
          historyLock = true; catalog.busy.add(workspaceId);
          try {
            const service = new V3Maintenance(catalog, workspaceId), action = path.split('/').pop();
            ensure(['check','preview','rollback','archive','archive-restore','cleanup-preview','cleanup'].includes(action), '不支持此 v3 历史操作');
            const method = {check:'audit','archive-restore':'restoreArchive','cleanup-preview':'cleanupPreview'}[action] ?? action;
            const result = await service[method](input, user);
            send(200, publicValue({...result,version:db.frame.revision})); return;
          } finally { historyLock = false; catalog.busy.delete(workspaceId); }
        }
        if (path === '/api/migration' || path === '/api/migration/verify') {
          ensure(writes === 1 && !catalog.busy.size && input.catalogVersion === catalog.manifest.revision && workspaceId === catalog.manifest.activeId, '迁移版本过期或有并发操作');
          historyLock = true;
          try {
            const migration = new DatasetMigration(catalog);
            if (path.endsWith('/verify')) {
              const result = await migration.verify(db, { ...input, sourceId:workspaceId });
              send(200, { verified:true, sourceDatasetId:result.source.datasetId, targetDatasetId:result.target.datasetId, sourceTips:result.source.tips, targetTips:result.target.tips, archive:result.archive.relative, candidate:result.candidate.relative, targetUrl:result.targetUrl });
            } else send(200, publicValue(await migration.action(db, input, user)));
            return;
          }
          finally { historyLock = false; }
        }
        if (path.startsWith('/api/history/')) {
          ensure(writes === 1 && !catalog.busy.size && input.catalogVersion === catalog.manifest.revision && workspaceId === catalog.manifest.activeId, '历史操作版本过期或有并发操作');
          ensure(!catalog.restoreGuards[workspaceId], '恢复异常需先检查并同步');
          history.catalog = catalog;
          historyLock = true;
          try {
            let result;
            // 未绑定工作区也直接进入持久观察，避免预探测列举后再列举时遗漏新路径。
            // 逐提交的 validateDataset 仍由 observe 调用，身份去重不放宽。
            await catalog.network(workspaceId, async engine => {
              if (path.endsWith('/check')) { await engine.observe(); return; }
              if (path.endsWith('/preview')) result = await history.preview(db, engine, input, user);
              else if (path.endsWith('/rollback')) result = await history.rollback(db, engine, input, user);
              else result = await history.archive(db, engine, input, path.endsWith('/compact'));
            }, { probeIdentity: false });
            // 网络包装器结束后绑定入口 revision；确认内部的观察增量单独验证。
            if (result?.token) { const t = history.tokens.get(result.token); t.fingerprint = history.fingerprint(db, t.graph); t.version = db.frame.revision; }
            send(200, publicValue({ ...result, version: db.frame.revision })); return;
          } finally { historyLock = false; }
        }
        else if (path === productivityEditRoute || sharedDecision) {
          if (sharedDecision || input.action === 'productivity.resolve') {
            const decision = sharedDecision ? parseProductivityWrite({ action:'productivity.resolve', ...input }) : input;
            ensure(decision.action === 'productivity.resolve', '未知共享冲突决定');
            const validateContext = () => validateSharedDecision(catalog, db, decision, conflictReviewKey);
            const token = validateContext();
            productivityPersistenceStarted = true;
            // A decision is local. Recheck the same scope inside the Writer transaction.
            await db.activeV3.resolve(decision.choice, token, decision.version, validateContext);
          } else {
            const validateContext = () => validateProductivityContext(catalog, db, input);
            validateContext();
            const edit = productivityEdit(db, input);
            productivityPersistenceStarted = true;
            await db.saveProductivity(edit, { datasetId:input.datasetId, revision:input.version }, validateContext);
          }
          syncServerClient.scheduleAutoSync(workspaceId);
          send(200, { ...productivityStatus(catalog, db, workspaceId), localSaved:true, writeApplied:true }); return;
        }
        else if (path.startsWith('/api/courses/')) {
          const validateCourseContext=()=>{ensure(input.datasetId===db.frame.datasetId&&input.catalogVersion===catalog.manifest.revision&&workspaceId===catalog.manifest.activeId,'课程管理身份或版本过期');db.assertWritable?.();ensure(!catalog.restoreGuards[workspaceId]&&!db.frame.conflict,'恢复保护或冲突期间禁止课程管理写入');};validateCourseContext();
          const edit=courseEditSchema.parse(input.edit),preview=previewCourse(db,edit,input.version);
          if(path.endsWith('/preview')){send(200,preview);return;}
          ensure(input.previewHash===preview.businessHash,'课程预览过期');
          coursePersistenceStarted=true;const result=await db.saveCourseEdit(edit,input.version,validateCourseContext);
          syncServerClient.scheduleAutoSync(workspaceId);
          send(200,{businessHash:result.businessHash,version:db.frame.revision,localSaved:true,dirty:db.dirty(),pending:!!db.frame.pending,receipt:db.frame.receipt,otherDevicesReceived:'unknown'});return;
        }
        else if (path === "/api/edit") {
          await db.edit(input.operation, input.version);
          syncServerClient.scheduleAutoSync(workspaceId);
        }
        else if (path === "/api/refresh" || path === "/api/sync") {
          if (
            syncServerClient.getBinding(workspaceId) &&
            !input.bind &&
            !input.create &&
            !input.discover &&
            input.createShared !== true
          ) {
            const result = await syncServerClient.syncWorkspace(workspaceId, 'fnOS 同步');
            send(200, { ok: true, mode: 'sync-server', workspaceId, version: db.frame.revision, ...result });
            return;
          }
          if (input.createShared === true) {
            ensure(path === '/api/sync' && db.activeV3 && workspaceId === catalog.manifest.activeId &&
              input.catalogVersion === catalog.manifest.revision && input.datasetId === null && !db.frame.datasetId &&
              !input.bind && !input.create && !catalog.restoreGuards[workspaceId], '只能在当前未绑定的独立工作区创建共享效率数据');
            await network(engine => engine.initializeSharedDataset(input.version, { emptyTarget:true }));
            send(200, { ok:true, version:db.frame.revision, datasetId:db.frame.datasetId });
            return;
          }
          const result = await network(engine => engine.synchronize({
            bind: input.bind === true,
            create: input.create === true,
            ...(db.activeV3 ? { discover: input.discover === true, descriptorPath: input.descriptorPath, descriptorHash: input.descriptorHash, descriptorFormat:input.descriptorFormat } : {}),
          }));
          if (input.discover && db.activeV3) { send(200, result); return; }
        }
        else if (path === "/api/resolve") {
          ensure(input.token === `${workspaceId}:${db.conflictToken()}` && db.conflictToken(), '冲突 token 已失效或工作区不匹配');
          await network((engine) =>
            engine.resolve(input.choice, db.conflictToken(), input.version),
          );
        }
        else if (path === "/api/import/preview") {
          const bytes = Buffer.from(input.base64 ?? "", "base64"),
            preview = previewImport(bytes, input.filename, db.frame.local),
            id = randomUUID();
          for (const [id, p] of previews)
            if (p.expires < Date.now()) previews.delete(id);
          ensure(previews.size < 8, "预览过多，请等待过期后再试");
          previews.set(id, {
            preview,
            user,
            workspaceId,
            version: db.frame.revision,
            expires: Date.now() + 15 * 60000,
          });
          send(200, {
            id,
            version: db.frame.revision,
            filename: preview.filename,
            calendarName: preview.calendarName,
            count: preview.occurrences.length,
            warnings: preview.warnings,
            termKey: preview.termKey,
            samples: preview.occurrences.slice(0, 20),
            replacements: db.frame.local.sources.map(source => {
              const old = db.frame.local.imported.filter(row => row.sourceId === source.id);
              const identities = new Set(preview.occurrences.map(row => row.seriesId + '\0' + row.originalStart));
              return { sourceId: source.id, count: old.length, unmatchedTitles: [...new Set(old.filter(row => !identities.has(row.seriesId + '\0' + row.originalStart)).map(row => row.title))] };
            }),
          });
          return;
        } else if (path === "/api/import/cancel") {
          const p = previews.get(input.id);
          ensure(p && p.user === user && p.workspaceId === workspaceId, '导入预览已失效');
          previews.delete(input.id);
        } else if (path === "/api/import/confirm") {
          const p = previews.get(input.id);
          if (!(
            p &&
              p.user === user &&
              p.workspaceId === workspaceId &&
              p.version === input.version &&
              p.expires > Date.now()
          )) { send(409,{error:'导入预览已失效',writeApplied:false});return; }
          await db.tx(
            (f) =>
              commitImport(
                f.local,
                p.preview,
                input.displayName,
                input.targetId ?? null,
              ),
            input.version,
          );
          previews.delete(input.id);
          syncServerClient.scheduleAutoSync(workspaceId);
        } else if (path === "/api/connections/test") {
          send(200, await catalog.test(input)); return;
        } else if (path === "/api/manage") {
          const result = await catalog.manage(input);
          if (catalog.manifest?.activeId) syncServerClient.ensureSocket(catalog.manifest.activeId);
          send(200, { ok: true, ...result, catalogVersion: catalog.manifest.revision }); return;
        }
        send(200, { ok: true, version: db.frame.revision });
        return;
      }
      if (req.method !== "GET") {
        send(405, { error: "仅支持明确的 GET/POST 路由" });
        return;
      }
      // schedule 无 ID 仅用于初次引导；其余数据读取必须明确指定工作区。
      if (path === '/api/sync/discover') {
        send(200, await catalog.discover(u.searchParams.get('workspaceId'), u.searchParams.get('targetConnectionId'))); return;
      }
      if (path === productivityRoute) {
        const input = parseProductivityRead(u.searchParams);
        ensure(!catalog.maintenance, '正在备份恢复；请稍后重试');
        const db = await catalog.load(input.workspaceId);
        const result = readProductivity(catalog, db, input, conflictReviewKey);
        send(200, { ...(input.scope === 'all' ? publicValue(result) : result), writeInFlight: writes > 0 || db.writing > 0 });
        return;
      }
      if (path.startsWith('/api/') && !['/api/sync-server/status', '/api/export/ics', '/api/courses', '/api/maintenance', '/api/agent', '/api/import/rows', '/api/schedule/range', '/api/migration', '/api/history', '/api/history/space', '/api/history/eligibility', '/api/history/snapshot', '/api/history/diff', '/api/history/preview-diff', '/api/schedule', '/api/state', '/api/conflicts', '/api/manage', '/api/directories'].includes(path)) {
        send(404, { error: '不存在' }); return;
      }
      ensure(!catalog.maintenance, '正在备份恢复；请稍后重试');
      const workspaceId = u.searchParams.get("workspaceId") ??
        (path === "/api/schedule" || path === "/api/sync-server/status" ? catalog.manifest.activeId : null);
      const db = path.startsWith('/api/') && !['/api/agent', '/api/manage', '/api/directories'].includes(path) ? await catalog.load(workspaceId) : null;
      if (path === '/api/agent') { ensure(!internal, 'Agent 不能读取管理员审批通道'); send(200, agents.adminSummary()); return; }
      if (path === '/api/export/ics') {
        ensure(!internal, 'ICS 下载仅供管理员浏览器使用');
        validatePageOrigin(req,u.searchParams.get('origin'));
        ensure(!['cross-site','same-site'].includes(req.headers['sec-fetch-site']), '拒绝跨源下载');
        ensure(String(db.frame.revision) === u.searchParams.get('version'), '课表版本已变化，请重新预览');
        const result = exportIcs(db.frame.local, {start:u.searchParams.get('start'),end:u.searchParams.get('end'),zone:u.searchParams.get('zone'),includeEvents:u.searchParams.get('includeEvents')==='true'});
        res.writeHead(200, {'Content-Type':'text/calendar; charset=utf-8','Content-Disposition':`attachment; filename="DormPanel-${result.start}-${result.end}.ics"`, 'Cache-Control':'no-store','X-Content-Type-Options':'nosniff','X-Course-Count':String(result.courseCount),'X-Event-Count':String(result.eventCount)});
        res.end(result.bytes); return;
      }
      if (path === '/api/import/rows') {
        const p = previews.get(u.searchParams.get('id')), offset = Number(u.searchParams.get('offset') ?? 0), limit = Number(u.searchParams.get('limit') ?? 40);
        ensure(p && p.user === user && p.workspaceId === workspaceId && p.expires > Date.now() && p.version === db.frame.revision, '导入预览已失效');
        ensure(Number.isSafeInteger(offset) && offset >= 0 && Number.isSafeInteger(limit) && limit >= 1 && limit <= 100, '预览分页无效');
        send(200, { version:db.frame.revision, total:p.preview.occurrences.length, rows:p.preview.occurrences.slice(offset, offset + limit), next:offset + limit < p.preview.occurrences.length ? offset + limit : null }); return;
      }
      if (path === '/api/maintenance') {
        const protection = catalog.protection(workspaceId), restored = await store.read('restore-result.json');
        send(200, { workspaceId, version:db.frame.revision, catalogVersion:catalog.manifest.revision, datasetId:db.frame.datasetId, restoreGuard:!!catalog.restoreGuards[workspaceId], restorePoisoned:backups.poisoned, restorePreviews:backups.previews.size, lastRestore:restored ? { ok:restored.ok, restoredAt:restored.restoredAt, backupCreatedAt:restored.backupCreatedAt } : null, protection:protection ? { id:protection.id, phase:protection.phase, sourceId:protection.sourceId, targetId:protection.targetId } : null, protocol:db.activeV3 ? 'v3' : 'v2', historyCount:db.activeV3 ? null : Object.keys(db.frame.checkpoint.hashes ?? {}).length, historyCapacity:db.activeV3 ? null : 256, backupCapability:db.activeV3 ? 'DPBK0002' : 'DPBK0001', automaticDelete:false, reclaimedBytes:0, ...(db.activeV3?new V3Maintenance(catalog,workspaceId).summary():{}) }); return;
      }
      const row = db ? catalog.row(workspaceId) : null;
      const c = row?.connectionId ? catalog.connection(row.connectionId) : null;
      const busy = catalog.busy.has(workspaceId);
      if (path === '/api/migration') {
        ensure(workspaceId === catalog.manifest.activeId, '迁移只可访问当前工作区');
        const service = new V3DatasetMigration(catalog);
        send(200, publicValue({ ...new DatasetMigration(catalog).summary(workspaceId),
          v3Records:catalog.v3Migrations.filter(m => [m.sourceId,m.targetId].includes(workspaceId)).map(m => service.summary(m)) })); return;
      }
      if (path.startsWith('/api/history')) {
        if (db.activeV3) {
          const kind = path === '/api/history' ? 'list' : path.split('/').pop();
          const service = new V3Maintenance(catalog,workspaceId);
          const input = Object.fromEntries(u.searchParams);
          send(200, publicValue({...await service.read(kind,input,user),version:db.frame.revision})); return;
        }
        ensure(workspaceId === catalog.manifest.activeId, '历史只可访问当前工作区');
        history.catalog = catalog;
        const g = await cachedGraph(db.frame);
        let result;
        if (path === '/api/history') {
          result = historySummary(db, g);
          if (catalog.protection(workspaceId)) { result.blockers.push('迁移保护 / 退役工作区只读；从换库向导继续'); result.rollbackEnabled = false; }
          if (catalog.restoreGuards[workspaceId]) { result.blockers.push('恢复后尚未验证远端历史，请先检查并同步'); result.rollbackEnabled = false; }
        }
        else if (path.endsWith('/preview-diff')) result = history.previewDiff(db, { workspaceId, token:u.searchParams.get('token'), offset:Number(u.searchParams.get('offset') ?? 0) }, user);
        else if (path.endsWith('/diff')) {
          const from=u.searchParams.get('from'), to=u.searchParams.get('to'), offset=Number(u.searchParams.get('offset') ?? 0);
          result = from==='current' || to==='current'
            ? differences(from==='current' ? db.frame.local : commitAt(g,from).state,to==='current' ? db.frame.local : commitAt(g,to).state,offset)
            : versionDifferences(g,from,to,offset);
        }
        else {
          const state = commitAt(g, u.searchParams.get('id')).state, table = u.searchParams.get('table') ?? 'entries', offset = Number(u.searchParams.get('offset') ?? 0);
          ensure(Object.hasOwn(state, table) && Number.isSafeInteger(offset) && offset >= 0, '快照分页无效');
          result = { table, total: state[table].length, rows: state[table].slice(offset, offset + 40), next: offset + 40 < state[table].length ? offset + 40 : null };
        }
        send(200, publicValue({ ...result, version: db.frame.revision })); return;
      }
      if (path === '/api/sync-server/status') {
        send(200, {
          workspaceId,
          workspaceName: catalog.row(workspaceId).name,
          client: syncServerClient.publicStatus(workspaceId),
          host: syncServerHost.status(),
        });
        return;
      }
      if (path === "/api/manage") { send(200, await catalog.summary()); return; }
      if (path === "/api/directories") {
        send(200, { directories: await catalog.grants.browse(u.searchParams.get('rootId'), u.searchParams.get('relative') ?? '') }); return;
      }
      if(path==='/api/courses'){const result=courses(db,Object.fromEntries(u.searchParams));if(catalog.restoreGuards[workspaceId]){if(result.course)result.course.editable=false;for(const row of result.rows??[])row.editable=false;}send(200,{...result,workspaceId,catalogVersion:catalog.manifest.revision});return;}
      if (path === "/api/state") {
        send(200, {
          workspaceId,
          version: db.frame.revision,
          local: publicValue(db.frame.local),
        });
        return;
      }
      if (path === "/api/conflicts") {
        const f = db.frame,
          result = db.activeV3 ? { conflicts: f.conflict?.conflicts ?? [], details: [], remote: f.conflict?.remote ?? null } : f.conflict ? mergePlan(f.conflict, f.local) : null;
        send(
          200,
          publicValue({
            workspaceId,
            version: f.revision,
            token: db.conflictToken() ? `${workspaceId}:${db.conflictToken()}` : null,
            conflicts: result?.conflicts ?? [],
            details: result?.details ?? [],
            branches: f.conflict?.branches ?? [],
            remote: result?.remote ?? null,
          }),
        );
        return;
      }
      if (path === '/api/schedule/range') {
        const start = date(u.searchParams.get('start')).toString(), end = date(u.searchParams.get('end')).toString(), z = zone(u.searchParams.get('zone') ?? 'Asia/Shanghai');
        const days = date(start).until(date(end)).days;
        ensure(days >= 0 && days <= 30, '日期范围须为 1–31 天');
        const rows = [];
        for (let first = monday(start); first <= end; first = addDays(first, 7)) rows.push(...projectWeek(db.frame.local, first, z).filter(r => r.date >= start && r.date <= end).map(r => ({ ...r, recordType:'course' })));
        // 与周投影使用同一时区，事件保留原毫秒时间与稳定 ID。
        const from = date(start).toZonedDateTime(z).epochMilliseconds, to = date(addDays(end, 1)).toZonedDateTime(z).epochMilliseconds;
        rows.push(...db.frame.local.events.filter(r => Number(r.end) > from && Number(r.start) < to).map(r => ({ ...r, recordType:'event' })));
        rows.sort((a,b) => Number(a.start) - Number(b.start) || a.id.localeCompare(b.id));
        const offset = Number(u.searchParams.get('offset') ?? 0), limit = Number(u.searchParams.get('limit') ?? 40);
        ensure(Number.isSafeInteger(offset) && offset >= 0 && Number.isSafeInteger(limit) && limit >= 1 && limit <= 100, '分页无效');
        // IPC 在统一服务分页；网页调用也必须有界。
        send(200, { workspaceId, version:db.frame.revision, ...(internal ? { rows } : { total:rows.length, rows:rows.slice(offset, offset+limit), next:offset+limit < rows.length ? offset+limit : null }) }); return;
      }
      if (path === "/api/schedule") {
        const pageOrigin = u.searchParams.get("origin");
        if (pageOrigin) validatePageOrigin(req, pageOrigin);
        const z = zone(u.searchParams.get("zone") ?? "Asia/Shanghai"),
          first = monday(
            date(
              u.searchParams.get("date") ??
                new Date().toISOString().slice(0, 10),
            ).toString(),
          ),
          f = db.frame,
          state = f.local;
        const viewError =
          (catalog.restoreGuards[workspaceId] ? '恢复后等待只读验证远端身份和历史；验证前禁止发布' : null) ?? f.error ??
          (c && f.bindingKey && f.bindingKey !== catalog.remote(c).key
            ? "配置与本地绑定不一致；请显式验证同一数据集地址迁移或恢复原配置"
            : null);
        send(
          200,
          publicValue({
            workspaceId,
            workspaceName: row.name,
            protocol: db.activeV3 ? 'v3' : 'v2',
            ...(db.activeV3 ? { descriptor: f.v3.binding, oldHistoryAuditComplete: false, pendingPhase: f.v3.pending?.phase ?? null } : {}),
            writeProtection: catalog.protection(workspaceId) ? '换库保护 / 退役工作区只读；请在历史与版本继续或取消迁移' : null,
            catalogVersion: catalog.manifest.revision,
            writerId: store.identity.writerId,
            csrf: userToken(user, pageOrigin),
            version: f.revision,
            status: !c
              ? "unbound"
              : viewError
                ? "error"
                : f.conflict
                  ? "conflict"
                  : (f.graph?.status ?? "unchecked"),
            error: viewError,
            busy,
            datasetId: f.datasetId,
            checkedAt: f.graph?.checkedAt ?? null,
            cached: !!viewError,
            tips: f.graph?.tips ?? [],
            deferred: f.checkpoint.deferred ?? [],
            historyCount: db.activeV3 ? null : Object.keys(f.checkpoint.hashes ?? {}).length,
            localSaved: true,
            dirty: db.dirty(),
            pending: !!f.pending,
            published: f.receipt,
            conflict: !!f.conflict,
            first,
            zone: z,
            profiles: state.profiles,
            sources: state.sources,
            courses: projectWeek(state, first, z),
            events: state.events,
            syncServer: syncServerClient.publicStatus(workspaceId),
          }),
        );
        return;
      }
      const files = {
        "": ["index.html", "text/html; charset=utf-8"],
        "/": ["index.html", "text/html; charset=utf-8"],
        "/course-management.js": ["course-management.js", "text/javascript; charset=utf-8"],
        "/productivity.js": ["productivity.js", "text/javascript; charset=utf-8"],
        "/sync-server.js": ["sync-server.js", "text/javascript; charset=utf-8"],
        "/app.js": ["app.js", "text/javascript; charset=utf-8"],
        "/agent-hub.html": ["agent-hub.html", "text/html; charset=utf-8"],
        "/agent-receipts.js": ["agent-receipts.js", "text/javascript; charset=utf-8"],
        "/agent-hub.js": ["agent-hub.js", "text/javascript; charset=utf-8"],
        "/feedback.js": ["feedback.js", "text/javascript; charset=utf-8"],
        "/sync-status.js": ["sync-status.js", "text/javascript; charset=utf-8"],
        "/style.css": ["style.css", "text/css; charset=utf-8"],
      };
      if (files[path]) {
        const [name, type] = files[path];
        send(200, await readFile(join(webDir, name)), type);
        return;
      }
      send(404, { error: "不存在" });
    } catch (e) {
      const message=String(e.message ?? '操作失败');
      const sensitive=/\b(?:ENOENT|EACCES|EPERM|EIO|ERR_SQLITE|SQLITE_[A-Z_]+)\b|\/(?:data|var|vol\d+|home|proc|tmp)\/|[A-Za-z]:\\|password=|token=/i.test(message+' '+(e.code ?? ''));
      send(/过期|变化|失效/.test(message) ? 409 : 400, { error:sensitive ? '存储或访问验证失败；数据与恢复证据已保留，敏感位置已隐藏' : message.slice(0,500),
        ...(requestPath === productivityEditRoute || sharedDecision ? { writeApplied:!productivityPersistenceStarted || rejectedBeforePersistence(e) ? false : null } : {}),
        ...(['/api/edit','/api/courses/save','/api/import/confirm'].includes(requestPath) && (rejectedBeforePersistence(e)||requestPath==='/api/courses/save'&&!coursePersistenceStarted) ? {writeApplied:false} : {}) });
    } finally {
      if (writing) writes--; requests--;
      if (requests === 0) catalog.prune();
    }
  };
  const dispatch = async (method, path, input) => {
    const query = method === 'GET' ? '?' + new URLSearchParams(Object.entries(input).filter(([,v]) => v != null).map(([k,v]) => [k, String(v)])) : '';
    const req = Readable.from(method === 'POST' ? [Buffer.from(json(input))] : []);
    Object.assign(req, { method, url:PREFIX + path + query, headers:{ 'content-type':'application/json' }, socket:{}, rawHeaders:[] });
    let status, data;
    await handle(req, { writeHead:s => { status = s; }, end:b => { data = JSON.parse(b); } }, true);
    return { status, data };
  };
  agents = await AgentService.open({ store, hub, workflows, catalog:() => catalog, dispatch, approvalSummary:async (operation, input) => {
    if (operation === 'todo.deleteList') {
      const db = await catalog.load(input.workspaceId);
      validateProductivityContext(catalog, db, input);
      const detail = readProductivity(catalog, db, { ...input, view:'todo.get' });
      editProductivity(db.frame.local, productivityEdit(db, { ...input, action:operation }));
      return { listName:detail.list.name, taskCount:detail.list.total,
        taskIdsHash:createHash('sha256').update(json([...input.taskIds].sort())).digest('hex'),
        scope:'删除此清单及指定的完整任务集合' };
    }
    if(operation==='endpoint.confirm') {
      await catalog.load(input.workspaceId);
      return new V3EndpointMove(catalog,input.workspaceId).status(input.token,'agent-package-os');
    }
    if(operation==='migration.v3-prepare') {
      const p=v3Previews.get(input.token); ensure(p && p.user==='agent-package-os' && p.workspaceId===input.workspaceId && p.expires>Date.now(),'迁移预览已失效');
      return {sourceProtocol:p.preview.evidence.sourceProtocol,sourceDatasetId:p.preview.evidence.datasetId,rawHash:p.preview.evidence.rawHash,
        knownWriterIds:p.preview.evidence.knownWriterIds,targetConnectionId:input.targetConnectionId ?? catalog.row(input.workspaceId).connectionId,
        targetDescriptor:input.descriptorPath ? {path:input.descriptorPath,hash:input.descriptorHash} : null,
        scope:'持久暂停本机源 Writer，保留完整 RAW、基线和提交证据；未知旧客户端与服务端停写未被证明'};
    }
    if(['migration.v3-resume','migration.v3-cancel'].includes(operation)) {
      const m=catalog.v3Migrations.find(m=>m.id===input.migrationId && [m.sourceId,m.targetId].includes(input.workspaceId));
      ensure(m,'迁移记录不存在'); return new V3DatasetMigration(catalog).summary(m);
    }
    if (operation === 'backups.restore') {
      const p = backups.previews.get(input.token);
      ensure(p && p.user === 'agent-package-os' && p.expires > Date.now(), '恢复预览已失效');
      return { createdAt:p.manifest.createdAt, appVersion:p.manifest.appVersion, workspaceCount:p.manifest.workspaceCount, fileCount:p.manifest.files.length, dependencies:p.manifest.dependencies, scope:'完整应用状态覆盖；恢复后重新验证外部历史' };
    }
    if(operation==='history.cleanup') {
      const db=await catalog.load(input.workspaceId);ensure(db.activeV3,'仅支持 v3 本地快照整理');
      const service=new V3Maintenance(catalog,input.workspaceId);service.local();const p=service.meta.get('cleanupPreview',input.token);
      ensure(p && p.user==='agent-package-os' && p.expires>Date.now() && p.fingerprint===service.snapshotPlan().fingerprint,'清理预览已失效');
      const count=p.candidates.length, indices=[...new Set([0,Math.floor(count/2),count-1])].filter(i=>i>=0 && i<count), previous=service.meta.get('cleanupAudit',input.token);
      // The full plan stays in SQLite and is revalidated on execution. Approval
      // records retain their existing 16 KiB bound, including all parameters.
      return {workspaceId:input.workspaceId,version:p.version,expires:p.expires,candidateCount:count,
        estimatedReusableBytes:p.estimatedReusableBytes,planFingerprint:p.fingerprint,
        candidateSetHash:createHash('sha256').update(json(p.candidates)).digest('hex'),
        candidateSample:indices.map(i=>({key:p.candidates[i].key,bytes:p.candidates[i].bytes})),sampleOnly:true,
        phase:previous?.status??'PREVIEW',alreadyRemovedRows:previous?.rowsRemoved??0,
        scope:'仅整理此 Token 对应的完整私有无引用 RAW 快照计划；样本不是执行集合，保留缓存 witness/pin、业务状态和全部远端历史'};
    }
    if (operation === 'history.rollback') {
      const db = await catalog.load(input.workspaceId);
      const p = db.activeV3 ? new V3Maintenance(catalog,input.workspaceId).previewRecord(input.token,'agent-package-os') : history.tokens.get(input.token);
      ensure(p && p.user === 'agent-package-os' && p.target === input.target && p.workspaceId === input.workspaceId && p.expires > Date.now(), '回退预览已失效');
      return {workspaceId:p.workspaceId,target:p.target,...(db.activeV3?{fingerprint:p.fingerprint}:{graph:p.graph}),version:p.version,expires:p.expires,scope:'发布新的完整回退快照，保留旧历史'};
    }
    return { scope:operation.startsWith('migration.') ? '按现有迁移保护验证执行；设备声明仅为管理员登记，非自动发现证明' : '输出至已授权目录，不删除旧库' };
  } });
  if (workflows) workflows.ipcAllowed = () => agents.state.permissions.includes('ai-control');
  if (hub) hub.businessEvents = () => agents.observationEvents();
  const agentServer = agents.createServer();
  const server = http.createServer((req, res) => handle(req, res));
  server.once('listening', () => {
    hubObservation?.start();
    workflows?.start();
  });
  server.once('close', () => {
    syncServerClient.close();
    void syncServerHost.close().catch(() => {});
    hub?.mobileListener?.close();
    hubObservation?.stop();
    workflows?.stop();
    void backups.close().then(() => catalog.close()).catch(() => {});
  });
  server.requestTimeout = 65000;
  server.headersTimeout = 10000;
  return { server, agentServer, agents, hub, refresh, store, backups, syncServerClient, syncServerHost, get catalog() { return catalog; }, get db() { return catalog.db(catalog.manifest.activeId); } };
}
if (process.argv[1] === fileURLToPath(import.meta.url)) {
  process.umask(0o077);
  const socket = process.env.SOCKET_PATH;
  ensure(
    socket && process.env.TRIM_PKGVAR && process.env.TRIM_PKGETC && process.env.DORMPANEL_WRITER_LOCK === '1',
    "需要 fnOS 运行环境",
  );
  const app = await createApp({
    dataDir: process.env.TRIM_PKGVAR,
    configPath: join(process.env.TRIM_PKGETC, "webdav.json"),
    authorizedRoots: [
      ...(process.env.TRIM_DATA_SHARE_PATHS ?? '').split(':').filter(Boolean).map(path => ({ id: 'resource-' + createHash('sha256').update(path).digest('hex'), name: 'fnOS 应用共享目录', path, systemResource: true })),
      ...(process.env.TRIM_DATA_ACCESSIBLE_PATHS ?? '').split(':').filter(Boolean).map(path => ({ id: 'authorized-' + createHash('sha256').update(path).digest('hex'), name: 'fnOS 用户授权目录：' + path, path })),
    ],
  });
  await new Promise((resolve, reject) => {
    app.server.once("error", reject);
    app.server.listen(socket, resolve);
  });
  await chmod(socket, 0o600);
  const agentSocket = join(dirname(socket), 'agent.sock');
  // 同一进程、同一启动锁；新 Socket 不出现在 fnOS gateway 配置。
  await unlink(agentSocket).catch(e => { if (e.code !== 'ENOENT') throw e; });
  await new Promise((resolve, reject) => { app.agentServer.once('error', reject); app.agentServer.listen(agentSocket, resolve); });
  await chmod(agentSocket, 0o600);
  const ready = join(process.env.TRIM_PKGVAR, "socket.ready");
  if (app.hub) {
    try { app.hub.mobileListener = await startHubListener(app.hub); }
    catch { process.stderr.write('Agent Hub LAN listener unavailable\n'); }
  }
  await writeFile(ready, String(process.pid), { mode: 0o600 });
  process.on("SIGTERM", () => {
    app.agentServer.close();
    app.agentServer.closeAllConnections();
    app.server.close(async () => {
      await app.backups.close();
      await unlink(agentSocket).catch(() => {});
      await unlink(socket).catch(() => {});
      await unlink(ready).catch(() => {});
      process.exit(0);
    });
    setTimeout(() => process.exit(1), 5000).unref();
  });
}
