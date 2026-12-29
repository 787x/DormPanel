import { el, toast, openSheet } from './api.js';

export class SettingsView {
  constructor(app) {
    this.app = app;
    this.devices = [];
    this.revisions = [];
    this.users = [];
    this.allowRegistration = false;
    this.pairing = null;
  }

  async load() {
    const reqs = [
      this.app.api.request('/api/devices').then((r) => { this.devices = r.devices || []; }),
    ];
    if (this.app.activeSpaceId) {
      reqs.push(
        this.app.api.request(`/api/spaces/${this.app.activeSpaceId}/revisions?limit=30`).then((r) => {
          this.revisions = r.revisions || [];
        }),
      );
    }
    if (this.app.user?.role === 'admin') {
      reqs.push(
        this.app.api.request('/api/admin/users').then((r) => {
          this.users = r.users || [];
          this.allowRegistration = Boolean(r.allowRegistration);
        }),
      );
    }
    await Promise.all(reqs);
  }

  render(container) {
    container.innerHTML = '';
    const topbar = el(
      'div',
      { class: 'topbar' },
      el('div', { class: 'week-title' }, '连接与管理'),
      el(
        'div',
        { class: 'topbar-group' },
        el('button', { onClick: () => this.app.toggleTheme() }, '切换深浅主题'),
        el('button', { class: 'danger', onClick: () => this.app.logout() }, '退出登录'),
      ),
    );

    const scroll = el('div', { class: 'content-scroll' });
    const wrap = el('div', { class: 'page-wrap' });

    // 1. 配对连接卡片（供 X08E / Android Phone 直观连接）
    const pairCard = el(
      'div',
      { class: 'card' },
      el('h2', {}, '连接 X08E / Android 手机'),
      el('p', { class: 'muted', style: { marginTop: 0 } }, `服务器地址：${location.origin}（也可在手机/音箱直接输入账号密码登录）`),
      this.pairing
        ? el(
            'div',
            { class: 'pair-box' },
            el(
              'div',
              {},
              el('div', { class: 'muted' }, `6 位一次性配对码（空间：${this.pairing.spaceName}）`),
              el('div', { class: 'pair-code' }, this.pairing.code),
              el('div', { class: 'muted' }, `10 分钟内有效 · 地址：${this.pairing.serverUrl}`),
              el(
                'div',
                { style: { display: 'flex', gap: '8px', marginTop: '10px' } },
                el('button', {
                  class: 'primary',
                  onClick: () => {
                    navigator.clipboard?.writeText(this.pairing.code);
                    toast('配对码已复制');
                  },
                }, '复制配对码'),
                el('button', {
                  onClick: () => {
                    navigator.clipboard?.writeText(this.pairing.serverUrl);
                    toast('服务器地址已复制');
                  },
                }, '复制地址'),
                el('button', { onClick: () => this.generatePairing() }, '重新生成'),
              ),
            ),
          )
        : el('button', { class: 'primary', onClick: () => this.generatePairing() }, '生成 6 位设备配对码'),
    );

    // 2. 空间管理与导入导出
    const spaceCard = el(
      'div',
      { class: 'card' },
      el('h2', {}, '课表空间与导入导出'),
      el(
        'div',
        { style: { display: 'flex', gap: '8px', flexWrap: 'wrap', marginBottom: '12px' } },
        el('button', { class: 'primary', onClick: () => this.openCreateSpace() }, '+ 新建课表空间'),
        el('button', { onClick: () => this.openImportSheet() }, '导入 ICS / 湖北大学 CSV / XLS'),
        el('button', {
          onClick: () => {
            const today = new Date().toISOString().slice(0, 10);
            const end = new Date(Date.now() + 27 * 86400000).toISOString().slice(0, 10);
            window.open(`/api/spaces/${this.app.activeSpaceId}/export.ics?start=${today}&end=${end}`, '_blank');
          },
        }, '导出未来 4 周 ICS'),
        el('button', { onClick: () => this.openDayAdjustmentSheet() }, '停课 / 调休'),
      ),
      el(
        'div',
        { class: 'list-stack' },
        ...this.app.spaces.map((s) =>
          el(
            'div',
            { class: 'list-row' },
            el(
              'div',
              { class: 'row-main' },
              el('div', { class: 'row-title' }, `${s.name}${s.id === this.app.activeSpaceId ? '（当前）' : ''}`),
              el('div', { class: 'row-sub' }, `版本 #${s.currentRevision} · 更新于 ${new Date(s.updatedAt).toLocaleString()}`),
            ),
            s.id !== this.app.activeSpaceId
              ? el('button', {
                  onClick: () => {
                    this.app.selectSpace(s.id);
                    toast(`已切换到「${s.name}」`);
                  },
                }, '切换')
              : null,
          ),
        ),
      ),
    );

    // 3. 已连接设备列表
    const devCard = el(
      'div',
      { class: 'card' },
      el('h2', {}, `已连接设备（${this.devices.length}）`),
      el(
        'div',
        { class: 'list-stack' },
        ...(this.devices.length
          ? this.devices.map((d) =>
              el(
                'div',
                { class: 'list-row' },
                el(
                  'div',
                  { class: 'row-main' },
                  el('div', { class: 'row-title' }, `${d.name} (${d.platform})`),
                  el('div', { class: 'row-sub' }, `空间：${d.spaceName || '未绑定'} · 最近活跃 ${new Date(d.lastSeenAt).toLocaleString()}`),
                ),
                el('button', {
                  class: 'danger',
                  onClick: async () => {
                    try {
                      await this.app.api.request(`/api/devices/${encodeURIComponent(d.id)}`, { method: 'DELETE' });
                      toast('已吊销该设备连接');
                      await this.app.refreshCurrentTab();
                    } catch (e) {
                      toast(e.message);
                    }
                  },
                }, '断开'),
              ),
            )
          : [el('div', { class: 'muted' }, '暂无通过配对码或客户端登录的设备')]),
      ),
    );

    // 4. 历史版本与一键回退
    const histCard = el(
      'div',
      { class: 'card' },
      el('h2', {}, '历史版本与一键回退'),
      el('p', { class: 'muted', style: { marginTop: 0 } }, '自动合并覆盖前的版本都会保留在此，可随时回退为最新提交。'),
      el(
        'div',
        { class: 'list-stack' },
        ...this.revisions.map((r, idx) =>
          el(
            'div',
            { class: 'list-row' },
            el(
              'div',
              { class: 'row-main' },
              el('div', { class: 'row-title' }, `#${r.revision} · ${r.summary || '状态更新'}`),
              el(
                'div',
                { class: 'row-sub' },
                `${r.deviceName || r.authorName || 'Web'} · ${new Date(r.createdAt).toLocaleString()}${r.mergeNote ? ` · ${r.mergeNote}` : ''}`,
              ),
            ),
            idx > 0
              ? el('button', {
                  onClick: async () => {
                    try {
                      await this.app.api.request(`/api/spaces/${this.app.activeSpaceId}/revert`, {
                        method: 'POST',
                        body: { revision: r.revision },
                      });
                      toast(`已回退到版本 #${r.revision}`);
                      await this.app.refreshCurrentTab();
                    } catch (e) {
                      toast(e.message);
                    }
                  },
                }, '回退到此版')
              : el('span', { class: 'muted' }, '当前'),
          ),
        ),
      ),
    );

    wrap.append(pairCard, spaceCard, devCard, histCard);

    // 5. 管理员：多用户管理
    if (this.app.user?.role === 'admin') {
      const adminCard = el(
        'div',
        { class: 'card' },
        el('h2', {}, '多用户管理（管理员）'),
        el(
          'div',
          { style: { display: 'flex', gap: '10px', flexWrap: 'wrap', alignItems: 'center', marginBottom: '12px' } },
          el('button', { class: 'primary', onClick: () => this.openCreateUser() }, '+ 新建用户'),
          el(
            'label',
            { style: { display: 'inline-flex', alignItems: 'center', gap: '6px', cursor: 'pointer' } },
            el('input', {
              type: 'checkbox',
              checked: this.allowRegistration,
              style: { width: 'auto' },
              onChange: async (e) => {
                try {
                  await this.app.api.request('/api/admin/settings', {
                    method: 'PATCH',
                    body: { allowRegistration: e.target.checked },
                  });
                  this.allowRegistration = e.target.checked;
                  toast(e.target.checked ? '已开启自助注册' : '已关闭自助注册');
                } catch (err) {
                  toast(err.message);
                }
              },
            }),
            '允许新用户自助注册',
          ),
        ),
        el(
          'div',
          { class: 'list-stack' },
          ...this.users.map((u) =>
            el(
              'div',
              { class: 'list-row' },
              el(
                'div',
                { class: 'row-main' },
                el('div', { class: 'row-title' }, `${u.displayName} (@${u.username})${u.role === 'admin' ? ' · 管理员' : ''}`),
                el('div', { class: 'row-sub' }, `${u.spaceCount} 个空间 · ${u.deviceCount} 台设备${u.disabled ? ' · 已禁用' : ''}`),
              ),
              u.id !== this.app.user.id
                ? el('button', {
                    class: u.disabled ? '' : 'danger',
                    onClick: async () => {
                      try {
                        await this.app.api.request(`/api/admin/users/${encodeURIComponent(u.id)}`, {
                          method: 'PATCH',
                          body: { disabled: !u.disabled },
                        });
                        toast(u.disabled ? '已启用用户' : '已禁用用户');
                        await this.app.refreshCurrentTab();
                      } catch (err) {
                        toast(err.message);
                      }
                    },
                  }, u.disabled ? '启用' : '禁用')
                : null,
            ),
          ),
        ),
      );
      wrap.appendChild(adminCard);
    }

    scroll.appendChild(wrap);
    container.append(topbar, scroll);
  }

