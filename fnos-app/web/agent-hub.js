const byId = id => document.getElementById(id);
const content = byId('hub-content');
const dialog = byId('hub-dialog');
const feedback = byId('hub-feedback');
let csrf, state, selected, page = 0;
const snapshots = new Map();
let refreshView, privileged, approval, timer, refreshing = false, lifetime = 0;
const pendingForm = new Map();
const indexKey = 'dormpanel.agent.operations.v1';
const operationIndex = () => JSON.parse(localStorage.getItem(indexKey) ?? '[]');

async function remember(kind, host, payload, workflowBindings = null) {
  const principal = state.principal;
  const binding = host ? state.hosts.find(row => row.id === host)?.controlBinding : JSON.stringify(workflowBindings);
  const bytes = new TextEncoder().encode(JSON.stringify(payload));
  const hash = Array.from(new Uint8Array(await crypto.subtle.digest('SHA-256', bytes)),
    n => n.toString(16).padStart(2, '0')).join('');
  const rows = operationIndex();
  const previousForm = pendingForm.get(dialog.formTicket);
  if (dialog.open && previousForm && (previousForm.hash !== hash || previousForm.kind !== kind ||
    previousForm.binding !== binding || previousForm.host !== host))
    throw new Error('当前表单已有待核对操作。请恢复原参数，或先核对回执。');
  const existing = rows.find(row => !row.confirmed && row.kind === kind && row.host === host && row.hash === hash && row.principal === principal);
  if (existing) {
    if (existing.binding !== binding) throw new Error('原操作授权已变化，只能按原操作身份核对');
    if (dialog.open) pendingForm.set(dialog.formTicket, existing);
    return existing;
  }
  const id = uuid7();
  const outstanding = rows.filter(row => !row.confirmed);
  if (outstanding.length >= 128) throw new Error('请先核对浏览器中的原操作');
  const entry = { id, kind, host, hash, principal, binding };
  localStorage.setItem(indexKey, JSON.stringify([...rows.filter(row => row.confirmed).slice(-32),
    ...outstanding, entry]));
  if (dialog.open) pendingForm.set(dialog.formTicket, entry);
  return entry;
}

function confirmOperation(id) {
  localStorage.setItem(indexKey, JSON.stringify(operationIndex().map(row =>
    row.id === id ? { ...row, confirmed:true } : row)));
}

function invalidate() {
  lifetime++;
  privileged?.clear();
  privileged = null;
  if (approval && dialog.open) dialog.close();
  approval = null;
}

async function observe() {
  const aggregate = await call({ mode:'aggregate' });
  snapshots.clear();
  for (const host of aggregate.hosts) {
    if (host.snapshot) snapshots.set(host.id, { ...host.snapshot, cached:!host.current, time:host.time });
    const indicator = [...byId('hub-hosts').querySelectorAll('[data-source]')].find(node => node.dataset.source === host.id);
    if (indicator) indicator.textContent = !host.enabled ? '停用' : !host.snapshot ? '等待主机同步' :
      host.current ? '活动 ' + host.snapshot.tasks.filter(task => task.observation === 'ACTIVE').length :
        '离线缓存 · ' + new Date(host.time).toLocaleString();
  }
}

async function refresh() {
  if (document.hidden || !state || refreshing) return;
  refreshing = true;
  const generation = page;
  try {
    const status = await call({ mode:'status' });
    if (generation !== page || document.hidden) return;
    const previous = state.hosts.find(host => host.id === selected);
    const next = status.hosts.find(host => host.id === selected);
    if (status.enabled !== state.enabled || previous?.enabled !== next?.enabled ||
      previous?.controlBinding !== next?.controlBinding || previous?.url !== next?.url || previous?.pin !== next?.pin) {
      invalidate();
      await updateStatus();
      return;
    }
    state = status;
    if (status.enabled) await observe();
    if (generation !== page || document.hidden) return;
    await privileged?.check();
    await approval?.();
    await refreshView?.();
  } catch (error) {
    if (generation === page) {
      invalidate();
      feedback.textContent = error.message;
    }
  } finally {
    refreshing = false;
  }
}

function watchVisibility() {
  clearInterval(timer);
  if (document.hidden) invalidate();
  else {
    timer = setInterval(refresh, 4_000);
    void refresh();
  }
}
document.addEventListener('visibilitychange', watchVisibility);


function element(tag, text) {
  const node = document.createElement(tag);
  if (text != null) node.textContent = text;
  return node;
}

function button(label, action) {
  const node = element('button', label);
  node.type = 'button';
  node.onclick = () => run(action, node);
  return node;
}

async function run(action, target) {
  if (target) target.disabled = true;
  try {
    await action();
  } catch (error) {
    feedback.textContent = error.message;
  } finally {
    if (target) target.disabled = false;
  }
}

