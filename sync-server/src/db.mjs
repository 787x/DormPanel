import { DatabaseSync } from 'node:sqlite';
import { mkdirSync } from 'node:fs';
import { dirname } from 'node:path';
import { randomUUID } from 'node:crypto';
import { emptyState, computeBusinessHash, serializeState, deserializeState } from './domain.mjs';

export class SyncDatabase {
  constructor(dbPath) {
    mkdirSync(dirname(dbPath), { recursive: true });
    this.db = new DatabaseSync(dbPath);
    this.db.exec(`
      PRAGMA journal_mode = WAL;
      PRAGMA foreign_keys = ON;
      PRAGMA busy_timeout = 5000;

      CREATE TABLE IF NOT EXISTS server_settings (
        key TEXT PRIMARY KEY,
        value TEXT NOT NULL
      );

      CREATE TABLE IF NOT EXISTS users (
        id TEXT PRIMARY KEY,
        username TEXT NOT NULL UNIQUE COLLATE NOCASE,
        display_name TEXT NOT NULL,
        password_hash TEXT NOT NULL,
        role TEXT NOT NULL CHECK(role IN ('admin', 'user')),
        disabled INTEGER NOT NULL DEFAULT 0,
        created_at INTEGER NOT NULL
      );

      CREATE TABLE IF NOT EXISTS spaces (
        id TEXT PRIMARY KEY,
        owner_user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        name TEXT NOT NULL,
        current_revision INTEGER NOT NULL DEFAULT 0,
        business_hash TEXT NOT NULL,
        state_json TEXT NOT NULL,
        created_at INTEGER NOT NULL,
        updated_at INTEGER NOT NULL
      );
      CREATE INDEX IF NOT EXISTS idx_spaces_owner ON spaces(owner_user_id);

      CREATE TABLE IF NOT EXISTS space_revisions (
        space_id TEXT NOT NULL REFERENCES spaces(id) ON DELETE CASCADE,
        revision INTEGER NOT NULL,
        parent_revision INTEGER NOT NULL,
        author_user_id TEXT NOT NULL,
        device_id TEXT,
        client_mutation_id TEXT,
        summary TEXT NOT NULL DEFAULT '',
        merge_note TEXT NOT NULL DEFAULT '',
        business_hash TEXT NOT NULL,
        state_json TEXT NOT NULL,
        created_at INTEGER NOT NULL,
        PRIMARY KEY (space_id, revision)
      );
      CREATE UNIQUE INDEX IF NOT EXISTS idx_revisions_mutation
        ON space_revisions(space_id, client_mutation_id)
        WHERE client_mutation_id IS NOT NULL;

      CREATE TABLE IF NOT EXISTS devices (
        id TEXT PRIMARY KEY,
        user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        space_id TEXT REFERENCES spaces(id) ON DELETE SET NULL,
        name TEXT NOT NULL,
        platform TEXT NOT NULL DEFAULT 'other',
        token_hash TEXT NOT NULL UNIQUE,
        last_seen_at INTEGER NOT NULL,
        revoked_at INTEGER,
        created_at INTEGER NOT NULL
      );
      CREATE INDEX IF NOT EXISTS idx_devices_user ON devices(user_id);

      CREATE TABLE IF NOT EXISTS pairing_codes (
        code TEXT PRIMARY KEY,
        user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        space_id TEXT NOT NULL REFERENCES spaces(id) ON DELETE CASCADE,
        expires_at INTEGER NOT NULL,
        used_at INTEGER,
        created_at INTEGER NOT NULL
      );

      CREATE TABLE IF NOT EXISTS sessions (
        id TEXT PRIMARY KEY,
        user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        token_hash TEXT NOT NULL UNIQUE,
        csrf_token TEXT NOT NULL,
        expires_at INTEGER NOT NULL,
        created_at INTEGER NOT NULL
      );
    `);

    if (!this.getSetting('allow_registration')) {
      this.setSetting('allow_registration', 'false');
    }
    if (!this.getSetting('history_retention_count')) {
      this.setSetting('history_retention_count', '200');
    }
  }

