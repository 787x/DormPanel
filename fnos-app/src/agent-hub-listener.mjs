import https from 'node:https';
import { readFile, lstat } from 'node:fs/promises';
import { join } from 'node:path';
import { X509Certificate } from 'node:crypto';
import WebSocket, { WebSocketServer } from 'ws';
import { bridgeAddress, bridgeStream, upstream } from './agent-hub.mjs';
import { ensure } from './protocol.mjs';
import { collaborate, sharedHandled } from './agent-collaboration.mjs';

const prefix = /^\/hub\/v1\/([a-zA-Z0-9_.:-]{1,128})\/v1\/(.+)$/;
const id = /^[a-zA-Z0-9_.:-]{1,128}$/;
const getRoutes = /^(?:capabilities|snapshot|tasks|statistics|alerts|control|control\/(?:tasks|receipts|audit))$/;
const getResource = /^(?:tasks|projects\/[^/]+|control\/(?:tasks|observations|receipts|workspaces))\/([^/]+)$/;
const postAlert = /^alerts\/([^/]+)\/ack$/;
const queryKeys = new Set(['provider','project','state','start','end','before','limit','period','zone','group','diff']);

function route(req) {
  const url = new URL(req.url, 'https://hub.invalid');
  const match = url.pathname.match(prefix);
  if (!match || req.headers.origin || req.headers['content-encoding']) return {};
  return { hostId: match[1], path: match[2], query: url.searchParams,
    token: /^Bearer ([A-Za-z0-9_-]+)$/.exec(req.headers.authorization ?? '')?.[1] };
}

async function body(req) {
  ensure(req.headers['content-type']?.split(';')[0] === 'application/json', '需要 JSON 请求');
  const chunks = [];
  let size = 0;
  for await (const bytes of req) {
    size += bytes.length;
    ensure(size <= 65_536, '请求超出预算');
    chunks.push(bytes);
  }
  const result = JSON.parse(Buffer.concat(chunks));
  ensure(result && typeof result === 'object' && !Array.isArray(result), '无效请求');
  return result;
}

function allowedGet(path) {
  if (getRoutes.test(path)) return true;
  const parts = path.split('/').map(decodeURIComponent);
  if (parts[0] === 'projects') return parts.length === 3 && id.test(parts[1]) && parts[2] === 'git';
  return Boolean(getResource.test(parts.join('/')) && id.test(parts.at(-1)));
}