async function call(input, signal = AbortSignal.timeout(15_000)) {
  const response = await fetch('./api/agent-hub', {
    method: 'POST', cache: 'no-store', signal,
    headers: { 'Content-Type': 'application/json', 'x-dormpanel-csrf': csrf },
    body: JSON.stringify(input),
  });
  const result = await response.json();
  if ([401,403].includes(response.status)) {
    ++page;
    invalidate();
    content.replaceChildren();
    if (dialog.open) dialog.close();
  }
  if (!response.ok) {
    const detail = result.error || result.detail || 'Bridge 返回 ' + response.status;
    const suffix = result.admission === 'notAccepted' ? ' · 本次派送未接收，请核对原操作' : '';
    throw new Error(detail + suffix);
  }
  return result;
}

function form(title, fields, submit) {
  const ticket = Symbol();
  pendingForm.clear();
  dialog.formTicket = ticket;
  const host = byId('hub-fields');
  host.replaceChildren();
  const controls = fields.map(({ label, name, secret, text, options, value }) => {
    const wrapper = element('label', label);
    const control = element(options ? 'select' : text ? 'textarea' : 'input');
    control.name = name;
    control.required = true;
    control.autocomplete = 'off';
    if (secret) control.type = 'password';
    options?.forEach(item => control.add(new Option(item, item)));
    if (value != null) control.value = value;
    wrapper.append(control);
    host.append(wrapper);
    return control;
  });
  byId('hub-dialog-title').textContent = title;
  byId('hub-submit').hidden = !submit;
  byId('hub-form').onsubmit = event => {
    event.preventDefault();
    const data = Object.fromEntries(controls.map(control => [control.name, control.value]));
    void run(async () => {
      await submit(data);
      if (dialog.open && ticket === dialog.formTicket) dialog.close();
    }, byId('hub-submit'));
  };
  if (!dialog.open) dialog.showModal();
  return host;
}

dialog.onclose = () => {
  if (dialog.open) return;
  approval = null;
  byId('hub-fields').replaceChildren();
  byId('hub-form').onsubmit = null;
};
byId('hub-close').onclick = () => dialog.close();
addEventListener('pagehide', () => {
  page++;
  clearInterval(timer);
  invalidate();
  content.replaceChildren();
  if (dialog.open) dialog.close();
});

async function updateStatus() {
  state = await call({ mode: 'status' });
  const hosts = byId('hub-hosts');
  hosts.replaceChildren();
  byId('hub-enabled').textContent = state.enabled ? '关闭 Agent Hub' : '启用 Agent Hub';
  byId('hub-pair').disabled = !state.enabled;
  byId('hub-workflows').disabled = !state.enabled;
  if (!state.enabled) snapshots.clear();
  if (state.enabled) await observe();
  for (const host of state.hosts) {
    const summary = snapshots.get(host.id);
    const label = state.enabled && host.enabled
      ? summary ? summary.cached ? `上次同步 ${new Date(summary.time).toLocaleString()}` :
        `活动 ${summary.tasks.filter(task => task.observation === 'ACTIVE').length}` : '暂未连接'
      : '停用';
    const card = element('div');
    card.className = 'panel';
    const indicator = element('p', label);
    indicator.dataset.source = host.id;
    card.append(button(host.label, () => showHost(host.id)), indicator);
    hosts.append(card);
  }
  if (state.enabled && state.hosts.some(host => host.id === selected)) await showHost(selected);
  else content.replaceChildren(element('h2', state.enabled ? '选择 Bridge 主机' : 'Agent Hub 已关闭'));
  feedback.textContent = state.enabled ? `已配置 ${state.hosts.length} 台主机` : '启用后可以添加 Bridge。';
}

function uuid7() {
  const bytes = crypto.getRandomValues(new Uint8Array(16));
  let time = BigInt(Date.now());
  for (let i = 5; i >= 0; i--) { bytes[i] = Number(time & 255n); time >>= 8n; }
  bytes[6] = (bytes[6] & 15) | 112;
  bytes[8] = (bytes[8] & 63) | 128;
  const hex = Array.from(bytes, byte => byte.toString(16).padStart(2, '0')).join('');
  return [hex.slice(0, 8), hex.slice(8, 12), hex.slice(12, 16), hex.slice(16, 20), hex.slice(20)].join('-');
}

async function command(host, payload) {
  const { id:operationId, binding } = await remember('command', host, payload);
  try {
    const receipt = await call({ mode:'command', host, binding, command:{ ...payload, operationId } });
    if (receipt.operationId === operationId && ['accepted','received','rejected','observed','failed'].includes(receipt.state)) confirmOperation(operationId);
    feedback.textContent = [receipt.state, operationId, receipt.reason].filter(Boolean).join(' · ');
    return receipt;
  } catch (error) {
    throw new Error(error.message + ' · ' + operationId + '。可核对原操作，或保留原参数重新提交。');
  }
}