  close() {
    this.db.close();
  }

  transaction(fn) {
    this.db.exec('BEGIN IMMEDIATE');
    try {
      const result = fn();
      this.db.exec('COMMIT');
      return result;
    } catch (error) {
      try {
        this.db.exec('ROLLBACK');
      } catch {
        // ignore rollback error
      }
      throw error;
    }
  }

  getSetting(key) {
    const row = this.db.prepare('SELECT value FROM server_settings WHERE key = ?').get(key);
    return row ? row.value : null;
  }

  setSetting(key, value) {
    this.db
      .prepare('INSERT INTO server_settings(key, value) VALUES(?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value')
      .run(key, String(value));
  }

  userCount() {
    return this.db.prepare('SELECT COUNT(*) AS c FROM users').get().c;
  }

  createUser({ username, displayName, passwordHash, role = 'user', initialSpaceName = '我的课表' }) {
    return this.transaction(() => {
      const now = Date.now();
      const userId = randomUUID();
      this.db
        .prepare(
          'INSERT INTO users(id, username, display_name, password_hash, role, disabled, created_at) VALUES(?, ?, ?, ?, ?, 0, ?)',
        )
        .run(userId, username, displayName || username, passwordHash, role, now);
      const space = this._createSpaceInternal({
        ownerUserId: userId,
        name: initialSpaceName,
        initialState: emptyState(),
        authorUserId: userId,
        summary: '初始化空间',
      });
      return {
        user: this.getUserById(userId),
        defaultSpace: space,
      };
    });
  }

  getUserById(id) {
    return this.db
      .prepare('SELECT id, username, display_name AS displayName, role, disabled, created_at AS createdAt FROM users WHERE id = ?')
      .get(id) ?? null;
  }

  getUserWithPasswordByUsername(username) {
    return this.db
      .prepare(
        'SELECT id, username, display_name AS displayName, password_hash AS passwordHash, role, disabled, created_at AS createdAt FROM users WHERE username = ?',
      )
      .get(username) ?? null;
  }

  listUsers() {
    return this.db
      .prepare(
        `SELECT u.id, u.username, u.display_name AS displayName, u.role, u.disabled, u.created_at AS createdAt,
                (SELECT COUNT(*) FROM spaces s WHERE s.owner_user_id = u.id) AS spaceCount,
                (SELECT COUNT(*) FROM devices d WHERE d.user_id = u.id AND d.revoked_at IS NULL) AS deviceCount
         FROM users u ORDER BY u.created_at ASC`,
      )
      .all();
  }

  updateUser(id, { displayName, role, disabled, passwordHash }) {
    const sets = [];
    const params = [];
    if (displayName !== undefined) {
      sets.push('display_name = ?');
      params.push(displayName);
    }
    if (role !== undefined) {
      sets.push('role = ?');
      params.push(role);
    }
    if (disabled !== undefined) {
      sets.push('disabled = ?');
      params.push(disabled ? 1 : 0);
    }
    if (passwordHash !== undefined) {
      sets.push('password_hash = ?');
      params.push(passwordHash);
    }
    if (!sets.length) return this.getUserById(id);
    params.push(id);
    this.db.prepare(`UPDATE users SET ${sets.join(', ')} WHERE id = ?`).run(...params);
    return this.getUserById(id);
  }

