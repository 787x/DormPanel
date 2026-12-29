import { existsSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { ensure } from './protocol.mjs';

const HOST_CONFIG_FILE = 'sync-server-host.json';
const __dirname = dirname(fileURLToPath(import.meta.url));

function resolveSyncServerPaths() {
  // 1. 打包到 FPK 后的内置路径：app/server/sync-server/
  const embeddedRoot = resolve(__dirname, '../sync-server');
  if (existsSync(join(embeddedRoot, 'src/server.mjs'))) {
    return {
      serverMod: pathToFileURL(join(embeddedRoot, 'src/server.mjs')).href,
      authMod: pathToFileURL(join(embeddedRoot, 'src/auth.mjs')).href,
      webDir: join(embeddedRoot, 'web'),
    };
  }
  // 2. 仓库开发态路径：../../sync-server/
  const repoRoot = resolve(__dirname, '../../sync-server');
  if (existsSync(join(repoRoot, 'src/server.mjs'))) {
    return {
      serverMod: pathToFileURL(join(repoRoot, 'src/server.mjs')).href,
      authMod: pathToFileURL(join(repoRoot, 'src/auth.mjs')).href,
      webDir: join(repoRoot, 'web'),
    };
  }
  return null;
}

function defaultHostConfig() {
  return {
    schema: 1,
    enabled: false,
    host: '0.0.0.0',
    port: 8780,
    publicUrl: 'http://127.0.0.1:8780',
    secureCookie: false,
  };
}

function validateHostConfig(input, current) {
  const next = {
    schema: 1,
    enabled: input.enabled !== undefined ? Boolean(input.enabled) : current.enabled,
    host: input.host !== undefined ? String(input.host).trim() : current.host,
    port: input.port !== undefined ? Number(input.port) : current.port,
    publicUrl: input.publicUrl !== undefined ? String(input.publicUrl).trim().replace(/\/+$/, '') : current.publicUrl,
    secureCookie: input.secureCookie !== undefined ? Boolean(input.secureCookie) : current.secureCookie,
  };
  ensure(next.host.length > 0 && next.host.length <= 128 && !/\s/.test(next.host), '监听地址无效');
  ensure(Number.isInteger(next.port) && next.port >= 1024 && next.port <= 65535, '监听端口需在 1024 到 65535 之间');
  if (next.publicUrl) {
    let parsed;
    try {
      parsed = new URL(next.publicUrl);
    } catch {
      throw new Error('对外访问地址格式无效（需以 http:// 或 https:// 开头）');
    }
    ensure(['http:', 'https:'].includes(parsed.protocol), '对外访问地址需以 http:// 或 https:// 开头');
    ensure(!parsed.username && !parsed.password, '对外访问地址不能包含账号密码');
  }
  return next;
}

/**
 * fnOS FPK 内置协同同步服务器宿主管理器。
 * 默认关闭；开启后在 FPK 私有数据目录下独立运行 sync-server（SQLite + REST + WebSocket + 响应式 Web UI），
 * 允许 X08E / Android Phone / iOS 浏览器直接将 NAS FPK 作为中心协同服务器。
 */
export class SyncServerHostManager {
  constructor({ store, dataDir }) {
    this.store = store;
    this.dataDir = dataDir;
    this.config = defaultHostConfig();
    this.instance = null;
    this.authHelpers = null;
    this.listeningAddress = null;
    this.lastError = '';
    this.queue = Promise.resolve();
  }

  async init() {
    const saved = await this.store.read(HOST_CONFIG_FILE);
    if (saved && saved.schema === 1) {
      try {
        this.config = validateHostConfig(saved, defaultHostConfig());
      } catch {
        this.config = defaultHostConfig();
      }
    }
    if (this.config.enabled) {
      await this.start().catch((err) => {
        this.lastError = err.message || '启动内置协同服务器失败';
      });
    }
    return this;
  }

  _enqueue(fn) {
    const task = this.queue.then(fn);
    this.queue = task.catch(() => {});
    return task;
  }

  async start() {
    return this._enqueue(async () => {
      if (this.instance) return this.status();
      const paths = resolveSyncServerPaths();
      ensure(paths, '未找到内置 sync-server 模块，请先构建或检查安装目录');
      const [{ createSyncServer }, authMod] = await Promise.all([
        import(paths.serverMod),
        import(paths.authMod),
      ]);
      this.authHelpers = authMod;
      const dbPath = join(this.dataDir, 'sync-server-data', 'dormpanel-sync.sqlite');
      const app = await createSyncServer({
        dbPath,
        webDir: paths.webDir,
        publicUrl: this.config.publicUrl || `http://127.0.0.1:${this.config.port}`,
        secureCookie: this.config.secureCookie,
      });
      try {
        this.listeningAddress = await app.listen(this.config.port, this.config.host);
        this.instance = app;
        this.lastError = '';
      } catch (err) {
        await app.close().catch(() => {});
        this.lastError = err.message || '监听端口失败';
        throw err;
      }
      return this.status();
    });
  }

  async stop() {
    return this._enqueue(async () => {
      if (!this.instance) return this.status();
      const app = this.instance;
      this.instance = null;
      this.listeningAddress = null;
      await app.close().catch(() => {});
      return this.status();
    });
  }

  async configure(input) {
    const next = validateHostConfig(input, this.config);
    const changed =
      next.host !== this.config.host ||
      next.port !== this.config.port ||
      next.publicUrl !== this.config.publicUrl ||
      next.secureCookie !== this.config.secureCookie;
    const wasEnabled = this.config.enabled;
    this.config = next;
    await this.store.save(HOST_CONFIG_FILE, this.config);

    if (!next.enabled) {
      await this.stop();
      this.lastError = '';
      return this.status();
    }
    if (wasEnabled && changed && this.instance) {
      await this.stop();
    }
    await this.start();
    return this.status();
  }

  status() {
    const running = Boolean(this.instance);
    const out = {
      available: Boolean(resolveSyncServerPaths()),
      enabled: this.config.enabled,
      running,
      host: this.config.host,
      port: this.listeningAddress?.port ?? this.config.port,
      publicUrl: this.config.publicUrl || `http://127.0.0.1:${this.listeningAddress?.port ?? this.config.port}`,
      secureCookie: this.config.secureCookie,
      lastError: this.lastError,
      needsSetup: false,
      allowRegistration: false,
      users: [],
      spaces: [],
      devices: [],
    };
    if (this.instance) {
      const db = this.instance.db;
      out.needsSetup = db.userCount() === 0;
      out.allowRegistration = db.getSetting('allow_registration') === 'true';
      out.users = db.listUsers();
      out.spaces = out.users.flatMap((u) =>
        db.listSpacesForUser(u.id).map((s) => ({ ...s, ownerUsername: u.username })),
      );
      out.devices = out.users.flatMap((u) =>
        db.listDevicesForUser(u.id).map((d) => ({ ...d, ownerUsername: u.username })),
      );
    }
    return out;
  }

  async setupAdmin({ username, password, displayName }) {
    ensure(this.instance && this.authHelpers, '请先开启内置协同服务器');
    const db = this.instance.db;
    ensure(db.userCount() === 0, '内置协同服务器已完成初始化');
    const cleanUser = this.authHelpers.validateUsername(username);
    const passwordHash = this.authHelpers.hashPassword(password);
    const created = db.createUser({
      username: cleanUser,
      displayName: String(displayName || cleanUser).trim().slice(0, 64) || cleanUser,
      passwordHash,
      role: 'admin',
    });
    return { user: created.user, space: created.defaultSpace, status: this.status() };
  }

  async updateSettings({ allowRegistration }) {
    ensure(this.instance, '请先开启内置协同服务器');
    if (allowRegistration !== undefined) {
      this.instance.db.setSetting('allow_registration', allowRegistration ? 'true' : 'false');
    }
    return this.status();
  }

  async createPairing({ spaceId }) {
    ensure(this.instance && this.authHelpers, '请先开启内置协同服务器');
    const db = this.instance.db;
    const space = db.getSpace(String(spaceId || ''));
    ensure(space, '目标课表空间不存在');
    const pairing = this.authHelpers.issuePairing(db, {
      userId: space.ownerUserId,
      spaceId: space.id,
    });
    return {
      code: pairing.code,
      expiresAt: pairing.expiresAt,
      spaceId: space.id,
      spaceName: space.name,
      serverUrl: this.config.publicUrl || `http://127.0.0.1:${this.listeningAddress?.port ?? this.config.port}`,
    };
  }

  async revokeDevice(deviceId) {
    ensure(this.instance, '请先开启内置协同服务器');
    const db = this.instance.db;
    const users = db.listUsers();
    let revoked = false;
    for (const u of users) {
      if (db.revokeDevice(deviceId, u.id)) {
        revoked = true;
        break;
      }
    }
    ensure(revoked, '设备不存在或已吊销');
    this.instance.wsHub.kickDevice(deviceId);
    return this.status();
  }

  async close() {
    await this.stop();
  }
}