async function showRecovery() {
  invalidate();
  refreshView = null;
  selected = null;
  ++page;
  content.replaceChildren(element('h2', '核对浏览器中的原操作'));
  for (const row of operationIndex().filter(row => row.principal === state.principal).reverse()) {
    content.append(button((row.kind === 'workflow' ? '工作流 · ' : '控制 · ') + row.id, async () => {
      const evidence = await call(row.kind === 'workflow' ? { mode:'workflowCreation', operationId:row.id } :
        { mode:'read', host:row.host, view:'receipt', id:row.id });
      if (evidence.found || evidence.operationId === row.id && ['received','accepted','rejected','observed','failed'].includes(evidence.state)) {
        confirmOperation(row.id);
      }
      form('原操作核对', []).append(element('pre', JSON.stringify(evidence, null, 2)));
    }));
  }
}

function todoFromUrl() {
  const params = new URLSearchParams(location.hash.slice(1));
  if (!params.has('workspace')) return null;
  const occurrence = params.get('occurrence');
  return { context:{ workspaceId:params.get('workspace') }, link:{ dataset:params.get('dataset'),
    owner:params.get('owner'), task:params.get('task'), occurrence:occurrence ? Number(occurrence) : null } };
}

async function associateTodo(todo, host, id, remove = false, expected = undefined) {
  const prior = await call({ mode:'sharedTodo', host, id });
  if (prior.link && JSON.stringify(prior.link) !== JSON.stringify(todo.link) ||
    !prior.link && remove) throw new Error('任务已有不同的关联，或关联已经解除');
  if (expected !== undefined && expected !== prior.revision) throw new Error('页面中的关联修订已变化');
  if (!remove && prior.link) return showTodo(todo);
  const saved = await call({ mode:'saveSharedTodo', host, id, revision:prior.revision,
    link:remove ? null : todo.link, context:todo.context });
  if (saved.conflict) throw new Error('已有其他客户端更新，请重新读取当前关联');
  await showTodo(todo);
}

async function showTodo(todo) {
  selected = null;
  invalidate();
  refreshView = null;
  const generation = ++page;
  const query = new URLSearchParams({ view:'todo.task', workspaceId:todo.context.workspaceId, id:todo.link.task });
  const response = await fetch('./api/productivity?' + query, { cache:'no-store' });
  if (!response.ok) throw new Error('无法读取 Todo 当前版本');
  const version = await response.json();
  const current = { link:todo.link, context:{ workspaceId:version.workspaceId, version:version.version,
    catalogVersion:version.catalogVersion } };
  const evidence = await call({ mode:'todoTasks', ...current });
  if (generation !== page || document.hidden) return;
  current.title = evidence.text.slice(0, 160);
  current.prompt = evidence.text;
  content.replaceChildren(element('h2', 'Todo · AI 任务'), element('p', evidence.text));
  for (const row of evidence.items) {
    const host = state.hosts.find(host => host.id === row.host);
    content.append(element('p', [host?.label, row.id, row.state].filter(Boolean).join(' · ')),
      button('解除共享关联', () => form('解除共享关联', [], () => associateTodo(current, row.host, row.id, true, row.revision))));
  }
  for (const host of state.hosts.filter(row => row.enabled && row.controlPaired)) {
    content.append(button('选择任务 · ' + host.label, () => showHost(host.id, current)));
  }
  const home = element('a', '返回 Todo 确认业务完成');
  home.href = './#todo';
  content.append(home);
}