  _createSpaceInternal({ ownerUserId, name, initialState, authorUserId, deviceId = null, summary = '创建空间' }) {
    const now = Date.now();
    const spaceId = randomUUID();
    const state = initialState ?? emptyState();
    const hash = computeBusinessHash(state);
    const json = serializeState(state);
    this.db
      .prepare(
        `INSERT INTO spaces(id, owner_user_id, name, current_revision, business_hash, state_json, created_at, updated_at)
         VALUES(?, ?, ?, 1, ?, ?, ?, ?)`,
      )
      .run(spaceId, ownerUserId, name, hash, json, now, now);
    this.db
      .prepare(
        `INSERT INTO space_revisions(space_id, revision, parent_revision, author_user_id, device_id, client_mutation_id, summary, merge_note, business_hash, state_json, created_at)
         VALUES(?, 1, 0, ?, ?, NULL, ?, '', ?, ?, ?)`,
      )
      .run(spaceId, authorUserId, deviceId, summary, hash, json, now);
    return {
      id: spaceId,
      ownerUserId,
      name,
      currentRevision: 1,
      businessHash: hash,
      createdAt: now,
      updatedAt: now,
    };
  }

  createSpace({ ownerUserId, name, initialState = null, authorUserId, deviceId = null, summary = '创建空间' }) {
    return this.transaction(() =>
      this._createSpaceInternal({ ownerUserId, name, initialState, authorUserId: authorUserId ?? ownerUserId, deviceId, summary }),
    );
  }

  listSpacesForUser(userId) {
    return this.db
      .prepare(
        `SELECT id, owner_user_id AS ownerUserId, name, current_revision AS currentRevision,
                business_hash AS businessHash, created_at AS createdAt, updated_at AS updatedAt
         FROM spaces WHERE owner_user_id = ? ORDER BY created_at ASC`,
      )
      .all(userId);
  }

  getSpace(spaceId) {
    const row = this.db
      .prepare(
        `SELECT id, owner_user_id AS ownerUserId, name, current_revision AS currentRevision,
                business_hash AS businessHash, state_json AS stateJson, created_at AS createdAt, updated_at AS updatedAt
         FROM spaces WHERE id = ?`,
      )
      .get(spaceId);
    if (!row) return null;
    return {
      id: row.id,
      ownerUserId: row.ownerUserId,
      name: row.name,
      currentRevision: row.currentRevision,
      businessHash: row.businessHash,
      state: deserializeState(row.stateJson),
      createdAt: row.createdAt,
      updatedAt: row.updatedAt,
    };
  }

  renameSpace(spaceId, name) {
    this.db.prepare('UPDATE spaces SET name = ?, updated_at = ? WHERE id = ?').run(name, Date.now(), spaceId);
    const row = this.db
      .prepare(
        'SELECT id, owner_user_id AS ownerUserId, name, current_revision AS currentRevision, business_hash AS businessHash, created_at AS createdAt, updated_at AS updatedAt FROM spaces WHERE id = ?',
      )
      .get(spaceId);
    return row ?? null;
  }

  deleteSpace(spaceId) {
    this.db.prepare('DELETE FROM spaces WHERE id = ?').run(spaceId);
  }

  getRevision(spaceId, revision) {
    const row = this.db
      .prepare(
        `SELECT space_id AS spaceId, revision, parent_revision AS parentRevision, author_user_id AS authorUserId,
                device_id AS deviceId, client_mutation_id AS clientMutationId, summary, merge_note AS mergeNote,
                business_hash AS businessHash, state_json AS stateJson, created_at AS createdAt
         FROM space_revisions WHERE space_id = ? AND revision = ?`,
      )
      .get(spaceId, revision);
    if (!row) return null;
    return {
      ...row,
      state: deserializeState(row.stateJson),
    };
  }

  findMutation(spaceId, clientMutationId) {
    if (!clientMutationId) return null;
    const row = this.db
      .prepare(
        `SELECT revision, parent_revision AS parentRevision, summary, merge_note AS mergeNote,
                business_hash AS businessHash, state_json AS stateJson, created_at AS createdAt
         FROM space_revisions WHERE space_id = ? AND client_mutation_id = ?`,
      )
      .get(spaceId, clientMutationId);
    if (!row) return null;
    return {
      ...row,
      state: deserializeState(row.stateJson),
    };
  }

