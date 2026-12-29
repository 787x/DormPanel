export class ApiClient {
  constructor() {
    this.csrfToken = null;
    this.ws = null;
    this.wsSpaceId = null;
    this.wsTimer = null;
    this.listeners = new Set();
    this.online = false;
  }

  onEvent(fn) {
    this.listeners.add(fn);
    return () => this.listeners.delete(fn);
  }

  emit(event) {
    for (const fn of this.listeners) {
      try { fn(event); } catch { /* ignore */ }
    }
  }

  async request(path, { method = 'GET', body } = {}) {
    const headers = {};
    if (body !== undefined) headers['content-type'] = 'application/json';
    if (method !== 'GET' && this.csrfToken) headers['x-csrf-token'] = this.csrfToken;
    const res = await fetch(path, {
      method,
      headers,
      credentials: 'same-origin',
      body: body !== undefined ? JSON.stringify(body) : undefined,
    });
    const text = await res.text();
    let data = null;
    try { data = JSON.parse(text); } catch { data = { raw: text }; }
    if (!res.ok) {
      const err = new Error(data?.error || `请求失败 (${res.status})`);
      err.status = res.status;
      throw err;
    }
    return data;
  }

  connectWs(spaceId) {
    if (!spaceId) return;
    if (this.ws && this.wsSpaceId === spaceId && this.ws.readyState <= 1) return;
    this.disconnectWs();
    this.wsSpaceId = spaceId;
    const proto = location.protocol === 'https:' ? 'wss:' : 'ws:';
    const ws = new WebSocket(`${proto}//${location.host}/api/ws?spaceId=${encodeURIComponent(spaceId)}`);
    this.ws = ws;
    ws.addEventListener('open', () => {
      this.online = true;
      this.emit({ type: 'ws_status', online: true });
    });
    ws.addEventListener('message', (ev) => {
      try {
        const msg = JSON.parse(ev.data);
        this.emit(msg);
      } catch { /* ignore */ }
    });
    ws.addEventListener('close', () => {
      this.online = false;
      this.emit({ type: 'ws_status', online: false });
      if (this.wsSpaceId === spaceId) {
        clearTimeout(this.wsTimer);
        this.wsTimer = setTimeout(() => this.connectWs(spaceId), 3000);
      }
    });
  }

  disconnectWs() {
    clearTimeout(this.wsTimer);
    this.wsSpaceId = null;
    if (this.ws) {
      try { this.ws.close(); } catch { /* ignore */ }
      this.ws = null;
    }
    this.online = false;
  }
}

export const COURSE_PALETTE = [
  0x2563eb, 0x059669, 0xd97706, 0xdc2626, 0x7c3aed, 0x0891b2,
  0xdb2777, 0x4f46e5, 0x65a30d, 0xea580c, 0x0d9488, 0x9333ea,
];

export function courseCardColors(rgb, dark) {
  const r = (rgb >> 16) & 255;
  const g = (rgb >> 8) & 255;
  const b = rgb & 255;
  if (dark) {
    const mix = (c) => Math.round(c * 0.42 + 18);
    return { bg: `rgb(${mix(r)}, ${mix(g)}, ${mix(b)})`, fg: '#f8fafc', border: `rgba(${r}, ${g}, ${b}, 0.55)` };
  }
  const mix = (c) => Math.round(c * 0.18 + 255 * 0.82);
  return { bg: `rgb(${mix(r)}, ${mix(g)}, ${mix(b)})`, fg: '#1e2830', border: `rgba(${r}, ${g}, ${b}, 0.35)` };
}

export function isDarkMode() {
  const explicit = document.documentElement.getAttribute('data-theme');
  if (explicit === 'dark') return true;
  if (explicit === 'light') return false;
  return window.matchMedia?.('(prefers-color-scheme: dark)').matches ?? false;
}

export function toast(message) {
  const root = document.getElementById('toast-root');
  if (!root) return;
  const el = document.createElement('div');
  el.className = 'toast';
  el.textContent = message;
  root.appendChild(el);
  setTimeout(() => el.remove(), 2600);
}

export function openSheet({ title, bodyEl, actions = [] }) {
  closeSheet();
  const root = document.getElementById('sheet-root');
  const backdrop = document.createElement('div');
  backdrop.className = 'sheet-backdrop';
  backdrop.addEventListener('click', (e) => {
    if (e.target === backdrop) closeSheet();
  });

  const panel = document.createElement('div');
  panel.className = 'sheet-panel';

  const header = document.createElement('div');
  header.className = 'sheet-header';
  const h2 = document.createElement('h2');
  h2.textContent = title;
  const closeBtn = document.createElement('button');
  closeBtn.className = 'ghost icon-btn';
  closeBtn.textContent = '✕';
  closeBtn.setAttribute('aria-label', '关闭');
  closeBtn.onclick = closeSheet;
  header.append(h2, closeBtn);
  panel.append(header, bodyEl);

  if (actions.length) {
    const bar = document.createElement('div');
    bar.className = 'sheet-actions';
    for (const act of actions) {
      const btn = document.createElement('button');
      btn.textContent = act.label;
      if (act.cls) btn.className = act.cls;
      btn.onclick = () => act.onClick(closeSheet);
      bar.appendChild(btn);
    }
    panel.appendChild(bar);
  }
  backdrop.appendChild(panel);
  root.appendChild(backdrop);
}

export function closeSheet() {
  const root = document.getElementById('sheet-root');
  if (root) root.innerHTML = '';
}

export function el(tag, attrs = {}, ...children) {
  const node = document.createElement(tag);
  for (const [k, v] of Object.entries(attrs)) {
    if (v === null || v === undefined || v === false) continue;
    if (k === 'class') node.className = v;
    else if (k === 'style' && typeof v === 'object') Object.assign(node.style, v);
    else if (k.startsWith('on') && typeof v === 'function') node.addEventListener(k.slice(2).toLowerCase(), v);
    else if (k in node && k !== 'list') node[k] = v;
    else node.setAttribute(k, String(v));
  }
  for (const child of children.flat()) {
    if (child === null || child === undefined || child === false) continue;
    node.appendChild(typeof child === 'string' || typeof child === 'number' ? document.createTextNode(String(child)) : child);
  }
  return node;
}

export function fmtMinute(m) {
  const hh = String(Math.floor(m / 60)).padStart(2, '0');
  const mm = String(m % 60).padStart(2, '0');
  return `${hh}:${mm}`;
}

export function parseTimeToMinute(hhmm) {
  const [h, m] = String(hhmm || '08:00').split(':').map(Number);
  return Math.max(0, Math.min(1439, (h || 0) * 60 + (m || 0)));
}