async function showHost(id, todo = null) {
  const host = state.hosts.find(host => host.id === id);
  if (!host) return;
  invalidate();
  refreshView = null;
  selected = id;
  const current = ++page;
  const read = (view, extra) => call({ mode: 'read', host: id, view, ...extra });
  const manage = async (mode, data) => { await call({ mode, host: id, ...data }); await updateStatus(); };
  const heading = element('h2', host.label);
  const actions = element('nav');
  const result = element('section');
  content.replaceChildren(heading, element('p', `${host.id} · ${host.url}`), actions, result);
  let view = 0;
  const show = node => { if (page === current && !document.hidden) result.replaceChildren(node); };
  const selectView = draw => {
    invalidate();
    const version = ++view;
    refreshView = draw && (() => draw(node => { if (view === version) show(node); }));
    return refreshView?.();
  };
  const live = paint => {
    const snapshot = snapshots.get(id);
    const list = taskList(snapshot?.tasks ?? [], false);
    list.prepend(element('p', snapshot?.cached ? '离线缓存 · ' + new Date(snapshot.time).toLocaleString() :
      snapshot ? '同步于 ' + new Date(snapshot.time).toLocaleTimeString() : '等待主机同步'));
    paint(list);
  };
  const json = value => element('pre', JSON.stringify(value, null, 2));
  actions.append(
    button(host.enabled ? '停用连接' : '启用连接', () => manage('enable', { enabled: !host.enabled })),
    button('更新地址或证书', () => form('核对同一 Bridge 的新连接', [
      { label:'显示名称', name:'label', value:host.label }, { label:'HTTPS 地址', name:'url', value:host.url },
      { label:'SHA-256 指纹', name:'pin', value:host.pin }, { label:'公开证书（PEM）', name:'cert', text:true },
    ], data => manage('updateHost', data))),
    button('移除主机', () => form('移除 ' + host.label, [], () => manage('remove'))),
  );
  if (!host.enabled) return;
  actions.append(button(host.controlPaired ? '解除个人配对' : '绑定个人控制配对', () =>
    form(host.controlPaired ? '解除个人配对' : '绑定个人控制配对',
      host.controlPaired ? [] : [{ label: 'Bridge 新签发的配对码', name: 'code', secret: true }],
      data => manage(host.controlPaired ? 'unbind' : 'bind', data))));
  actions.append(button(host.ipcObserve ? '收回 CLI/MCP 主机访问' : '授权 CLI/MCP 观察', () =>
    manage('enableIpcObservation', { enabled: !host.ipcObserve })));
  if (host.ipcObserve) actions.append(button(host.ipcControlPaired ? '解除 CLI/MCP 配对' : '绑定 CLI/MCP 独立配对', () =>
    form('CLI / MCP 使用独立 Bridge 身份', host.ipcControlPaired ? [] :
      [{ label: 'Bridge 新签发的配对码', name: 'code', secret: true }],
    data => manage(host.ipcControlPaired ? 'unbindIpc' : 'bindIpc', data))));
  if (state.lan) {
    actions.append(button('签发移动端配对', () => form('签发移动端配对', [
      { label:'设备名称', name:'label' }, { label:'Bridge 新签发的独立配对码', name:'code', secret:true },
      { label:'提醒与 Todo 关系', name:'collaboration', options:['本设备独立', '加入本管理员的协作范围'] },
      { label:'fnOS 业务操作摘要', name:'business', options:['不共享', '共享给此设备'] },
    ], async data => {
      const material = await call({ mode:'mobileInvite', host:id, ...data,
        collaborate:data.collaboration !== '本设备独立', businessEvents:data.business !== '不共享' });
      form('移动端短期配对 JSON', []).append(json(material));
    })));
    for (const client of host.mobileClients) actions.append(button('解除移动配对 · ' + client.label, () =>
      form('解除移动配对', [], () => manage('mobileRevoke', { client:client.id }))));
  }
  actions.append(
    button('实时任务', () => selectView(live)),
    button('历史任务', async () => { selectView(null); await history(); }),
    button('今日统计', async () => { selectView(null); show(json((await read('statistics', { zone:Intl.DateTimeFormat().resolvedOptions().timeZone })).total)); }),
  );
  async function history(before) {
    const data = await read('history', before ? { before } : {});
    const list = taskList(data.items, false);
    if (data.next) list.append(button('下一页', () => history(data.next)));
    show(list);
  }
  const taskList = (items, managed) => {
    const list = element('div');
    if (!items.length) list.append(element('p', '暂无任务。'));
    for (const task of items) {
      const text = `${task.title || task.taskTitle || task.provider} · ${task.state}`;
      list.append(managed ? button(text, () => openTask(task.id)) : element('p', text));
    }
    return list;
  };
  await selectView(live);
  if (!host.controlPaired) return;
  const readReceipt = () => form('核对原回执', [{ label: '操作 UUIDv7', name: 'id' }],
    async data => show(json(await read('receipt', data))));
  actions.append(
    button('托管队列', () => selectView(async paint => {
      if (snapshots.get(id)?.cached !== false) {
        paint(element('p', '等待主机权威同步'));
        return;
      }
      paint(taskList((await read('queue')).items, true));
    })),
    button('项目与工作区', async () => showProjects()),
    button('操作回执', () => { selectView(null); return showReceipts(); }),
    button('审计', async () => { selectView(null); show(json(await read('audit'))); }),
  );
  async function showReceipts(before) {
    const generation = view;
    const [remote, local] = await Promise.all([read('receipts', before ? { before } : {}), read('journal')]);
    if (view !== generation || page !== current || document.hidden) return;
    const panel = element('div');
    panel.append(button('按操作 ID 核对', readReceipt), element('h3', 'Bridge 回执'), json(remote.items));
    if (remote.next) panel.append(button('下一页', () => showReceipts(remote.next)));
    if (before) panel.append(button('第一页', () => showReceipts()));
    panel.append(element('h3', 'Hub 已记下的操作意图'));
    for (const entry of local.items) panel.append(button([entry.action ?? '原操作', entry.operationId].join(' · '),
      async () => show(json(await read('receipt', { id:entry.operationId })))));
    show(panel);
  }
  if (todo) {
    actions.prepend(button('返回关联 Todo', () => showTodo(todo)));
    await showProjects();
  }
  async function showProjects() {
    selectView(null);
    const control = await read('control');
    const { projects } = control;
    const panel = element('div');
    for (const project of projects) {
      panel.append(element('h3', project.id), element('p', project.scopes.join(' · ')));
      if (project.scopes.includes('task_control') && project.workspaces.length && project.providers.length)
        panel.append(button('新建任务', () => create(project, control, null, todo)));
      if (project.scopes.includes('git_write') && project.worktree)
        panel.append(button('新建受管 Worktree', async () => {
          const facts = await read('workspace', { id:project.id });
          form('新建受管 Worktree', [
            { label:'已授权 Git 引用', name:'base', options:[...new Set([project.base, ...facts.branches].filter(Boolean))] },
          ], data => command(id, { action:'worktreeCreate', project:project.id, base:data.base, confirm:true }));
        }));
      for (const workspace of project.workspaces) {
        panel.append(button('工作区 · ' + workspace, async () => {
          selectView(null);
          const lease = lifetime;
          const data = await read('workspace', { id:workspace, diff:project.diff });
          if (lease !== lifetime || page !== current || document.hidden) return;
          const details = element('section');
          details.append(json(data));
          if (project.scopes.includes('git_write') &&
            data.managedWorktrees?.some(row => row.id === workspace && row.state === 'ready')) {
            details.append(button('检查并移除受管 Worktree', () => form('由 Bridge 核对占用和本地修改', [],
              () => command(id, { action:'worktreeRemove', workspace, confirm:true }))));
          }
          show(details);
          privileged = { clear:() => result.replaceChildren(), check:async () => {
            if (snapshots.get(host.id)?.cached !== false) throw new Error('工作区授权待核对');
            await read('workspace', { id:workspace });
            if (project.diff) {
              const current = await read('control');
              if (!current.projects.some(row => row.id === project.id && row.diff &&
                row.scopes.includes('session_content') && row.workspaces.includes(workspace))) {
                throw new Error('工作区 Diff 授权已失效');
              }
            }
          } };
        }));
      }
    }
    if (todo) for (const task of control.tasks.slice(0, 32)) {
      panel.append(button('关联已有任务 · ' + (task.title ?? task.id), () => form('发布共享关联', [],
        () => associateTodo(todo, id, task.id))));
    }
    show(panel);
  }
  function create(project, control, task, todo) {
    const fields = form(task ? '继续会话' : '新建托管任务', [
      { label:'Provider', name:'provider', options:task ? [task.provider] : project.providers },
      { label:'工作区', name:'workspace', options:task ? [task.workspace] : project.workspaces },
      { label:'标题', name:'title', value:task?.title ?? todo?.title },
      { label:'指令', name:'prompt', text:true, value:todo?.prompt },
      { label:'优先级', name:'priority', options:Array.from({ length:11 }, (_, i) => String(i - 5)), value:'0' },
      { label:'执行方式', name:'startMode', options:['加入队列','资源空闲时直接执行'] },
      { label:'依赖条件', name:'dependencyMode', options:['前序执行成功','前序已人工验收'] },
      { label:'模型', name:'model', options:['主机默认'] },
      { label:'推理等级', name:'effort', options:['主机默认'] },
    ], async data => {
      const dependencies = Array.from(rows.querySelectorAll('input:checked'), input => input.value);
      if (dependencies.length > 8) throw new Error('最多选择 8 项依赖');
      const receipt = await command(id, { ...data, action:'create', priority:Number(data.priority),
        startMode:data.startMode === '加入队列' ? 'queue' : 'immediate',
        dependencyMode:data.dependencyMode === '前序执行成功' ? 'success' : 'verified',
        model:data.model === '主机默认' ? undefined : data.model,
        effort:data.effort === '主机默认' ? undefined : data.effort, dependencies, session:task?.session });
      if (todo && receipt.target && ['accepted','received'].includes(receipt.state)) {
        form('任务已创建，发布 Todo 关联', [], () => associateTodo(todo, id, receipt.target));
      }
    });
    const picker = name => fields.querySelector('[name="' + name + '"]');
    const rows = element('fieldset');
    fields.append(rows);
    const updateDependencies = () => {
      rows.replaceChildren(element('legend', '可选依赖'));
      for (const row of control.tasks.filter(row => row.workspace === picker('workspace').value && row.id !== task?.id).slice(0, 16)) {
        const field = element('label', row.title ?? row.id);
        const input = element('input');
        input.type = 'checkbox';
        input.value = row.id;
        field.prepend(input);
        rows.append(field);
      }
    };
    const models = () => control.providers[picker('provider').value]?.models ?? [];
    const replaceOptions = (name, values) =>
      picker(name).replaceChildren(...['主机默认', ...values].map(value => new Option(value, value)));
    const updateEffort = () => replaceOptions('effort', models().find(row => row.id === picker('model').value)?.efforts ?? []);
    const updateModels = () => { replaceOptions('model', models().map(row => row.id)); updateEffort(); };
    picker('provider').onchange = updateModels;
    picker('model').onchange = updateEffort;
    picker('workspace').onchange = updateDependencies;
    updateModels();
    updateDependencies();
  }
  async function openTask(taskId) {
    selectView(null);
    const lease = lifetime;
    const task = await read('task', { id:taskId });
    const control = await read('control');
    if (lease !== lifetime || page !== current || document.hidden) return;
    const panel = element('div');
    const project = control.projects.find(project => project.id === task.project);
    const provider = control.providers[task.provider];
    panel.append(element('h3', task.title || task.provider), element('p', `${task.state} · ${task.reason ?? task.project}`));
    panel.append(button('查看共享 Todo', async () => {
      const { link, revision } = await call({ mode:'sharedTodo', host:id, id:taskId });
      const facts = form('协作 Todo · 修订 ' + revision, []);
      facts.append(link ? json(link) : element('p', '当前没有共享关系。'));
    }));
    const offer = (label, action) => panel.append(button(label, () =>
      form(label, [], () => command(id, { action, task: taskId }))));
    if (project?.scopes.includes('task_control')) {
      if (['queued', 'resource', 'dependency'].includes(task.state)) {
        offer('取消排队', 'cancel');
        panel.append(button('调整优先级', () => form('调整优先级', [
          { label:'优先级', name:'priority', options:['-5','-4','-3','-2','-1','0','1','2','3','4','5'], value:String(task.priority) },
        ], data => command(id, { action:'priority', task:taskId, priority:Number(data.priority) }))));
      }
      if (['waiting', 'running'].includes(task.state) && provider?.interrupt) offer('中断', 'interrupt');
      if (['waiting', 'running'].includes(task.state) && provider?.steer) panel.append(button('补充指令', () =>
        form('补充指令', [{ label:'指令', name:'prompt', text:true }], data =>
          command(id, { action:'steer', task:taskId, prompt:data.prompt }))));
      if (['succeeded', 'failed', 'cancelled'].includes(task.state))
        panel.append(button('继续会话', () => create(project, control, task)));
      if (['failed','cancelled'].includes(task.state)) offer('重试已终结任务', 'retry');
      if (task.state === 'succeeded' && !task.verified) offer('确认业务验收', 'verify');
    }
    const hostPage = current;
    for (const request of task.requests) {
      panel.append(button(request.kind === 'permission' ? '核对权限请求' : '填写用户输入', async () => {
        const refreshed = await read('task', { id: taskId });
        if (lease !== lifetime || page !== hostPage || document.hidden) return;
        const current = refreshed.requests.find(row => row.id === request.id && row.fingerprint === request.fingerprint);
        if (!current) throw new Error('请求已失效');
        const binding = { task: taskId, request: current.id, fingerprint: current.fingerprint };
        if (current.kind === 'permission') {
          const fields = form('权限请求', []);
          fields.append(json(current.context));
          if (current.context.canApprove) fields.append(button('允许本次', async () => {
            dialog.close();
            await command(id, { ...binding, action: 'decide', approve: true });
          }));
          fields.append(button('拒绝本次', async () => {
            dialog.close();
            await command(id, { ...binding, action: 'decide', approve: false });
          }));
        } else {
          const fields = form('提交结构化输入', [], () => {
            const answers = Object.fromEntries(entries.map(([key, inputs, custom]) =>
              [key, [...inputs.filter(input => input.checked).map(input => input.value), ...(custom?.value ? [custom.value] : [])]]));
            return command(id, { ...binding, action: 'answer', answers });
          });
          const entries = current.context.questions.map(question => {
            const field = element('fieldset');
            field.append(element('legend', question.text));
            const inputs = question.options.map(option => {
              const label = element('label');
              const input = element('input');
              input.type = question.multiple ? 'checkbox' : 'radio';
              input.name = question.id;
              input.value = option;
              label.append(input, document.createTextNode(option));
              field.append(label);
              return input;
            });
            const custom = question.custom ? element('input') : null;
            if (custom) {
              custom.placeholder = '自定义选项';
              field.append(custom);
            }
            fields.append(field);
            return [question.id, inputs, custom];
          });
        }
        const ticket = dialog.formTicket;
        approval = async () => {
          const fresh = await read('task', { id:taskId });
          if (lease !== lifetime || page !== hostPage || ticket !== dialog.formTicket || !dialog.open) return;
          if (!fresh.requests.some(row => row.id === current.id && row.fingerprint === current.fingerprint)) {
            approval = null;
            dialog.close();
          }
        };
      }));
    }
    const taskFacts = panel.querySelector('p');
    const messages = element('section');
    panel.append(messages);
    let renderedMessages;
    const updateMessages = rows => {
      const next = JSON.stringify(rows);
      if (next === renderedMessages) return;
      messages.replaceChildren(...rows.flatMap(message =>
        [element('h4', message.role), element('pre', message.text)]));
      renderedMessages = next;
    };
    updateMessages(task.messages);
    show(panel);
    privileged = { clear:() => result.replaceChildren(), check:async () => {
      if (snapshots.get(id)?.cached !== false) throw new Error('任务授权待核对');
      const fresh = await read('task', { id:taskId });
      if (lease !== lifetime || page !== current || document.hidden) return;
      taskFacts.textContent = [fresh.state, fresh.reason ?? fresh.project].filter(Boolean).join(' · ');
      updateMessages(fresh.messages);
      if (!approval && !dialog.open && (fresh.state !== task.state ||
        JSON.stringify(fresh.requests) !== JSON.stringify(task.requests))) await openTask(taskId);
    } };
  }
}