  listRevisions(spaceId, { limit = 50, beforeRevision = null } = {}) {
    const capped = Math.max(1, Math.min(200, Number(limit) || 50));
    if (beforeRevision != null) {
      return this.db
        .prepare(
          `SELECT r.revision, r.parent_revision AS parentRevision, r.author_user_id AS authorUserId,
                  u.display_name AS authorName, r.device_id AS deviceId, d.name AS deviceName,
                  r.summary, r.merge_note AS mergeNote, r.business_hash AS businessHash, r.created_at AS createdAt
           FROM space_revisions r
           LEFT JOIN users u ON u.id = r.author_user_id
           LEFT JOIN devices d ON d.id = r.device_id
           WHERE r.space_id = ? AND r.revision < ?
           ORDER BY r.revision DESC LIMIT ?`,
        )
        .all(spaceId, beforeRevision, capped);
    }
    return this.db
      .prepare(
        `SELECT r.revision, r.parent_revision AS parentRevision, r.author_user_id AS authorUserId,
                u.display_name AS authorName, r.device_id AS deviceId, d.name AS deviceName,
                r.summary, r.merge_note AS mergeNote, r.business_hash AS businessHash, r.created_at AS createdAt
         FROM space_revisions r
         LEFT JOIN users u ON u.id = r.author_user_id
         LEFT JOIN devices d ON d.id = r.device_id
         WHERE r.space_id = ?
         ORDER BY r.revision DESC LIMIT ?`,
      )
      .all(spaceId, capped);
  }

  commitSpaceRevision({
    spaceId,
    parentRevision,
    authorUserId,
    deviceId = null,
    clientMutationId = null,
    summary = '',
    mergeNote = '',
    nextState,
  }) {
    const now = Date.now();
    const hash = computeBusinessHash(nextState);
    const json = serializeState(nextState);
    const nextRevision = parentRevision + 1;
    this.db
      .prepare(
        `INSERT INTO space_revisions(space_id, revision, parent_revision, author_user_id, device_id, client_mutation_id, summary, merge_note, business_hash, state_json, created_at)
         VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`,
      )
      .run(spaceId, nextRevision, parentRevision, authorUserId, deviceId, clientMutationId, summary, mergeNote, hash, json, now);
    this.db
      .prepare('UPDATE spaces SET current_revision = ?, business_hash = ?, state_json = ?, updated_at = ? WHERE id = ?')
      .run(nextRevision, hash, json, now, spaceId);

    // 保留最近 N 个历史快照及初始 revision=1，避免磁盘无限膨胀
    const retention = Math.max(50, Number(this.getSetting('history_retention_count')) || 200);
    if (nextRevision > retention + 20) {
      this.db
        .prepare('DELETE FROM space_revisions WHERE space_id = ? AND revision > 1 AND revision < ?')
        .run(spaceId, nextRevision - retention);
    }

    return {
      revision: nextRevision,
      businessHash: hash,
      updatedAt: now,
      summary,
      mergeNote,
      state: nextState,
    };
  }

  createSession({ userId, tokenHash, csrfToken, expiresAt }) {
    const id = randomUUID();
    const now = Date.now();
    this.db
      .prepare('INSERT INTO sessions(id, user_id, token_hash, csrf_token, expires_at, created_at) VALUES(?, ?, ?, ?, ?, ?)')
      .run(id, userId, tokenHash, csrfToken, expiresAt, now);
    return { id, userId, csrfToken, expiresAt };
  }

  getSessionByTokenHash(tokenHash) {
    const row = this.db
      .prepare(
        `SELECT s.id, s.user_id AS userId, s.csrf_token AS csrfToken, s.expires_at AS expiresAt,
                u.username, u.display_name AS displayName, u.role, u.disabled
         FROM sessions s JOIN users u ON u.id = s.user_id
         WHERE s.token_hash = ?`,
      )
      .get(tokenHash);
    if (!row) return null;
    if (row.expiresAt < Date.now() || row.disabled) {
      this.db.prepare('DELETE FROM sessions WHERE id = ?').run(row.id);
      return null;
    }
    return row;
  }

