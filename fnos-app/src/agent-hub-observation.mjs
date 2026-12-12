import WebSocket from 'ws';
import { bridgeStream, upstream, sameObservation } from './agent-hub.mjs';

const denied = status => status === 401 || status === 403;
class ObservationDenied extends Error {}
class ObservationProtocol extends Error {}

/** REST supplies projections; a distinct validated stream establishes each host's freshness. */
export class HubObservation {
  constructor(hub) {
    this.hub = hub;
    this.sources = new Map();
    this.changed = () => this.reconcile();
  }

  start() {
    this.hub.changed.add(this.changed);
    this.hub.rejectObservation = host => {
      const source = this.sources.get(host.id);
      if (source && sameObservation(source.host, host)) this.reject(source);
    };
    this.reconcile();
  }

  stop() {
    this.hub.changed.delete(this.changed);
    delete this.hub.rejectObservation;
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
      if (!hosts.some(host => sameObservation(host, source.host))) {
        this.sources.delete(id);
        this.release(source);
      }
    }
    for (const host of hosts) {
      if (this.sources.has(host.id)) continue;
      const source = { host, delay:1_000, dead:false };
      this.sources.set(host.id, source);
      if (host.observationRevoked === host.observe.clientId) this.reject(source, false);
      else void this.connect(source);
    }
  }

  file(source) {
    // Source IDs are validated at pairing; colon is valid on the wire but optional in a file name.
    return 'state-' + Buffer.from(source.host.id).toString('base64url') + '.json';
  }

  active(source) {
    const host = this.hub.state.hosts[source.host.id];
    return !source.dead && this.sources.get(source.host.id) === source &&
      this.hub.state.enabled && host?.enabled && sameObservation(host, source.host);
  }

  reject(source, persist = true) {
    if (!this.active(source) || source.rejected) return;
    source.rejected = true;
    clearTimeout(source.timer);
    clearTimeout(source.refreshTimer);
    source.socket?.terminate();
    this.hub.observed.set(source.host.id, { status:'authorization_revoked', current:false });
    if (persist) void this.hub.change(async () => {
      if (!this.active(source)) return;
      const state = this.hub.state;
      const host = { ...state.hosts[source.host.id], observationRevoked:source.host.observe.clientId };
      await this.hub.persist({ ...state, hosts:{ ...state.hosts, [host.id]:host } });
      await this.hub.store.save(this.file(source), { hostId:host.id, clientId:host.observe.clientId, revoked:true });
    }).catch(() => {
      // Cold startup always requires fresh authorization before exposing projection content.
    });
  }

  async snapshot(source) {
    const { status, body } = await upstream(source.host, 'snapshot', { grant: source.host.observe });
    if (denied(status)) throw new ObservationDenied();
    if (status >= 500) throw new Error('Bridge snapshot temporarily unavailable');
    if (status !== 200 || body.version !== 1 || body.hostId !== source.host.id ||
      !Number.isSafeInteger(body.cursor) || typeof body.epoch !== 'string') throw new ObservationProtocol('Invalid source snapshot');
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
    if (!this.active(source) || source.rejected) return;
    const attempt = Symbol();
    source.attempt = attempt;
    const active = () => this.active(source) && !source.rejected && source.attempt === attempt;
    const schedule = status => {
      if (!active()) return;
      source.attempt = null;
      const previous = this.hub.observed.get(source.host.id);
      this.hub.observed.set(source.host.id, status === 'offline' ? { ...previous, current:false, status } :
        { current:false, status });
      clearTimeout(source.timer);
      clearTimeout(source.refreshTimer);
      source.refreshTimer = null;
      source.timer = setTimeout(() => void this.connect(source), source.delay);
      source.timer.unref();
      source.delay = Math.min(source.delay * 2, 90_000);
    };
    const failure = error => {
      if (!active()) return;
      if (error instanceof ObservationDenied) this.reject(source);
      else schedule(error instanceof ObservationProtocol ? 'protocol_error' :
        /^(?:ERR_TLS|CERT_|DEPTH_|SELF_SIGNED|UNABLE_TO_VERIFY)/.test(error?.code ?? '') ? 'tls_error' : 'offline');
    };
    try {
      // Do not publish a disk snapshot before this process has authenticated its authority.
      const snapshot = await this.snapshot(source);
      if (!active()) return;
      const { epoch } = snapshot;
      let cursor = snapshot.cursor;
      let refreshing = false;
      let synchronized = false;
      const socket = bridgeStream(source.host, source.host.observe, { epoch, cursor });
      source.socket = socket;
      const expire = () => {
        if (!active()) return;
        clearTimeout(source.timer);
        source.timer = setTimeout(() => socket.terminate(), 50_000);
        source.timer.unref();
      };
      socket.on('open', expire);
      socket.on('close', code => {
        if (!active()) return;
        if (code === 4401) this.reject(source);
        else schedule('offline');
      });
      socket.on('error', error => { failure(error); if (socket.readyState < WebSocket.CLOSING) socket.terminate(); });
      socket.on('unexpected-response', (_, response) => {
        response.resume();
        if (active() && denied(response.statusCode)) this.reject(source);
        else schedule('offline');
        socket.terminate();
      });
      const queueRefresh = () => {
        if (!active() || !synchronized || refreshing || source.refreshTimer) return;
        source.refreshTimer = setTimeout(async () => {
          source.refreshTimer = null;
          refreshing = true;
          let retry = false;
          try {
            const body = await this.snapshot(source);
            if (!active() || socket.readyState !== WebSocket.OPEN || body.epoch !== epoch) return;
            if (body.cursor !== cursor) {
              retry = true;
              return;
            }
            const record = { status:'online', time:Date.now(), hostId:source.host.id, clientId:source.host.observe.clientId, url:source.host.url, pin:source.host.pin,
              snapshot:this.projection(body) };
            this.hub.observed.set(source.host.id, { ...record, current:true });
            if (source.persistedEpoch !== epoch || record.time - (source.persistedAt ?? 0) >=
                (source.persistedCursor === cursor ? 120_000 : 10_000)) {
              const savedCursor = cursor;
              await this.hub.change(async () => {
                if (active() && socket.readyState === WebSocket.OPEN) await this.hub.store.save(this.file(source), record);
              });
              source.persistedCursor = savedCursor;
              source.persistedEpoch = epoch;
              source.persistedAt = record.time;
            }
            retry = cursor !== body.cursor;
          } catch (error) {
            failure(error);
            socket.terminate();
          } finally {
            refreshing = false;
            if (retry && active() && socket.readyState === WebSocket.OPEN) queueRefresh();
          }
        }, 250);
        source.refreshTimer.unref();
      };
      socket.on('message', (frame, binary) => {
        if (!active()) return;
        try {
          if (binary) throw new Error();
          const value = JSON.parse(frame);
          if (value.type === 'reset') {
            schedule('offline');
            socket.terminate();
            return;
          }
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
        } catch { schedule('protocol_error'); socket.terminate(); }
      });
    } catch (error) { failure(error); }
  }
}