byId('hub-reload').before(button('恢复原操作', showRecovery),
  button('整理 Hub 操作日志', async () => {
    const result = await call({ mode:'compactJournal' });
    feedback.textContent = '操作日志 · ' + result.capacity.operations + ' / ' + result.capacity.limit +
      ' · 待核对 ' + result.capacity.unknown;
  }));
byId('hub-reload').onclick = () => run(updateStatus);
byId('hub-enabled').onclick = () => run(async () => {
  await call({ mode: 'configure', enabled: !state.enabled });
  await updateStatus();
});
byId('hub-pair').onclick = () => form('添加观察连接', [
  { label: '显示名称', name: 'label' },
  { label: 'Bridge 短期配对 JSON', name: 'pairing', text: true },
  { label: 'Bridge TLS 公共证书（PEM）', name: 'cert', text: true },
], async data => {
  const pairing = JSON.parse(data.pairing);
  await call({ mode: 'add', host: pairing.hostId, pin: pairing.sha256, code: pairing.code,
    url: pairing.url, label: data.label, cert: data.cert });
  await updateStatus();
});

async function showIpc() {
  invalidate();
  refreshView = null;
  selected = null;
  const current = ++page;
  const [admin, events] = await Promise.all([call({ mode: 'ipcApprovals' }), call({ mode: 'operations' })]);
  if (page !== current) return;
  const enabled = admin.permissions.includes('ai-control');
  content.replaceChildren(element('h2', 'CLI / MCP'),
    button(enabled ? '撤回提交权限' : '允许申请任务控制', async () => {
      const permissions = admin.permissions.filter(value => value !== 'ai-control');
      if (!enabled) permissions.push('ai-control');
      await call({ mode: 'ipcManage', action: 'permissions', permissions });
      await showIpc();
    }), element('h3', '待批准的 AI 操作'));
  for (const approval of admin.approvals.filter(row => row.operation.startsWith('ai.') && !row.consumed && !row.approvedBy)) {
    content.append(button(approval.operation, () => {
      form('批准具体 CLI/MCP 操作', [], async () => {
        await call({ mode: 'ipcManage', action: 'approve', id: approval.id });
        await showIpc();
      }).append(element('pre', JSON.stringify(approval.summary, null, 2)));
    }));
  }
  content.append(element('h3', 'fnOS 业务操作记录'));
  for (const row of events.items) content.append(element('p', `${row.operation} · ${row.state} · ${row.id}`));
}
byId('hub-ipc').onclick = () => run(showIpc);