  deleteSession(id) {
    this.db.prepare('DELETE FROM sessions WHERE id = ?').run(id);
  }

  createDevice({ userId, spaceId, name, platform, tokenHash }) {
    const id = randomUUID();
    const now = Date.now();
    this.db
      .prepare(
        `INSERT INTO devices(id, user_id, space_id, name, platform, token_hash, last_seen_at, revoked_at, created_at)
         VALUES(?, ?, ?, ?, ?, ?, ?, NULL, ?)`,
      )
      .run(id, userId, spaceId ?? null, name, platform || 'other', tokenHash, now, now);
    return { id, userId, spaceId: spaceId ?? null, name, platform: platform || 'other', lastSeenAt: now, createdAt: now };
  }

  getDeviceByTokenHash(tokenHash) {
    const row = this.db
      .prepare(
        `SELECT d.id, d.user_id AS userId, d.space_id AS spaceId, d.name, d.platform, d.last_seen_at AS lastSeenAt,
                u.username, u.display_name AS displayName, u.role, u.disabled
         FROM devices d JOIN users u ON u.id = d.user_id
         WHERE d.token_hash = ? AND d.revoked_at IS NULL`,
      )
      .get(tokenHash);
    if (!row || row.disabled) return null;
    this.db.prepare('UPDATE devices SET last_seen_at = ? WHERE id = ?').run(Date.now(), row.id);
    return row;
  }

  listDevicesForUser(userId) {
    return this.db
      .prepare(
        `SELECT d.id, d.space_id AS spaceId, s.name AS spaceName, d.name, d.platform,
                d.last_seen_at AS lastSeenAt, d.created_at AS createdAt
         FROM devices d LEFT JOIN spaces s ON s.id = d.space_id
         WHERE d.user_id = ? AND d.revoked_at IS NULL
         ORDER BY d.last_seen_at DESC`,
      )
      .all(userId);
  }

  revokeDevice(deviceId, userId) {
    const res = this.db
      .prepare('UPDATE devices SET revoked_at = ? WHERE id = ? AND user_id = ? AND revoked_at IS NULL')
      .run(Date.now(), deviceId, userId);
    return res.changes > 0;
  }

  bindDeviceSpace(deviceId, spaceId) {
    this.db.prepare('UPDATE devices SET space_id = ? WHERE id = ?').run(spaceId, deviceId);
  }

  createPairingCode({ code, userId, spaceId, expiresAt }) {
    const now = Date.now();
    this.db.prepare('DELETE FROM pairing_codes WHERE expires_at < ? OR used_at IS NOT NULL').run(now);
    this.db
      .prepare('INSERT INTO pairing_codes(code, user_id, space_id, expires_at, used_at, created_at) VALUES(?, ?, ?, ?, NULL, ?)')
      .run(code, userId, spaceId, expiresAt, now);
    return { code, userId, spaceId, expiresAt, createdAt: now };
  }

  consumePairingCode(code) {
    return this.transaction(() => {
      const now = Date.now();
      const row = this.db
        .prepare(
          `SELECT p.code, p.user_id AS userId, p.space_id AS spaceId, p.expires_at AS expiresAt, p.used_at AS usedAt,
                  u.username, u.display_name AS displayName, u.disabled, s.name AS spaceName
           FROM pairing_codes p
           JOIN users u ON u.id = p.user_id
           JOIN spaces s ON s.id = p.space_id
           WHERE p.code = ?`,
        )
        .get(code.toUpperCase());
      if (!row || row.usedAt !== null || row.expiresAt < now || row.disabled) return null;
      this.db.prepare('UPDATE pairing_codes SET used_at = ? WHERE code = ?').run(now, row.code);
      return row;
    });
  }
}