export async function startHubListener(hub) {
  const config = await hub.store.read('listener.json');
  if (config?.enabled !== true) return null;
  const origin = bridgeAddress(config.url);
  const address = new URL(origin);
  const cert = await readFile(join(hub.store.dir, 'listener.pem'));
  const keyPath = join(hub.store.dir, 'listener.key');
  const info = await lstat(keyPath);
  ensure(info.isFile() && (process.platform === 'win32' || info.uid === process.getuid() && (info.mode & 0o077) === 0),
    'Hub TLS 私钥须为包用户的私有文件');
  const key = await readFile(keyPath);
  const identity = new X509Certificate(cert);
  ensure(identity.checkIP(address.hostname), 'Hub 证书需包含监听 IP');
  const pin = identity.fingerprint256.replaceAll(':', '').toLowerCase();
  const wss = new WebSocketServer({ noServer:true, maxPayload:1024, perMessageDeflate:false });
  const sessions = new Map();
  let requests = 0;

  const server = https.createServer({ key, cert, minVersion:'TLSv1.2', requestTimeout:8_000, headersTimeout:5_000 },
    async (req, res) => {
      const send = (status, value) => {
        res.writeHead(status, { 'Content-Type':'application/json', 'Cache-Control':'no-store',
          'X-Content-Type-Options':'nosniff' });
        res.end(JSON.stringify(value));
      };
      if (++requests > 12) {
        requests--;
        send(503, { detail:'request_budget' });
        return;
      }
      try {
        const { hostId, path, query, token } = route(req);
        if (!hostId) { send(404, {}); return; }
        if (req.method === 'GET' && path === 'health' && !query.size) {
          const enabled = hub.state.enabled && Object.hasOwn(hub.state.hosts, hostId) && hub.state.hosts[hostId].enabled;
          send(enabled ? 200 : 404, { version:1, hubVersion:1, hostId, healthy:enabled });
          return;
        }
        if (req.method === 'POST' && path === 'pair' && !query.size) {
          const input = await body(req);
          try { send(200, await hub.mobilePair(hostId, input.code)); }
          catch { send(403, { detail:'pairing_unavailable' }); }
          return;
        }
        const auth = hub.mobileAuth(hostId, token);
        if (!auth) { send(401, {}); return; }
        let result;
        if (req.method === 'GET' && path === 'business-events' && !query.size) {
          if (!auth.client.businessEvents || !hub.businessEvents) { send(403, {}); return; }
          result = { status:200, body:hub.businessEvents() };
        } else if (req.method === 'POST' && path === 'collaboration' && !query.size) {
          result = { status:200, body:await collaborate(hub, hostId, token, await body(req)) };
        } else if (req.method === 'GET' && allowedGet(path) &&
            [...query].every(([key, value]) => queryKeys.has(key) && value.length <= 256)) {
          const receipt = /^control\/receipts\/([^/]+)$/.exec(path);
          if (receipt) {
            result = await hub.call('mobile:' + auth.client.id, { host:hostId, view:'receipt', id:receipt[1] });
          } else result = await upstream(auth.host, path, { grant:auth.client.grant, query });
        } else if (req.method === 'POST' && path === 'control/commands' && !query.size) {
          const command = await body(req);
          result = await hub.command('mobile:' + auth.client.id, hostId, command);
        } else if (req.method === 'POST' && postAlert.test(path) && id.test(path.split('/')[1]) && !query.size) {
          const input = await body(req);
          ensure(Object.keys(input).length === 0, '无效确认');
          result = await upstream(auth.host, path, { grant:auth.client.grant, payload:{} });
        } else {
          send(404, {});
          return;
        }
        const current = hub.mobileAuth(hostId, token);
        if (!current || current.client.id !== auth.client.id ||
          current.client.grant.clientId !== auth.client.grant.clientId) { send(401, {}); return; }
        if (current.host.url !== auth.host.url || current.host.pin !== auth.host.pin) { send(503, {}); return; }
        if (path === 'snapshot' && result.status === 200 && current.client.collaborate)
          result.body.sharedHandled = sharedHandled(hub, current.client);
        send(result.status, result.body);
      } catch {
        send(502, { detail:'hub_request_unconfirmed' });
      } finally { requests--; }
    });
  server.maxConnections = 32;
  server.keepAliveTimeout = 3_000;
  server.setTimeout(15_000, socket => socket.destroy());
  server.on('upgrade', (req, socket, leftover) => {
    try {
      const { hostId, path, query, token } = route(req);
      const auth = path === 'events' && hub.mobileAuth(hostId, token);
      if (!auth || sessions.size >= 16 || !id.test(query.get('epoch') ?? '') ||
          !/^\d{1,16}$/.test(query.get('cursor') ?? '') || query.size !== 2) {
        socket.end('HTTP/1.1 403 Forbidden\r\nConnection: close\r\n\r\n');
        return;
      }
      if ([...sessions.values()].some(row => row.clientId === auth.client.id)) {
        socket.end('HTTP/1.1 429 Too Many Requests\r\nConnection: close\r\n\r\n');
        return;
      }
      wss.handleUpgrade(req, socket, leftover, client => {
        const bridge = bridgeStream(auth.host, auth.client.grant, query);
        let last = Date.now();
        const heartbeat = setInterval(() => {
          if (Date.now() - last > 55_000) close(1013);
        }, 10_000);
        heartbeat.unref();
        function close(code) {
          clearInterval(heartbeat);
          sessions.delete(client);
          if (client.readyState === WebSocket.OPEN) client.close(code);
          if (bridge.readyState < WebSocket.CLOSING) bridge.terminate();
        }
        sessions.set(client, { hostId, token, host:auth.host, clientId:auth.client.id, close });
        bridge.on('message', (frame, binary) => {
          last = Date.now();
          if (binary || client.bufferedAmount > 128 * 1024) { close(4409); return; }
          const current = hub.mobileAuth(hostId, token);
          if (!current) { close(4401); return; }
          if (client.readyState === WebSocket.OPEN) {
            let payload = frame;
            if (current.client.collaborate) {
              try {
                const data = JSON.parse(frame);
                if (data.type === 'ready') payload = JSON.stringify({ ...data, sharedHandled:sharedHandled(hub, current.client) });
              } catch { close(4409); return; }
            }
            client.send(payload, { binary:false });
          }
        });
        bridge.on('close', code => close([4401, 4409].includes(code) ? code : 1013));
        bridge.on('error', () => close(1013));
        bridge.on('unexpected-response', (_, response) => {
          response.resume();
          close(response.statusCode === 401 || response.statusCode === 403 ? 4401 : 1013);
        });
        client.on('close', () => close(1000));
        client.on('error', () => close(1013));
        client.on('message', () => close(1008));
      });
    } catch { socket.destroy(); }
  });
  const checkGrants = () => {
    for (const session of sessions.values()) {
      const binding = hub.mobileAuth(session.hostId, session.token);
      if (!binding) session.close(4401);
      else if (binding.host.url !== session.host.url || binding.host.pin !== session.host.pin) session.close(1013);
    }
  };
  await new Promise((resolve, reject) => {
    server.once('error', reject);
    server.listen(Number(address.port), address.hostname, resolve);
  });
  hub.changed.add(checkGrants);
  return {
    material: (hostId, code) => ({ version:1, hubVersion:1, hostId, code, expiresInSeconds:300,
      url:origin + '/hub/v1/' + encodeURIComponent(hostId), sha256:pin }),
    close() {
      hub.changed.delete(checkGrants);
      for (const session of sessions.values()) session.close(1013);
      for (const client of wss.clients) client.terminate();
      wss.close();
      server.close();
      server.closeAllConnections();
    },
  };
}