async function showWorkflows(archived = false, before = undefined, current = undefined) {
  if (current === undefined) {
    invalidate();
    selected = null;
    current = ++page;
    refreshView = archived ? null : () => showWorkflows(false, undefined, current);
  }
  const data = await call({ mode:'workflowList', archived, before });
  if (page !== current) return;
  content.replaceChildren(element('h2', '跨主机工作流'), button('新建工作流', newWorkflow),
    button(archived ? '活动工作流' : '归档历史', () => showWorkflows(!archived)),
    element('p', '工作流容量 ' + data.capacity.active + ' / ' + data.capacity.limit));
  if (data.next) content.append(button('下一页', () => showWorkflows(true, data.next)));
  for (const flow of data.items) {
    const card = element('section');
    card.className = 'panel';
    card.append(element('h3', flow.title), element('p', flow.state));
    const change = async (action, extra) => {
      await call({ mode:'workflowModify', workflow:flow.id, action, ...extra });
      await showWorkflows();
    };
    if (!archived && ['complete','cancelled'].includes(flow.state) &&
      !flow.steps.some(step => ['sending','submitted','unknown'].includes(step.state)))
      card.append(button('归档', () => change('archive')));
    if (!archived && flow.state === 'cancelled' && flow.steps.some(step => step.state === 'unknown') &&
      !flow.steps.some(step => ['sending','submitted'].includes(step.state)))
      card.append(button('保留证据并归档待核对工作流', () =>
        form('归档后通过步骤回执人工核对', [], () => change('park'))));
    if (flow.state === 'running') card.append(button('暂停', () => change('pause')));
    if (flow.state === 'paused') card.append(button('继续', () => change('resume')));
    if (['running','paused'].includes(flow.state)) card.append(button('取消后续派送', () =>
      form('取消后续派送，已派送的任务由各 Bridge 管理。', [], () => change('cancel'))));
    for (const [index, step] of flow.steps.entries()) {
      const host = state.hosts.find(row => row.id === step.host);
      card.append(element('h4', `${step.title} · ${host?.label ?? step.host}`),
        element('p', [step.state, step.reason, step.taskId, step.operationId].filter(Boolean).join(' · ')));
      if (archived && step.operationId) card.append(button('核对步骤回执', async () => {
        const evidence = await call({ mode:'read', host:step.host, view:'receipt', id:step.operationId });
        form('步骤原回执', []).append(element('pre', JSON.stringify(evidence, null, 2)));
      }));
      if (['sending','unknown'].includes(step.state) && !archived)
        card.append(button('核对原操作', () => change('check', { index })));
      if (step.state === 'review') card.append(button('验收并交接摘要', () => form('确认前序结果', [
        { label:'确认过的结果摘要、输入版本证据或交接说明', name:'summary', text:true },
      ], data => change('accept', { index, ...data }))));
      if (['failed','cancelled'].includes(step.state) && flow.state !== 'cancelled')
        card.append(button('重试此步骤', () => form('创建一次新的执行尝试', [
          { label:'本次任务指令', name:'prompt', text:true },
        ], data => change('retry', { index, ...data }))));
    }
    content.append(card);
  }
}

