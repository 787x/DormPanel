import { ApiClient, el, toast } from './api.js';
import { ScheduleView } from './schedule-view.js';
import { ProductivityView } from './productivity-view.js';
import { SettingsView } from './settings-view.js';

const TABS = [
  { id: 'schedule', label: '课表', icon: '📅' },
  { id: 'todo', label: 'Todo', icon: '☑️' },
  { id: 'memo', label: '备忘', icon: '📝' },
  { id: 'academic', label: '作业', icon: '🎓' },
  { id: 'settings', label: '管理', icon: '⚙️' },
];

class DormPanelWebApp {
  constructor() {
    this.api = new ApiClient();
    this.user = null;
    this.spaces = [];
    this.activeSpaceId = localStorage.getItem('dp_active_space') || null;
    this.needsSetup = false;
    this.allowRegistration = false;
    this.tab = localStorage.getItem('dp_active_tab') || 'schedule';
    this.scheduleView = new ScheduleView(this);
    this.productivityView = new ProductivityView(this);
    this.settingsView = new SettingsView(this);
    this.contentEl = null;
    this.syncDotEl = null;
    this.syncTextEl = null;

    const savedTheme = localStorage.getItem('dp_theme');
    if (savedTheme === 'dark' || savedTheme === 'light') {
      document.documentElement.setAttribute('data-theme', savedTheme);
    }

    this.api.onEvent((ev) => {
      if (ev.type === 'ws_status') {
        this.updateSyncBadge(ev.online);
      } else if (ev.type === 'revision_updated' && ev.spaceId === this.activeSpaceId) {
        toast(ev.mergeNote ? `已自动合并：${ev.mergeNote}` : '已实时同步最新变更');
        this.refreshCurrentTab();
      }
    });
  }

  toggleTheme() {
    const cur = document.documentElement.getAttribute('data-theme');
    const next = cur === 'dark' ? 'light' : 'dark';
    document.documentElement.setAttribute('data-theme', next);
    localStorage.setItem('dp_theme', next);
    this.renderShellContent();
  }

  updateSyncBadge(online) {
    if (this.syncDotEl) this.syncDotEl.className = `sync-dot${online ? '' : ' offline'}`;
    if (this.syncTextEl) this.syncTextEl.textContent = online ? '实时在线' : '重连中';
  }

  async boot() {
    const boot = await this.api.request('/api/bootstrap');
    this.needsSetup = boot.needsSetup;
    this.allowRegistration = boot.allowRegistration;
    if (boot.authenticated && boot.user) {
      this.user = boot.user;
      this.api.csrfToken = boot.user.csrfToken;
      this.spaces = boot.spaces || [];
      if (!this.activeSpaceId || !this.spaces.some((s) => s.id === this.activeSpaceId)) {
        this.activeSpaceId = this.spaces[0]?.id || null;
      }
      this.api.connectWs(this.activeSpaceId);
      await this.renderShell();
    } else {
      this.renderAuth(this.needsSetup ? 'setup' : 'login');
    }
  }

  selectSpace(spaceId) {
    this.activeSpaceId = spaceId;
    localStorage.setItem('dp_active_space', spaceId);
    this.api.connectWs(spaceId);
    this.refreshCurrentTab();
  }

  async logout() {
    this.api.disconnectWs();
    await this.api.request('/api/auth/logout', { method: 'POST' });
    this.user = null;
    this.spaces = [];
    this.renderAuth('login');
  }

  renderAuth(mode = 'login') {
    const root = document.getElementById('app');
    root.innerHTML = '';
    const errBox = el('div', { class: 'error-banner', style: { display: 'none' } });
    const userIn = el('input', { autocomplete: 'username', placeholder: '用户名' });
    const nameIn = el('input', { placeholder: '昵称（可选）' });
    const passIn = el('input', { type: 'password', autocomplete: mode === 'login' ? 'current-password' : 'new-password', placeholder: '密码（至少 6 位）' });

    const submit = async (e) => {
      e.preventDefault();
      errBox.style.display = 'none';
      try {
        const endpoint = mode === 'setup' ? '/api/setup' : mode === 'register' ? '/api/auth/register' : '/api/auth/login';
        const res = await this.api.request(endpoint, {
          method: 'POST',
          body: { username: userIn.value.trim(), displayName: nameIn.value.trim(), password: passIn.value },
        });
        this.user = res.user;
        this.api.csrfToken = res.user.csrfToken;
        this.spaces = res.spaces || [];
        this.activeSpaceId = this.spaces[0]?.id || null;
        this.api.connectWs(this.activeSpaceId);
        await this.renderShell();
      } catch (err) {
        errBox.textContent = err.message;
        errBox.style.display = 'block';
      }
    };

    const title = mode === 'setup' ? '初始化 DormPanel 协同服务器' : mode === 'register' ? '注册新账号' : '登录 DormPanel';
    const sub =
      mode === 'setup'
        ? '首次使用请创建管理员账号，创建后即可管理多用户并连接 X08E 与手机。'
        : '多端实时协同课表与效率中心，支持 iOS、Android 与桌面浏览器。';

    const form = el(
      'form',
      { class: 'auth-card', onSubmit: submit },
      el('h1', {}, title),
      el('p', { class: 'sub' }, sub),
      errBox,
      el('div', { class: 'form-field' }, el('label', {}, '用户名'), userIn),
      mode !== 'login' ? el('div', { class: 'form-field' }, el('label', {}, '显示昵称'), nameIn) : null,
      el('div', { class: 'form-field' }, el('label', {}, '密码'), passIn),
      el('button', { type: 'submit', class: 'primary', style: { width: '100%', padding: '10px' } }, mode === 'setup' ? '创建管理员并进入' : mode === 'register' ? '注册并登录' : '登录'),
      mode === 'login' && this.allowRegistration
        ? el(
            'div',
            { style: { textAlign: 'center', marginTop: '14px' } },
            el('button', { type: 'button', class: 'ghost', onClick: () => this.renderAuth('register') }, '没有账号？注册新账号'),
          )
        : null,
      mode === 'register'
        ? el(
            'div',
            { style: { textAlign: 'center', marginTop: '14px' } },
            el('button', { type: 'button', class: 'ghost', onClick: () => this.renderAuth('login') }, '已有账号？返回登录'),
          )
        : null,
    );

    root.appendChild(el('div', { class: 'auth-wrap' }, form));
  }

