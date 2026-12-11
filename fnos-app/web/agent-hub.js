const byId = id => document.getElementById(id);
const content = byId('hub-content');
const dialog = byId('hub-dialog');
const feedback = byId('hub-feedback');
let csrf, state, selected, page = 0;
const snapshots = new Map();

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
    content.replaceChildren();
    if (dialog.open) dialog.close();
  }
  if (!response.ok) throw new Error(result.error || result.detail || 'Bridge 返回 ' + response.status);
  return result;
}

function form(title, fields, submit) {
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
    dialog.close();
    void run(() => submit(data));
  };
  if (!dialog.open) dialog.showModal();
  return host;
}

dialog.onclose = () => {
  if (dialog.open) return;
  byId('hub-fields').replaceChildren();
  byId('hub-form').onsubmit = null;
};
byId('hub-close').onclick = () => dialog.close();
addEventListener('pagehide', () => {
  page++;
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
  if (state.enabled) {
    const aggregate = await call({ mode:'aggregate' });
    snapshots.clear();
    for (const host of aggregate.hosts) {
      if (host.snapshot) snapshots.set(host.id, { ...host.snapshot, cached:!host.current, time:host.time });
    }
    await Promise.all(state.hosts.map(async host => {
      if (!host.enabled) return;
      try { snapshots.set(host.id, await call({ mode: 'read', host: host.id, view: 'snapshot' })); }
      catch { /* Retain the last observed projection with its cache marker. */ }
    }));
  }
  for (const host of state.hosts) {
    const summary = snapshots.get(host.id);
    const label = state.enabled && host.enabled
      ? summary ? summary.cached ? `上次同步 ${new Date(summary.time).toLocaleString()}` :
        `活动 ${summary.tasks.filter(task => task.observation === 'ACTIVE').length}` : '暂未连接'
      : '停用';
    const card = element('div');
    card.className = 'panel';
    card.append(button(host.label, () => showHost(host.id)), element('p', label));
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
  const operationId = uuid7();
  const fields = { mode: 'command', host, command: { ...payload, operationId } };
  const runCommand = async () => {
    feedback.textContent = '正在核对操作 · ' + operationId;
    try {
      const result = await call(fields);
      feedback.textContent = `${result.state} · ${operationId}${result.reason ? ' · ' + result.reason : ''}`;
    } catch (error) {
      feedback.textContent = `${error.message} · 操作 ${operationId}。请查询原回执。`;
    }
  };
  await runCommand();
}

async function showHost(id) {
  const host = state.hosts.find(host => host.id === id);
  if (!host) return;
  selected = id;
  const current = ++page;
  const read = (view, extra) => call({ mode: 'read', host: id, view, ...extra });
  const manage = async (mode, data) => { await call({ mode, host: id, ...data }); await updateStatus(); };
  const heading = element('h2', host.label);
  const actions = element('nav');
  const result = element('section');
  content.replaceChildren(heading, element('p', `${host.id} · ${host.url}`), actions, result);
  const show = node => { if (page === current) result.replaceChildren(node); };
  const json = value => element('pre', JSON.stringify(value, null, 2));
  actions.append(
    button(host.enabled ? '停用连接' : '启用连接', () => manage('enable', { enabled: !host.enabled })),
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
    button('实时任务', async () => show(taskList((await read('snapshot')).tasks, false))),
    button('历史任务', async () => history()),
    button('今日统计', async () => show(json((await read('statistics', { zone: Intl.DateTimeFormat().resolvedOptions().timeZone })).total))),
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
  const initial = taskList(snapshots.get(id)?.tasks ?? [], false);
  if (snapshots.get(id)?.cached) initial.prepend(element('p', '以下为上次同步的任务状态。'));
  show(initial);
  if (!host.controlPaired) return;
  const readReceipt = () => form('核对原回执', [{ label: '操作 UUIDv7', name: 'id' }],
    async data => show(json(await read('receipt', data))));
  actions.append(
    button('托管队列', async () => show(taskList((await read('queue')).items, true))),
    button('项目与工作区', async () => showProjects()),
    button('操作回执', async () => {
      const panel = element('div');
      const [remote, local] = await Promise.all([read('receipts'), read('journal')]);
      panel.append(button('按操作 ID 核对', readReceipt), element('h3', 'Bridge 回执'), json(remote.items),
        element('h3', 'Hub 已记下的操作意图'));
      for (const entry of local.items) panel.append(button(`${entry.action ?? '原操作'} · ${entry.operationId}`,
        async () => show(json(await read('receipt', { id:entry.operationId })))));
      show(panel);
    }),
    button('审计', async () => show(json(await read('audit')))),
  );
  async function showProjects() {
    const { projects } = await read('control');
    const panel = element('div');
    for (const project of projects) {
      panel.append(element('h3', project.id), element('p', project.scopes.join(' · ')));
      if (project.scopes.includes('task_control') && project.workspaces.length && project.providers.length)
        panel.append(button('新建任务', () => create(project)));
      if (project.diff) for (const id of project.workspaces) {
        panel.append(button('工作区 · ' + id, async () => show(json(await read('workspace', { id, diff: true })))));
      }
    }
    show(panel);
  }
  function create(project, task) {
    form(task ? '继续会话' : '新建托管任务', [
      { label: 'Provider', name: 'provider', options: project.providers, value: task?.provider },
      { label: '工作区', name: 'workspace', options: project.workspaces, value: task?.workspace },
      { label: '标题', name: 'title', value: task?.title },
      { label: '指令', name: 'prompt', text: true },
    ], data => command(id, { action: 'create', ...data, ...(task && { session: task.session }) }));
  }
  async function openTask(taskId) {
    const task = await read('task', { id: taskId });
    const control = await read('control');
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
        panel.append(button('继续会话', () => create(project, task)));
      if (task.state === 'succeeded' && !task.verified) offer('确认业务验收', 'verify');
    }
    for (const request of task.requests) {
      panel.append(button(request.kind === 'permission' ? '核对权限请求' : '填写用户输入', async () => {
        const refreshed = await read('task', { id: taskId });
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
      }));
    }
    for (const message of task.messages) panel.append(element('h4', message.role), element('pre', message.text));
    show(panel);
  }
}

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

async function showWorkflows() {
  selected = null;
  const current = ++page;
  const data = await call({ mode:'workflowList' });
  if (page !== current) return;
  content.replaceChildren(element('h2', '跨主机工作流'), button('新建工作流', newWorkflow));
  for (const flow of data.items) {
    const card = element('section');
    card.className = 'panel';
    card.append(element('h3', flow.title), element('p', flow.state));
    const change = async (action, extra) => {
      await call({ mode:'workflowModify', workflow:flow.id, action, ...extra });
      await showWorkflows();
    };
    if (flow.state === 'running') card.append(button('暂停', () => change('pause')));
    if (flow.state === 'paused') card.append(button('继续', () => change('resume')));
    if (['running','paused'].includes(flow.state)) card.append(button('取消后续派送', () =>
      form('取消后续派送，已派送的任务由各 Bridge 管理。', [], () => change('cancel'))));
    for (const [index, step] of flow.steps.entries()) {
      const host = state.hosts.find(row => row.id === step.host);
      card.append(element('h4', `${step.title} · ${host?.label ?? step.host}`),
        element('p', [step.state, step.taskId, step.operationId].filter(Boolean).join(' · ')));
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
      else return submit();
    });
    if (steps.length >= 2) stageFields.append(button('提交已有步骤 · ' + steps.length, () => {
      dialog.close();
      return submit();
    }));
  };
  const submit = async () => {
    await call({ mode:'workflowCreate', title, steps });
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
});