  async generatePairing() {
    try {
      this.pairing = await this.app.api.request(`/api/spaces/${this.app.activeSpaceId}/pairing`, { method: 'POST' });
      this.app.renderShellContent();
    } catch (e) {
      toast(e.message);
    }
  }

  openCreateSpace() {
    const input = el('input', { placeholder: '例如：2026 秋季学期课表' });
    openSheet({
      title: '新建课表空间',
      bodyEl: el('div', { class: 'form-field' }, el('label', {}, '空间名称'), input),
      actions: [
        { label: '取消', onClick: (c) => c() },
        {
          label: '创建',
          cls: 'primary',
          onClick: async (close) => {
            try {
              const name = input.value.trim();
              if (!name) return toast('请输入空间名称');
              const res = await this.app.api.request('/api/spaces', { method: 'POST', body: { name } });
              this.app.spaces.push(res.space);
              this.app.selectSpace(res.space.id);
              toast('新空间已创建');
              close();
            } catch (e) {
              toast(e.message);
            }
          },
        },
      ],
    });
  }

  openCreateUser() {
    const userIn = el('input', { placeholder: '用户名' });
    const nameIn = el('input', { placeholder: '显示昵称' });
    const passIn = el('input', { type: 'password', placeholder: '初始密码（至少 6 位）' });
    const body = el(
      'div',
      {},
      el('div', { class: 'form-field' }, el('label', {}, '用户名'), userIn),
      el('div', { class: 'form-field' }, el('label', {}, '昵称'), nameIn),
      el('div', { class: 'form-field' }, el('label', {}, '密码'), passIn),
    );
    openSheet({
      title: '新建用户',
      bodyEl: body,
      actions: [
        { label: '取消', onClick: (c) => c() },
        {
          label: '创建',
          cls: 'primary',
          onClick: async (close) => {
            try {
              await this.app.api.request('/api/admin/users', {
                method: 'POST',
                body: { username: userIn.value.trim(), displayName: nameIn.value.trim(), password: passIn.value },
              });
              toast('用户已创建');
              close();
              await this.app.refreshCurrentTab();
            } catch (e) {
              toast(e.message);
            }
          },
        },
      ],
    });
  }

