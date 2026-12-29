import { randomBytes, scryptSync, timingSafeEqual, createHash } from 'node:crypto';

export const SESSION_COOKIE = 'dp_sync_session';
const SESSION_TTL_MS = 30 * 24 * 60 * 60 * 1000;
const PAIRING_TTL_MS = 10 * 60 * 1000;
const PAIRING_ALPHABET = 'ABCDEFGHJKLMNPQRSTUVWXYZ23456789';

export function hashPassword(password) {
  if (typeof password !== 'string' || password.length < 6 || password.length > 128) {
    throw new Error('密码长度需为 6 到 128 个字符');
  }
  const salt = randomBytes(16).toString('hex');
  const derived = scryptSync(password, salt, 64).toString('hex');
  return `scrypt$${salt}$${derived}`;
}

export function verifyPassword(password, stored) {
  if (typeof password !== 'string' || typeof stored !== 'string') return false;
  const parts = stored.split('$');
  if (parts.length !== 3 || parts[0] !== 'scrypt') return false;
  const [, salt, hex] = parts;
  const actual = scryptSync(password, salt, 64);
  const expected = Buffer.from(hex, 'hex');
  if (actual.length !== expected.length) return false;
  return timingSafeEqual(actual, expected);
}

export function hashToken(token) {
  return createHash('sha256').update(token, 'utf8').digest('hex');
}

export function randomToken(bytes = 32) {
  return randomBytes(bytes).toString('base64url');
}

export function generatePairingCode(length = 6) {
  const buf = randomBytes(length);
  let code = '';
  for (let i = 0; i < length; i++) {
    code += PAIRING_ALPHABET[buf[i] % PAIRING_ALPHABET.length];
  }
  return code;
}

export function parseCookies(cookieHeader) {
  const out = {};
  if (!cookieHeader) return out;
  for (const part of cookieHeader.split(';')) {
    const idx = part.indexOf('=');
    if (idx < 0) continue;
    const key = part.slice(0, idx).trim();
    const val = part.slice(idx + 1).trim();
    if (!key) continue;
    try {
      out[key] = decodeURIComponent(val);
    } catch {
      out[key] = val;
    }
  }
  return out;
}

/**
 * 内存滑动窗口失败限流器：仅对认证/配对失败计次，防止暴力破解而不影响正常请求。
 */
export class FailureRateLimiter {
  constructor({ maxFailures = 15, windowMs = 15 * 60 * 1000 } = {}) {
    this.maxFailures = maxFailures;
    this.windowMs = windowMs;
    this.buckets = new Map();
  }

  _prune(key, now) {
    const list = this.buckets.get(key);
    if (!list) return [];
    const cutoff = now - this.windowMs;
    const kept = list.filter((ts) => ts > cutoff);
    if (kept.length === 0) this.buckets.delete(key);
    else this.buckets.set(key, kept);
    return kept;
  }

  isBlocked(key, now = Date.now()) {
    return this._prune(key, now).length >= this.maxFailures;
  }

  recordFailure(key, now = Date.now()) {
    const kept = this._prune(key, now);
    kept.push(now);
    this.buckets.set(key, kept);
    // 防止极端情况下 Map 无限增长
    if (this.buckets.size > 4096) {
      const oldestKey = this.buckets.keys().next().value;
      if (oldestKey !== undefined) this.buckets.delete(oldestKey);
    }
  }

  reset(key) {
    this.buckets.delete(key);
  }
}

export function buildSessionCookie(token, { secure = false, maxAgeSec = Math.floor(SESSION_TTL_MS / 1000) } = {}) {
  const attrs = [
    `${SESSION_COOKIE}=${encodeURIComponent(token)}`,
    'Path=/',
    'HttpOnly',
    'SameSite=Lax',
    `Max-Age=${maxAgeSec}`,
  ];
  if (secure) attrs.push('Secure');
  return attrs.join('; ');
}

export function clearSessionCookie({ secure = false } = {}) {
  const attrs = [`${SESSION_COOKIE}=`, 'Path=/', 'HttpOnly', 'SameSite=Lax', 'Max-Age=0'];
  if (secure) attrs.push('Secure');
  return attrs.join('; ');
}

export function issueSession(db, userId) {
  const token = randomToken(32);
  const csrfToken = randomToken(24);
  const expiresAt = Date.now() + SESSION_TTL_MS;
  const session = db.createSession({ userId, tokenHash: hashToken(token), csrfToken, expiresAt });
  return { token, session };
}

export function issueDeviceToken(db, { userId, spaceId, name, platform }) {
  const token = `dpd_${randomToken(32)}`;
  const device = db.createDevice({ userId, spaceId, name, platform, tokenHash: hashToken(token) });
  return { token, device };
}

export function issuePairing(db, { userId, spaceId }) {
  for (let attempt = 0; attempt < 8; attempt++) {
    const code = generatePairingCode(6);
    try {
      return db.createPairingCode({ code, userId, spaceId, expiresAt: Date.now() + PAIRING_TTL_MS });
    } catch {
      // collision retry
    }
  }
  throw new Error('生成配对码失败，请重试');
}

export function authenticateRequest(db, req) {
  const authHeader = req.headers.authorization;
  if (typeof authHeader === 'string' && authHeader.startsWith('Bearer ')) {
    const raw = authHeader.slice(7).trim();
    if (!raw) return null;
    const device = db.getDeviceByTokenHash(hashToken(raw));
    if (!device) return null;
    return {
      kind: 'device',
      userId: device.userId,
      username: device.username,
      displayName: device.displayName,
      role: device.role,
      deviceId: device.id,
      deviceName: device.name,
      boundSpaceId: device.spaceId,
      csrfToken: null,
    };
  }
  const cookies = parseCookies(req.headers.cookie);
  const token = cookies[SESSION_COOKIE];
  if (!token) return null;
  const session = db.getSessionByTokenHash(hashToken(token));
  if (!session) return null;
  return {
    kind: 'session',
    sessionId: session.id,
    userId: session.userId,
    username: session.username,
    displayName: session.displayName,
    role: session.role,
    deviceId: null,
    deviceName: 'Web',
    boundSpaceId: null,
    csrfToken: session.csrfToken,
  };
}

export function verifyCsrf(auth, req) {
  if (!auth || auth.kind !== 'session') return true;
  const header = req.headers['x-csrf-token'];
  if (typeof header !== 'string' || !auth.csrfToken) return false;
  const a = Buffer.from(header);
  const b = Buffer.from(auth.csrfToken);
  return a.length === b.length && timingSafeEqual(a, b);
}

export function validateUsername(username) {
  if (typeof username !== 'string') {
    throw new Error('用户名不能为空');
  }
  const trimmed = username.trim();
  if (!trimmed || trimmed.length > 64 || /[\u0000-\u001f\u007f]/.test(trimmed)) {
    throw new Error('用户名不能为空且长度不超过 64 个字符');
  }
  return trimmed;
}
