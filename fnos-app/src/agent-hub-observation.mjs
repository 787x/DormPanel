import WebSocket from 'ws';
import { bridgeStream, upstream } from './agent-hub.mjs';

/** REST supplies projections; a distinct validated stream establishes each host's freshness. */
export class HubObservation {
  constructor(hub) {
    this.hub = hub;
    this.sources = new Map();
    this.changed = () => this.reconcile();
  }

  start() {
    this.hub.changed.add(this.changed);
    this.reconcile();
  }

  stop() {
    this.hub.changed.delete(this.changed);
    for (const source of this.sources.values()) this.release(source);
    this.sources.clear();
  }

  release(source) {
    clearTimeout(source.timer);
    clearTimeout(source.refreshTimer);
    source.dead = true;
    source.socket?.terminate();
    this.hub.observed.delete(source.host.id);
  }

  reconcile() {
    const hosts = this.hub.state.enabled ? Object.values(this.hub.state.hosts).filter(host => host.enabled) : [];
    for (const [id, source] of this.sources) {
      if (!hosts.some(host => host.id === id && host.observe.clientId === source.host.observe.clientId &&
        host.url === source.host.url && host.pin === source.host.pin)) {
        this.sources.delete(id);
        this.release(source);
      }
    }
    for (const host of hosts) {
      if (this.sources.has(host.id)) continue;
      const source = { host, delay:1_000, dead:false };
      this.sources.set(host.id, source);
      void this.connect(source);
    }
  }

  file(source) {
    // Source IDs are validated at pairing; colon is valid on the wire but optional in a file name.
    return 'state-' + Buffer.from(source.host.id).toString('base64url') + '.json';
  }

  async snapshot(source) {
    const { status, body } = await upstream(source.host, 'snapshot', { grant: source.host.observe });
    if (status !== 200 || body.version !== 1 || body.hostId !== source.host.id ||
      !Number.isSafeInteger(body.cursor) || typeof body.epoch !== 'string') throw new Error('Invalid source snapshot');
    return body;
  }

  projection(body) {
    const task = ({ taskId, taskTitle, state, observation, provider, wait, projectId, updatedAt }) =>
      ({ taskId, taskTitle, state, observation, provider, wait, projectId, updatedAt });
    return { version:body.version, hostId:body.hostId, epoch:body.epoch, cursor:body.cursor,
      tasks:body.tasks.map(task), recentResults:body.recentResults?.map(task) ?? [],
      providers:body.providers.map(({ id, state }) => ({ id, state })),
      alertsOverflow:body.alertsOverflow, alertCoverageGaps:body.alertCoverageGaps };
  }

  async connect(source) {
    const schedule = () => {
      if (source.dead) return;
      const previous = this.hub.observed.get(source.host.id);
      if (previous) this.hub.observed.set(source.host.id, { ...previous, current:false });
      clearTimeout(source.timer);
      clearTimeout(source.refreshTimer);
      source.timer = setTimeout(() => void this.connect(source), source.delay);
      source.timer.unref();
      source.delay = Math.min(source.delay * 2, 90_000);
    };
    try {
      if (!source.loaded) {
        source.loaded = true;
        const cache = await this.hub.store.read(this.file(source)).catch(() => null);
        if (!source.dead && cache?.hostId === source.host.id && cache?.clientId === source.host.observe.clientId)
          this.hub.observed.set(source.host.id, { ...cache, current:false });
      }
      const snapshot = await this.snapshot(source);
      if (source.dead) return;
      const { epoch } = snapshot;
      let cursor = snapshot.cursor;
      let refreshing = false;
      let synchronized = false;
      const socket = bridgeStream(source.host, source.host.observe, { epoch, cursor });
      source.socket = socket;
      const expire = () => {
        clearTimeout(source.timer);
        source.timer = setTimeout(() => socket.terminate(), 50_000);
        source.timer.unref();
      };
      socket.on('open', expire);
      socket.on('close', schedule);
      socket.on('error', () => { if (socket.readyState < WebSocket.CLOSING) socket.terminate(); });
      socket.on('unexpected-response', (_, response) => { response.resume(); socket.terminate(); });
      const queueRefresh = () => {
        if (!synchronized || refreshing || source.refreshTimer) return;
        source.refreshTimer = setTimeout(async () => {
          source.refreshTimer = null;
          refreshing = true;
          let retry = false;
          try {
            const body = await this.snapshot(source);
            if (source.dead || socket.readyState !== WebSocket.OPEN || body.epoch !== epoch) return;
            if (body.cursor !== cursor) {
              retry = true;
              return;
            }
            const record = { time:Date.now(), hostId:source.host.id, clientId:source.host.observe.clientId,
              snapshot:this.projection(body) };
            this.hub.observed.set(source.host.id, { ...record, current:true });
            if (source.persistedEpoch !== epoch || record.time - (source.persistedAt ?? 0) >=
                (source.persistedCursor === cursor ? 120_000 : 10_000)) {
              const savedCursor = cursor;
              await this.hub.change(async () => {
                if (!source.dead) await this.hub.store.save(this.file(source), record);
              });
              source.persistedCursor = savedCursor;
              source.persistedEpoch = epoch;
              source.persistedAt = record.time;
            }
            retry = cursor !== body.cursor;
          } catch {
            socket.terminate();
          } finally {
            refreshing = false;
            if (retry && !source.dead && socket.readyState === WebSocket.OPEN) queueRefresh();
          }
        }, 250);
        source.refreshTimer.unref();
      };
      socket.on('message', (frame, binary) => {
        try {
          if (binary) throw new Error();
          const value = JSON.parse(frame);
          if (value.version !== 1 || value.hostId !== source.host.id || value.epoch !== epoch) throw new Error();
          expire();
          if (value.type !== 'ready') {
            if (value.seq !== cursor + 1) throw new Error();
            cursor++;
          } else {
            if (value.cursor !== cursor || !synchronized && value.initial !== true) throw new Error();
            synchronized = true;
            source.delay = 1_000;
          }
          queueRefresh();
        } catch { socket.terminate(); }
      });
    } catch { schedule(); }
  }
}