  openDayAdjustmentSheet() {
    const dateIn = el('input', { type: 'date', value: new Date().toISOString().slice(0, 10) });
    const modeSel = el('select', {}, el('option', { value: 'none' }, '当天停课 / 放假'), el('option', { value: 'weekday' }, '补课（改上星期几的课）'));
    const wkSel = el('select', {}, ...['周一', '周二', '周三', '周四', '周五', '周六', '周日'].map((l, i) => el('option', { value: String(i + 1) }, l)));
    const labelIn = el('input', { placeholder: '说明（如：国庆调休）' });
    const body = el(
      'div',
      {},
      el('div', { class: 'form-field' }, el('label', {}, '日期'), dateIn),
      el('div', { class: 'form-field' }, el('label', {}, '调整方式'), modeSel),
      el('div', { class: 'form-field' }, el('label', {}, '补课星期（仅补课模式生效）'), wkSel),
      el('div', { class: 'form-field' }, el('label', {}, '说明'), labelIn),
    );
    openSheet({
      title: '停课 / 调休设置',
      bodyEl: body,
      actions: [
        { label: '取消', onClick: (c) => c() },
        {
          label: '保存调整',
          cls: 'primary',
          onClick: async (close) => {
            try {
              await this.app.api.request(`/api/spaces/${this.app.activeSpaceId}/day-adjustments`, {
                method: 'POST',
                body: {
                  date: dateIn.value,
                  mode: modeSel.value,
                  weekday: modeSel.value === 'weekday' ? Number(wkSel.value) : null,
                  label: labelIn.value.trim(),
                },
              });
              toast('日期调整已保存');
              close();
            } catch (e) {
              toast(e.message);
            }
          },
        },
      ],
    });
  }

  openImportSheet() {
    const fileIn = el('input', { type: 'file', accept: '.ics,.csv,.xls' });
    const nameIn = el('input', { placeholder: '来源名称（可选，默认文件名）' });
    const body = el(
      'div',
      {},
      el('div', { class: 'form-field' }, el('label', {}, '选择课表文件（.ics / .csv / .xls）'), fileIn),
      el('div', { class: 'form-field' }, el('label', {}, '来源显示名称'), nameIn),
    );
    openSheet({
      title: '导入课表文件',
      bodyEl: body,
      actions: [
        { label: '取消', onClick: (c) => c() },
        {
          label: '导入并同步',
          cls: 'primary',
          onClick: async (close) => {
            const file = fileIn.files?.[0];
            if (!file) return toast('请先选择文件');
            try {
              const buf = await file.arrayBuffer();
              const bytes = new Uint8Array(buf);
              let bin = '';
              for (let i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i]);
              const contentBase64 = btoa(bin);
              await this.app.api.request(`/api/spaces/${this.app.activeSpaceId}/import/commit`, {
                method: 'POST',
                body: { filename: file.name, displayName: nameIn.value.trim() || file.name, contentBase64 },
              });
              toast('课表导入成功并已同步');
              close();
              await this.app.refreshCurrentTab();
            } catch (e) {
              toast(e.message);
            }
          },
        },
      ],
    });
  }
}