async function newWorkflow() {
  const fields = [];
  const current = page;
  for (const host of state.hosts.filter(row => row.controlPaired && row.enabled)) {
    const data = await call({ mode:'read', host:host.id, view:'control' });
    for (const project of data.projects.filter(row => row.scopes.includes('task_control'))) {
      for (const workspace of project.workspaces)
        for (const provider of project.providers) fields.push({ host, workspace, provider });
    }
  }
  if (current !== page) return;
  if (!fields.length) throw new Error('须先配对并授权参加工作流的项目。');
  let steps = [];
  let title;
  const stage = () => {
    const labels = fields.map(({ host, workspace, provider }, i) => `${i + 1} · ${host.label} / ${workspace} / ${provider}`);
    const stageFields = form('添加工作流步骤', [
      { label:'步骤标题', name:'title' }, { label:'目标', name:'target', options:labels },
      { label:'步骤指令', name:'prompt', text:true },
      { label:'依赖', name:'after', options:['可独立派送', ...steps.map((row, i) => `${i + 1} · ${row.title}`)] },
      { label:'通过条件', name:'review', options:['执行成功后等待验收与交接', '执行成功'] },
    ], data => {
      const target = fields[labels.indexOf(data.target)];
      const parent = Number(data.after.split(' ')[0]) - 1;
      steps = [...steps, { title:data.title, prompt:data.prompt, host:target.host.id, workspace:target.workspace,
        provider:target.provider, after:Number.isInteger(parent) ? [parent] : [],
        acceptance:data.review !== '执行成功' }];
      if (steps.length < 8) stage();
      else return confirmWorkflow();
    });
    if (steps.length >= 2) stageFields.append(button('提交已有步骤 · ' + steps.length, () => {
      confirmWorkflow();
    }));
  };
  const confirmWorkflow = () => form('确认创建工作流', [], submit)
    .append(element('p', title + ' · ' + steps.length + ' 个步骤'));
  const submit = async () => {
    const bindings = Object.fromEntries(steps.map(({ host }) =>
      [host, fields.find(row => row.host.id === host)?.host.controlBinding]));
    const { id:operationId } = await remember('workflow', null, { title, steps }, bindings);
    await call({ mode:'workflowCreate', operationId, title, steps, bindings });
    confirmOperation(operationId);
    await showWorkflows();
  };
  form('新建跨主机工作流', [{ label:'工作流名称', name:'title' }], data => { title = data.title; stage(); });
}
byId('hub-workflows').onclick = () => run(showWorkflows);

void run(async () => {
  if (location.protocol !== 'https:') throw new Error('请通过 HTTPS 打开 fnOS 管理界面。');
  const query = new URLSearchParams({ origin: location.origin, date: new Date().toISOString().slice(0, 10), zone: 'UTC' });
  const response = await fetch('./api/schedule?' + query, { cache: 'no-store' });
  if (!response.ok) throw new Error('无法核验管理员会话');
  ({ csrf } = await response.json());
  await updateStatus();
  watchVisibility();
  const todo = todoFromUrl();
  if (todo && state.enabled) await showTodo(todo);
});