  async renderShell() {
    const root = document.getElementById('app');
    root.innerHTML = '';

    this.syncDotEl = el('span', { class: `sync-dot${this.api.online ? '' : ' offline'}` });
    this.syncTextEl = el('span', {}, this.api.online ? '实时在线' : '连接中');

    const spaceSelect = el(
      'select',
      {
        'aria-label': '选择课表空间',
        onChange: (e) => this.selectSpace(e.target.value),
      },
      ...this.spaces.map((s) => el('option', { value: s.id, selected: s.id === this.activeSpaceId }, s.name)),
    );

    const sidebar = el(
      'aside',
      { class: 'sidebar' },
      el(
        'div',
        { class: 'brand' },
        el('span', { class: 'brand-title' }, 'DormPanel'),
        el('span', { class: 'sync-pill' }, this.syncDotEl, this.syncTextEl),
      ),
      spaceSelect,
      el(
        'nav',
        { class: 'nav-list' },
        ...TABS.map((t) =>
          el(
            'button',
            {
              class: `nav-item${this.tab === t.id ? ' active' : ''}`,
              'data-tab': t.id,
              onClick: () => this.switchTab(t.id),
            },
            el('span', {}, t.icon),
            el('span', {}, t.label),
          ),
        ),
      ),
      el(
        'div',
        { class: 'sidebar-footer' },
        el(
          'div',
          { class: 'user-badge' },
          el('span', {}, `${this.user.displayName} (@${this.user.username})`),
          el('button', { class: 'ghost', style: { padding: '2px 6px', fontSize: '12px' }, onClick: () => this.toggleTheme() }, '🌓'),
        ),
      ),
    );

    this.contentEl = el('div', { class: 'main-area' });

    const bottomNav = el(
      'nav',
      { class: 'bottom-nav', 'aria-label': '移动端主导航' },
      ...TABS.map((t) =>
        el(
          'button',
          {
            class: this.tab === t.id ? 'active' : '',
            'data-tab': t.id,
            onClick: () => this.switchTab(t.id),
          },
          el('span', { class: 'nav-ic' }, t.icon),
          el('span', {}, t.label),
        ),
      ),
    );

    const mainCol = el('div', { class: 'main-area' }, this.contentEl, bottomNav);
    root.appendChild(el('div', { class: 'shell' }, sidebar, mainCol));
    await this.refreshCurrentTab();
  }

  switchTab(tabId) {
    this.tab = tabId;
    localStorage.setItem('dp_active_tab', tabId);
    document.querySelectorAll('[data-tab]').forEach((btn) => {
      btn.classList.toggle('active', btn.getAttribute('data-tab') === tabId);
    });
    this.refreshCurrentTab();
  }

  async refreshCurrentTab() {
    try {
      if (this.tab === 'schedule') await this.scheduleView.load();
      else if (['todo', 'memo', 'academic'].includes(this.tab)) await this.productivityView.load();
      else if (this.tab === 'settings') await this.settingsView.load();
      this.renderShellContent();
    } catch (e) {
      toast(e.message);
    }
  }

  renderShellContent() {
    if (!this.contentEl) return;
    if (this.tab === 'schedule') this.scheduleView.render(this.contentEl);
    else if (this.tab === 'todo') this.productivityView.renderTodo(this.contentEl);
    else if (this.tab === 'memo') this.productivityView.renderMemos(this.contentEl);
    else if (this.tab === 'academic') this.productivityView.renderAcademic(this.contentEl);
    else if (this.tab === 'settings') this.settingsView.render(this.contentEl);
  }
}

const app = new DormPanelWebApp();
app.boot().catch((err) => {
  document.getElementById('app').innerHTML = `<div class="boot-loading">连接失败：${err.message}</div>`;
});
