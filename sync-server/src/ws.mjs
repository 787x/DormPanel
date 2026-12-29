import { WebSocketServer } from 'ws';
import { authenticateRequest } from './auth.mjs';

export class SyncWsHub {
  constructor(db) {
    this.db = db;
    this.wss = new WebSocketServer({ noServer: true });
    this.clients = new Set();
    this.heartbeat = setInterval(() => {
      for (const client of this.clients) {
        if (!client.alive) {
          client.ws.terminate();
          this.clients.delete(client);
          continue;
        }
        client.alive = false;
        try {
          client.ws.ping();
        } catch {
          client.ws.terminate();
          this.clients.delete(client);
        }
      }
    }, 30_000);
    this.heartbeat.unref?.();
  }

  close() {
    clearInterval(this.heartbeat);
    for (const client of this.clients) {
      try {
        client.ws.close(1001, 'server shutting down');
      } catch {
        // ignore
      }
    }
    this.clients.clear();
    this.wss.close();
  }

  handleUpgrade(req, socket, head) {
    const url = new URL(req.url, 'http://localhost');
    if (url.pathname !== '/api/ws') {
      socket.destroy();
      return;
    }
    const tokenParam = url.searchParams.get('token');
    if (tokenParam && !req.headers.authorization) {
      req.headers.authorization = `Bearer ${tokenParam}`;
    }
    const auth = authenticateRequest(this.db, req);
    if (!auth) {
      socket.write('HTTP/1.1 401 Unauthorized\r\n\r\n');
      socket.destroy();
      return;
    }
    const spaceId = url.searchParams.get('spaceId') || auth.boundSpaceId;
    if (!spaceId) {
      socket.write('HTTP/1.1 400 Bad Request\r\n\r\n');
      socket.destroy();
      return;
    }
    const space = this.db.getSpace(spaceId);
    if (!space || space.ownerUserId !== auth.userId) {
      socket.write('HTTP/1.1 403 Forbidden\r\n\r\n');
      socket.destroy();
      return;
    }

    this.wss.handleUpgrade(req, socket, head, (ws) => {
      const client = { ws, auth, spaceId, alive: true };
      this.clients.add(client);
      ws.on('pong', () => {
        client.alive = true;
      });
      ws.on('close', () => {
        this.clients.delete(client);
      });
      ws.on('error', () => {
        this.clients.delete(client);
      });
      ws.on('message', (raw) => {
        try {
          const msg = JSON.parse(String(raw));
          if (msg?.type === 'ping') {
            ws.send(JSON.stringify({ type: 'pong', ts: Date.now() }));
          }
        } catch {
          // ignore malformed messages
        }
      });
      ws.send(
        JSON.stringify({
          type: 'connected',
          spaceId,
          revision: space.currentRevision,
          businessHash: space.businessHash,
        }),
      );
    });
  }

  broadcastSpaceUpdate(spaceId, payload) {
    const data = JSON.stringify({ type: 'revision_updated', spaceId, ...payload });
    for (const client of this.clients) {
      if (client.spaceId === spaceId && client.ws.readyState === 1) {
        try {
          client.ws.send(data);
        } catch {
          // ignore send errors
        }
      }
    }
  }

  kickDevice(deviceId) {
    for (const client of this.clients) {
      if (client.auth.deviceId === deviceId) {
        try {
          client.ws.send(JSON.stringify({ type: 'device_revoked' }));
          client.ws.close(4001, 'device revoked');
        } catch {
          // ignore
        }
        this.clients.delete(client);
      }
    }
  }
}
