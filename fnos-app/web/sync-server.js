function el(tag, attrs = {}, ...children) {
  const node = document.createElement(tag);
  for (const [k, v] of Object.entries(attrs)) {
    if (v === null || v === undefined || v === false) continue;
    if (k === 'class') node.className = v;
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

export function createSyncServerPanel({ container, base, getWorkspaceId, post, onSynced }) {
  let state = null;
  let lastPairing = null;
  let message = '';
  let busy = false;

  async function requestStatus() {
    const wsId = getWorkspaceId();
    const q = wsId ? `?workspaceId=${encodeURIComponent(wsId)}` : '';
    const r = await fetch(`${base}/api/sync-server/status${q}`);
    const data = await r.json();
    if (!r.ok) throw new Error(data.error || '读取协同服务器状态失败');
    state = data;
    render();
  }

  async function runAction(fn, successMsg = '') {
    if (busy) return;
    busy = true;
    message = '正在处理…';
    render();
    try {
      await fn();
      if (successMsg) message = successMsg;
      await requestStatus();
    } catch (err) {
      message = err.message || '操作失败';
      render();
    } finally {
      busy = false;
      render();
    }
  }

  function renderClientCard(client) {
    const card = el('section', { class: 'panel' });
    card.append(
      el('h3', {}, '一、作为客户端：连接协同服务器（如 ECS 100.93.75.119:8780）'),
      el(
        'p',
        { class: 'hint' },
        '连接后，当前工作区与 X08E、Android 手机、iOS/桌面网页自动实时同步并字段级合并，不再出现繁琐冲突弹窗；原有 WebDAV 绑定与本机数据完整保留，可随时切回。',
      ),
    );

    if (client?.connected) {
      const syncTime = client.lastSyncAt ? new Date(client.lastSyncAt).toLocaleString() : '尚未同步';
      card.append(
        el(
          'p',
          {},
          `当前状态：已连接「${client.spaceName}」（#${client.baseRevision}） · 账号 ${client.username} · 实时通道：${client.realtimeOnline ? '在线' : '重连中'} · 最近同步：${syncTime}`,
        ),
        el('p', { class: 'hint' }, `服务器地址：${client.serverUrl}`),
      );
      if (client.lastMergeNote) card.append(el('p', { class: 'hint' }, `最近合并说明：${client.lastMergeNote}`));
      if (client.lastError) card.append(el('p', { role: 'alert' }, `最近错误：${client.lastError}`));

      card.append(
        el(
          'nav',
          {},
          el(
            'button',
            {
              class: 'primary',
              disabled: busy,
              onClick: () =>
                runAction(async () => {
                  const res = await post('/api/sync-server/client/sync', {});
                  if (onSynced) await onSynced();
                  message = `同步完成：版本 #${res.revision}${res.mergeNote ? ` · ${res.mergeNote}` : ''}`;
                }),
            },
            '立即同步',
          ),
          el(
            'button',
            {
              class: 'danger',
              disabled: busy,
              onClick: () =>
                runAction(async () => {
                  await post('/api/sync-server/client/disconnect', {});
                  if (onSynced) await onSynced();
                }, '已断开协同服务器连接，本工作区数据与原 WebDAV 绑定均已保留'),
            },
            '断开连接（切回本地 / WebDAV）',
          ),
        ),
      );
      return card;
    }

    const urlInput = el('input', { type: 'url', value: 'http://100.93.75.119:8780', placeholder: 'http://100.93.75.119:8780' });
    const codeInput = el('input', { type: 'text', maxlength: 6, placeholder: '6 位一次性配对码（推荐）' });
    const uploadCheck = el('input', { type: 'checkbox', checked: true });
    const userInput = el('input', { type: 'text', placeholder: '或：用户名' });
    const passInput = el('input', { type: 'password', placeholder: '账号密码' });
    const newSpaceInput = el('input', { type: 'text', placeholder: '可选：新建空间名称（留空加入默认空间）' });

    card.append(
      el('label', {}, '协同服务器地址', urlInput),
      el('label', {}, '方式 A：6 位配对码直连', codeInput),
      el('label', {}, uploadCheck, ' 首次连接保留并自动合并本工作区现有课表'),
      el('label', {}, '方式 B：账号密码登录', userInput),
      el('label', {}, '密码', passInput),
      el('label', {}, '新建空间名称（可选）', newSpaceInput),
      el(
        'nav',
        {},
        el(
          'button',
          {
            class: 'primary',
            disabled: busy,
            onClick: () => {
              const code = codeInput.value.trim();
              if (code) {
                return runAction(async () => {
                  const res = await post('/api/sync-server/client/pair', {
                    serverUrl: urlInput.value.trim(),
                    code,
                    uploadLocalFirst: uploadCheck.checked,
                  });
                  if (onSynced) await onSynced();
                  message = `已配对连接「${res.status?.spaceName || ''}」(#${res.revision})`;
                });
              }
              return runAction(async () => {
                const res = await post('/api/sync-server/client/login', {
                  serverUrl: urlInput.value.trim(),
                  username: userInput.value.trim(),
                  password: passInput.value,
                  createSpaceName: newSpaceInput.value.trim(),
                  uploadLocalFirst: uploadCheck.checked,
                });
                if (onSynced) await onSynced();
                message = `已登录连接「${res.status?.spaceName || ''}」(#${res.revision})`;
              });
            },
          },
          '连接协同服务器',
        ),
      ),
    );
    return card;
  }

  function renderHostCard(host) {
    const card = el('section', { class: 'panel' });
    card.append(
      el('h3', {}, '二、作为服务器端：在本机 fnOS 开启协同同步服务'),
      el(
        'p',
        { class: 'hint' },
        '开启后，本机 fnOS 将独立提供多用户协同同步服务（含面向 iOS/手机/桌面的响应式课表 Web UI 与 WebSocket 实时推送），无需额外部署外部 ECS。内置服务端数据库独立保存在应用数据目录 sync-server-data/dormpanel-sync.sqlite 中，不随常规 FPK 加密备份导出，如需备份请单独妥善留存或导出 ICS。',
      ),
    );

    if (!host?.available) {
      card.append(el('p', { role: 'alert' }, '未检测到内置 sync-server 组件，请使用最新构建包安装。'));
      return card;
    }

    const enabledCheck = el('input', { type: 'checkbox', checked: Boolean(host.enabled) });
    const hostInput = el('input', { type: 'text', value: host.host || '0.0.0.0' });
    const portInput = el('input', { type: 'number', min: 1024, max: 65535, value: host.port || 8780 });
    const publicUrlInput = el('input', {
      type: 'url',
      value: host.publicUrl || `http://${location.hostname || '127.0.0.1'}:${host.port || 8780}`,
      placeholder: 'http://NAS地址:8780',
    });
    const secureCheck = el('input', { type: 'checkbox', checked: Boolean(host.secureCookie) });

    card.append(
      el(
        'p',
        {},
        `服务状态：${host.running ? `运行中（${host.host}:${host.port}）` : host.enabled ? '启动失败' : '已关闭'}`,
      ),
    );
    if (host.lastError) card.append(el('p', { role: 'alert' }, `最近错误：${host.lastError}`));

    card.append(
      el('label', {}, enabledCheck, ' 启用本机协同同步服务器'),
      el('label', {}, '监听地址', hostInput),
      el('label', {}, '监听端口（1024–65535）', portInput),
      el('label', {}, '对外访问地址（写入配对码与 Web 入口）', publicUrlInput),
      el('label', {}, secureCheck, ' 仅 HTTPS 传输 Cookie（配置了 HTTPS 反代时勾选）'),
      el(
        'nav',
        {},
        el(
          'button',
          {
            class: 'primary',
            disabled: busy,
            onClick: () =>
              runAction(async () => {
                await post('/api/sync-server/host/config', {
                  enabled: enabledCheck.checked,
                  host: hostInput.value.trim(),
                  port: Number(portInput.value),
                  publicUrl: publicUrlInput.value.trim(),
                  secureCookie: secureCheck.checked,
                });
              }, enabledCheck.checked ? '已保存配置并启动本机协同服务器' : '已关闭本机协同服务器'),
          },
          '保存并应用',
        ),
        host.running
          ? el(
              'a',
              { href: host.publicUrl, target: '_blank', rel: 'noopener noreferrer', class: 'button-link' },
              `打开协同 Web 页面 (${host.publicUrl})`,
            )
          : null,
      ),
    );

    if (host.running) {
      if (host.needsSetup) {
        const adminUser = el('input', { type: 'text', placeholder: '管理员用户名（如 admin）' });
        const adminPass = el('input', { type: 'password', placeholder: '至少 6 位密码' });
        card.append(
          el('h4', {}, '首次初始化管理员账号'),
          el('label', {}, '用户名', adminUser),
          el('label', {}, '密码', adminPass),
          el(
            'button',
            {
              class: 'primary',
              disabled: busy,
              onClick: () =>
                runAction(async () => {
                  await post('/api/sync-server/host/setup', {
                    username: adminUser.value.trim(),
                    password: adminPass.value,
                    displayName: adminUser.value.trim(),
                  });
                }, '内置协同服务器初始化完成'),
            },
            '创建管理员并初始化空间',
          ),
        );
      } else {
        const regCheck = el('input', { type: 'checkbox', checked: Boolean(host.allowRegistration) });
        card.append(
          el('h4', {}, '服务管理与设备配对'),
          el(
            'label',
            {},
            regCheck,
            ' 允许新用户自助注册',
            el(
              'button',
              {
                disabled: busy,
                onClick: () =>
                  runAction(
                    () => post('/api/sync-server/host/settings', { allowRegistration: regCheck.checked }),
                    '已更新注册开关',
                  ),
              },
              '更新',
            ),
          ),
        );

        if (lastPairing) {
          card.append(
            el(
              'p',
              { class: 'panel' },
              `6 位一次性配对码（空间「${lastPairing.spaceName}」，10 分钟有效）：${lastPairing.code} · 地址：${lastPairing.serverUrl}`,
            ),
          );
        }

        card.append(el('h4', {}, `课表空间（${host.spaces.length}）`));
        for (const sp of host.spaces) {
          card.append(
            el(
              'div',
              {},
              `${sp.name}（所属：${sp.ownerUsername} · 版本 #${sp.currentRevision}） `,
              el(
                'button',
                {
                  disabled: busy,
                  onClick: () =>
                    runAction(async () => {
                      const res = await post('/api/sync-server/host/pairing', { spaceId: sp.id });
                      lastPairing = res.pairing;
                    }, '已生成 6 位设备配对码'),
                },
                '生成配对码',
              ),
            ),
          );
        }

        card.append(el('h4', {}, `已连接设备（${host.devices.length}）`));
        if (!host.devices.length) {
          card.append(el('p', { class: 'hint' }, '暂无已配对或登录的外部设备'));
        } else {
          for (const d of host.devices) {
            card.append(
              el(
                'div',
                {},
                `${d.name} (${d.platform}) · 用户 ${d.ownerUsername} · 空间 ${d.spaceName || '未绑定'} `,
                el(
                  'button',
                  {
                    class: 'danger',
                    disabled: busy,
                    onClick: () =>
                      runAction(
                        () => post('/api/sync-server/host/revoke-device', { deviceId: d.id }),
                        `已断开设备 ${d.name}`,
                      ),
                  },
                  '吊销',
                ),
              ),
            );
          }
        }
      }
    }
    return card;
  }

  function render() {
    container.replaceChildren();
    container.append(el('h2', {}, '协同服务器设置（客户端与服务端）'));
    if (message) container.append(el('p', { role: 'status' }, message));
    if (!state) {
      container.append(el('p', {}, '正在读取协同服务器状态…'));
      return;
    }
    container.append(renderClientCard(state.client), renderHostCard(state.host));
  }

  return {
    async open() {
      message = '';
      render();
      try {
        await requestStatus();
      } catch (err) {
        message = err.message || '读取失败';
        render();
      }
    },
    refresh() {
      return requestStatus().catch(() => {});
    },
  };
}
