import { isNewReceipt, receiptEvidence, receiptLabel } from './agent-receipts.js';

const byId = id => document.getElementById(id);
const content = byId('hub-content');
const dialog = byId('hub-dialog');
const feedback = byId('hub-feedback');
let csrf, state, selected, page = 0;
const snapshots = new Map();
let refreshView, privileged, approval, timer, refreshing = false, lifetime = 0;
let observationTicket = 0, observationDetail;
const observationStates = new Map();
const pendingForm = new Map();
const indexKey = 'dormpanel.agent.operations.v1';
const operationIndex = () => JSON.parse(localStorage.getItem(indexKey) ?? '[]').map(row => ({
  ...row, ...(row.kind === 'command' && row.confirmed && !row.receiptOutcome && { confirmed:false }),
}));

function authority(hosts) {
  return Object.freeze({ principal:state.principal, page, bindings:Object.freeze(
    Object.fromEntries(hosts.map(host => [host.id, host.controlBinding]))) });
}

function currentAuthority(scope) {
  return scope?.page === page && scope.principal === state.principal && !document.hidden && state.enabled &&
    Object.entries(scope.bindings).every(([id, binding]) => binding &&
      state.hosts.some(host => host.id === id && host.enabled && host.controlBinding === binding));
}

function requireAuthority(scope, ticket = dialog.formTicket) {
  if (!currentAuthority(scope) || ticket !== dialog.formTicket || !dialog.open)
    throw new Error('原确认授权已失效。请保留需要的输入，重新打开目标并确认。');
}

function editIndex(change) {
  if (!navigator.locks) throw new Error('当前浏览器无法安全协调多个页面的操作记录');
  return navigator.locks.request(indexKey, () => {
    const rows = operationIndex();
    const result = change(rows);
    localStorage.setItem(indexKey, JSON.stringify(rows));
    return result;
  });
}

function updateOperation(id, change, principal = state.principal) {
  return editIndex(rows => {
    const row = rows.find(row => row.id === id && row.principal === principal);
    if (row) change(row);
  });
}

async function remember(kind, host, payload, scope, todo = null) {
  const ticket = dialog.formTicket;
  requireAuthority(scope, ticket);
  const principal = scope.principal;
  const binding = host ? scope.bindings[host] : JSON.stringify(scope.bindings);
  const bytes = new TextEncoder().encode(JSON.stringify(payload));
  const hash = Array.from(new Uint8Array(await crypto.subtle.digest('SHA-256', bytes)),
    n => n.toString(16).padStart(2, '0')).join('');
  const matches = row => row.kind === kind && row.host === host && row.hash === hash && row.principal === principal;
  const detached = operationIndex().filter(row => matches(row) && row.detached && !row.confirmed);
  const confirmedNew = detached.length > 0 && window.confirm('相同参数的原操作可能已经执行。是否明确提交为一次新的独立操作？');
  return editIndex(rows => {
    requireAuthority(scope, ticket);
    const previousForm = pendingForm.get(ticket);
    if (previousForm && (previousForm.hash !== hash || previousForm.kind !== kind ||
      previousForm.binding !== binding || previousForm.host !== host))
      throw new Error('当前表单已有待核对操作。请恢复原参数，或先核对回执。');
    const existing = previousForm ? rows.find(row => row.principal === principal && row.id === previousForm.id) :
      rows.find(row => matches(row) && !row.detached && (!row.confirmed || todo && row.todo));
    if (previousForm && (!existing || existing.detached))
      throw new Error('当前表单的原操作已结束本机恢复，请重新打开目标并确认');
    if (existing) {
      if (existing.stopped) throw new Error('相同参数的原操作已停止本机重试，请先核对或解除重试关联');
      if (JSON.stringify(existing.todo ?? null) !== JSON.stringify(todo))
        throw new Error('待核对操作使用了不同的 Todo 意图，请从恢复原操作入口核对');
      if (existing.binding !== binding) throw new Error('原操作授权已变化，只能按原操作身份核对');
      pendingForm.set(ticket, existing);
      return existing;
    }
    if (rows.some(row => matches(row) && !row.confirmed && row.detached &&
      (!confirmedNew || !detached.some(prior => prior.id === row.id))))
      throw new Error('请重新确认是否发起新的独立操作');
    if (rows.filter(row => !row.stopped && (!row.confirmed || row.todo)).length >= 128)
      throw new Error('请先核对浏览器中的原操作');
    const completed = rows.filter(row => row.confirmed && !row.todo).slice(0, -32);
    for (const row of completed) rows.splice(rows.indexOf(row), 1);
    const entry = { id:uuid7(), kind, host, hash, principal, binding, ...(todo && { todo }) };
    rows.push(entry);
    pendingForm.set(ticket, entry);
    return entry;
  });
}

function confirmOperation(id) {
  return updateOperation(id, row => { row.confirmed = true; });
}

function saveReceipt(id, receipt, principal = state.principal) {
  if (receipt.operationId !== id) return;
  const evidence = receiptEvidence(receipt.action, receipt);
  if (!evidence) return;
  return updateOperation(id, row => {
    row.action ??= receipt.action;
    if (row.action !== receipt.action || !isNewReceipt(row, evidence)) return;
    row.receiptState = evidence.state;
    row.receiptOutcome = evidence.outcome;
    row.receiptReason = evidence.reason;
    row.receiptUpdated = evidence.updated;
    row.confirmed = evidence.settled && evidence.state !== 'notAccepted';
  }, principal);
}

function invalidate() {
  lifetime++;
  privileged?.clear();
  privileged = null;
  if (approval && dialog.open) dialog.close();
  approval = null;
}

const observationLabel = status => ({
  authorization_revoked:'观察授权已失效，请重新配对', tls_error:'无法核验观察 TLS 身份',
  protocol_error:'观察协议无法同步', offline:'主机离线', connecting:'等待主机同步', disabled:'停用',
})[status] ?? '等待主机同步';

async function observe() {
  const ticket = ++observationTicket;
  const generation = page;
  const aggregate = await call({ mode:'aggregate' });
  if (ticket !== observationTicket || page !== generation) return;
  snapshots.clear();
  observationStates.clear();
  for (const host of aggregate.hosts) {
    observationStates.set(host.id, host.status);
    if (host.snapshot) snapshots.set(host.id, { ...host.snapshot, cached:!host.current, time:host.time });
    if (host.status === 'authorization_revoked' && observationDetail?.host === host.id) {
      observationDetail.clear();
      observationDetail = null;
    }
    const indicator = [...byId('hub-hosts').querySelectorAll('[data-source]')].find(node => node.dataset.source === host.id);
    if (indicator) indicator.textContent = !host.snapshot ? observationLabel(host.status) :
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
    for (const host of status.hosts) if (host.observationState === 'authorization_revoked') {
      if (observationStates.get(host.id) !== host.observationState) ++observationTicket;
      snapshots.delete(host.id);
      observationStates.set(host.id, host.observationState);
      if (observationDetail?.host === host.id) {
        observationDetail.clear();
        observationDetail = null;
      }
    }
    if (generation !== page || document.hidden) return;
    const previous = state.hosts.find(host => host.id === selected);
    const next = status.hosts.find(host => host.id === selected);
    if (status.principal !== state.principal || status.enabled !== state.enabled || previous?.enabled !== next?.enabled ||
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
  if (result.detail === 'observation_authorization_revoked') {
    ++observationTicket;
    snapshots.delete(input.host);
    observationStates.set(input.host, 'authorization_revoked');
    if (observationDetail?.host === input.host) {
      observationDetail.clear();
      observationDetail = null;
    }
  } else if ([401,403].includes(response.status) && !(input.view === 'receipt' && result.detail)) {
    ++page;
    invalidate();
    content.replaceChildren();
    if (dialog.open) dialog.close();
  }
  if (!response.ok) {
    const detail = result.error || result.detail || 'Bridge 返回 ' + response.status;
    const suffix = result.admission === 'notAccepted' ? ' · 本次派送未接收，请核对原操作' : '';
    throw Object.assign(new Error(detail + suffix), { detail:result.detail, status:response.status,
      notAccepted:result.admission === 'notAccepted' ? result.operationId : null });
  }
  return result;
}

function form(title, fields, submit, scope) {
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
  byId('hub-submit').textContent = '确认';
  byId('hub-submit').hidden = !submit;
  byId('hub-form').onsubmit = event => {
    event.preventDefault();
    const data = Object.fromEntries(controls.map(control => [control.name, control.value]));
    void run(async () => {
      if (scope) requireAuthority(scope, ticket);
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
        `活动 ${summary.tasks.filter(task => task.observation === 'ACTIVE').length}` : observationLabel(host.observationState)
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

async function command(host, payload, scope, todo = null) {
  const ticket = dialog.formTicket;
  const { id:operationId, binding } = await remember('command', host, payload, scope, todo);
  requireAuthority(scope, ticket);
  try {
    const receipt = await call({ mode:'command', host, binding, command:{ ...payload, operationId } });
    await saveReceipt(operationId, receipt, scope.principal);
    feedback.textContent = [receiptLabel(receiptEvidence(receipt.action, receipt)), operationId, receipt.reason].filter(Boolean).join(' · ');
    return { ...receipt, operationId };
  } catch (error) {
    if (error.notAccepted === operationId && error.status !== 410)
      await saveReceipt(operationId, { operationId, action:payload.action, state:'notAccepted' }, scope.principal);
    throw new Error((recoveryError(error.detail) ?? error.message) + ' · ' + operationId + '。请核对原操作。');
  }
}

const recoveryError = detail => ({
  operation_window_closed:'Bridge 接收窗口已关闭，原操作效果未知',
  hub_window_closed:'Hub 接收窗口已关闭，原操作效果未知',
  hub_receipt_history_unavailable:'完整回执已回收，原操作效果未知',
})[detail];

async function showRecovery() {
  invalidate();
  refreshView = null;
  selected = null;
  const generation = ++page;
  content.replaceChildren(element('h2', '核对浏览器中的原操作'));
  for (const row of operationIndex().filter(row => row.principal === state.principal).reverse()) {
    content.append(button((row.kind === 'workflow' ? '工作流 · ' : '控制 · ') + row.id, async () => {
      let evidence;
      let issue;
      try {
        evidence = await call(row.kind === 'workflow' ? { mode:'workflowCreation', operationId:row.id } :
          { mode:'read', host:row.host, view:'receipt', id:row.id, binding:row.binding });
        if (evidence.found) await updateOperation(row.id, item => { item.confirmed = true; }, row.principal);
        else if (evidence.historyUnavailable) issue = '完整工作流历史已回收';
        else await saveReceipt(row.id, evidence, row.principal);
      } catch (error) {
        issue = recoveryError(error.detail) ?? error.message;
      }
      if (generation !== page || row.principal !== state.principal) return;
      const entry = operationIndex().find(item => item.principal === row.principal && item.id === row.id) ?? row;
      const fields = form('原操作核对', []);
      const authorized = row.kind === 'command' ? state.hosts.some(host => host.id === row.host && host.controlBinding === row.binding) :
        Object.entries(JSON.parse(row.binding)).every(([id, binding]) => state.hosts.some(host => host.id === id && host.controlBinding === binding));
      fields.append(element('p', row.id), element('p', authorized ? '原授权仍匹配' : '原授权已失效'),
        element('p', issue ?? (evidence?.found ? '工作流已找到' : receiptLabel(receiptEvidence(evidence?.action, evidence)))));
      if (evidence) fields.append(element('pre', JSON.stringify(evidence, null, 2)));
      if (!entry.confirmed && !entry.stopped) fields.append(button('停止本机重试', async () => {
        await updateOperation(row.id, item => { item.stopped = true; }, row.principal);
        dialog.close();
        await showRecovery();
      }));
      if (entry.stopped && !entry.detached && !entry.confirmed) fields.append(button('解除本地重试关联', () =>
        form('解除本地重试关联', [], async () => {
          await updateOperation(row.id, item => { if (item.stopped) item.detached = true; }, row.principal);
          await showRecovery();
        }).append(element('p', '保留原身份和指纹。远端仍可能已有结果，再次提交相同参数需要另行确认。'))));
      if (entry.todo) {
        if (evidence?.target && evidence.action === 'create' && ['received','accepted'].includes(evidence.state))
          fields.append(button('恢复原 Todo 关联', () => confirmTodoIntent(entry, evidence.target)));
        fields.append(button('放弃 Todo 关联恢复', async () => {
          await clearTodoIntent(row.id);
          dialog.close();
          await showRecovery();
        }));
      }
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

function clearTodoIntent(id) {
  return updateOperation(id, row => { delete row.todo; });
}

async function confirmTodoIntent(row, target) {
  const host = state.hosts.find(host => host.id === row.host);
  if (!host || state.principal !== row.principal || host.controlBinding !== row.binding)
    throw new Error('原授权已变更，保留 Agent 任务及关联意图');
  const scope = authority([host]);
  form('恢复原 Todo 关联', [], async () => {
    const ticket = dialog.formTicket;
    const evidence = await call({ mode:'read', host:row.host, view:'receipt', id:row.id, binding:row.binding });
    if (evidence.target !== target || evidence.action !== 'create' ||
      !['received','accepted'].includes(evidence.state)) throw new Error('未能核验原创建回执');
    const query = new URLSearchParams({ view:'todo.task', workspaceId:row.todo.workspaceId, id:row.todo.link.task });
    const response = await fetch('./api/productivity?' + query, { cache:'no-store' });
    if (!response.ok) throw new Error('原 Todo 不可读取，Agent 任务仍保留');
    const version = await response.json();
    const todo = { link:row.todo.link, context:{ workspaceId:version.workspaceId, version:version.version,
      catalogVersion:version.catalogVersion } };
    requireAuthority(scope, ticket);
    await associateTodo(todo, row.host, target, scope, false, 0);
    await clearTodoIntent(row.id);
  }, scope).append(element('p', 'Todo ' + row.todo.link.task + ' · Agent 任务 ' + target));
}

async function associateTodo(todo, host, id, scope, remove = false, expected = undefined) {
  const ticket = dialog.formTicket;
  requireAuthority(scope, ticket);
  const binding = scope.bindings[host];
  const prior = await call({ mode:'sharedTodo', host, id, binding });
  const same = prior.link && ['dataset','owner','task','occurrence'].every(key => prior.link[key] === todo.link[key]);
  if (prior.link && !same || !prior.link && remove) throw new Error('任务已有不同的关联，或关联已经解除');
  if (!remove && same) {
    await call({ mode:'todoTasks', context:todo.context, link:todo.link });
    return;
  }
  if (expected !== undefined && expected !== prior.revision) throw new Error('页面中的关联修订已变化');
  requireAuthority(scope, ticket);
  const saved = await call({ mode:'saveSharedTodo', host, id, binding, revision:prior.revision,
    link:remove ? null : todo.link, context:todo.context });
  if (saved.conflict) throw new Error('已有其他客户端更新，请重新读取当前关联');
  feedback.textContent = remove ? '已解除共享关联' : '已确认共享关联';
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
      button('解除共享关联', () => {
        const scope = authority([host]);
        return form('解除共享关联', [], async () => {
          await associateTodo(current, row.host, row.id, scope, true, row.revision);
          await showTodo(current);
        }, scope);
      }));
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
  const scope = authority([host]);
  const scopedForm = (title, fields, submit) => {
    if (!currentAuthority(scope)) throw new Error('原授权已失效，请重新打开目标');
    return form(title, fields, submit, scope);
  };
  const submitCommand = (payload, todo = null) => command(id, payload, scope, todo);
  const read = (view, extra) => call({ mode: 'read', host: id, view, ...(view === 'snapshot' || view === 'history' || view === 'statistics' ? {} : { binding:scope.bindings[id] }), ...extra });
  const manage = async (mode, data) => { await call({ mode, host: id, ...data }); await updateStatus(); };
  const heading = element('h2', host.label);
  const actions = element('nav');
  const result = element('section');
  content.replaceChildren(heading, element('p', `${host.id} · ${host.url}`), actions, result);
  let view = 0;
  const show = node => { if (page === current && !document.hidden) result.replaceChildren(node); };
  const selectView = draw => {
    observationDetail = null;
    invalidate();
    const version = ++view;
    refreshView = draw && (() => draw(node => { if (view === version) show(node); }));
    return refreshView?.();
  };
  const live = paint => {
    observationDetail = { host:id, clear:() => paint(element('p', observationLabel('authorization_revoked'))) };
    const snapshot = snapshots.get(id);
    const list = taskList(snapshot?.tasks ?? [], false);
    list.prepend(element('p', snapshot?.cached ? '离线缓存 · ' + new Date(snapshot.time).toLocaleString() :
      snapshot ? '同步于 ' + new Date(snapshot.time).toLocaleTimeString() : observationLabel(observationStates.get(id))));
    paint(list);
  };
  const json = value => element('pre', JSON.stringify(value, null, 2));
  actions.append(
    button(host.enabled ? '停用连接' : '启用连接', () => manage('enable', { enabled: !host.enabled })),
    button('更新地址或证书', () => form('核对同一 Bridge 的新连接', [
      { label:'显示名称', name:'label', value:host.label }, { label:'HTTPS 地址', name:'url', value:host.url },
      { label:'SHA-256 指纹', name:'pin', value:host.pin }, { label:'公开证书（PEM）', name:'cert', text:true },
    ], data => manage('updateHost', data))),
    button('重新配对观察身份', () => form('重新配对观察身份', [
      { label:'Bridge 新签发的仅观察配对码', name:'code', secret:true },
    ], data => manage('rebindObservation', data))),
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
    button('今日统计', async () => {
      selectView(null);
      const detail = { host:id, clear:() => result.replaceChildren(element('p', observationLabel('authorization_revoked'))) };
      observationDetail = detail;
      const data = await read('statistics', { zone:Intl.DateTimeFormat().resolvedOptions().timeZone });
      if (observationDetail === detail && observationStates.get(id) !== 'authorization_revoked') show(json(data.total));
    }),
  );
  async function history(before) {
    const detail = { host:id, clear:() => result.replaceChildren(element('p', observationLabel('authorization_revoked'))) };
    observationDetail = detail;
    const data = await read('history', before ? { before } : {});
    if (observationDetail !== detail || observationStates.get(id) === 'authorization_revoked') return;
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
          scopedForm('新建受管 Worktree', [
            { label:'已授权 Git 引用', name:'base', options:[...new Set([project.base, ...facts.branches].filter(Boolean))] },
          ], data => submitCommand({ action:'worktreeCreate', project:project.id, base:data.base, confirm:true }));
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
            details.append(button('检查并移除受管 Worktree', () => scopedForm('由 Bridge 核对占用和本地修改', [],
              () => submitCommand({ action:'worktreeRemove', workspace, confirm:true }))));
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
      panel.append(button('关联已有任务 · ' + (task.title ?? task.id), () => scopedForm('发布共享关联', [],
        () => associateTodo(todo, id, task.id, scope))));
    }
    show(panel);
  }
  function create(project, control, task, todo) {
    const fields = scopedForm(task ? '继续会话' : '新建托管任务', [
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
      const intent = todo && { link:todo.link, workspaceId:todo.context.workspaceId };
      const receipt = await submitCommand({ ...data, action:'create', priority:Number(data.priority),
        startMode:data.startMode === '加入队列' ? 'queue' : 'immediate',
        dependencyMode:data.dependencyMode === '前序执行成功' ? 'success' : 'verified',
        model:data.model === '主机默认' ? undefined : data.model,
        effort:data.effort === '主机默认' ? undefined : data.effort, dependencies, session:task?.session }, intent);
      if (todo && receipt.target && ['accepted','received'].includes(receipt.state)) {
        const row = operationIndex().find(row => row.id === receipt.operationId);
        if (row && page === scope.page && dialog.open) await confirmTodoIntent(row, receipt.target);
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
      const { link, revision } = await call({ mode:'sharedTodo', host:id, id:taskId, binding:scope.bindings[id] });
      if (lease !== lifetime || document.hidden) return;
      const facts = scopedForm('协作 Todo · 修订 ' + revision, [], link ? () =>
        associateTodo({ link }, id, taskId, scope, true, revision) : undefined);
      facts.append(link ? json(link) : element('p', '当前没有共享关系。'));
      if (link) byId('hub-submit').textContent = '解除共享关联';
    }));
    const offer = (label, action) => panel.append(button(label, () =>
      scopedForm(label, [], () => submitCommand({ action, task: taskId }))));
    if (project?.scopes.includes('task_control')) {
      if (['queued', 'resource', 'dependency'].includes(task.state)) {
        offer('取消排队', 'cancel');
        panel.append(button('调整优先级', () => scopedForm('调整优先级', [
          { label:'优先级', name:'priority', options:['-5','-4','-3','-2','-1','0','1','2','3','4','5'], value:String(task.priority) },
        ], data => submitCommand({ action:'priority', task:taskId, priority:Number(data.priority) }))));
      }
      if (['waiting', 'running'].includes(task.state) && provider?.interrupt) offer('中断', 'interrupt');
      if (['waiting', 'running'].includes(task.state) && provider?.steer) panel.append(button('补充指令', () =>
        scopedForm('补充指令', [{ label:'指令', name:'prompt', text:true }], data =>
          submitCommand({ action:'steer', task:taskId, prompt:data.prompt }))));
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
          const fields = scopedForm('权限请求', []);
          fields.append(json(current.context));
          if (current.context.canApprove) fields.append(button('允许本次', async () => {
            requireAuthority(scope, ticket);
            await submitCommand({ ...binding, action:'decide', approve:true });
            if (ticket === dialog.formTicket) dialog.close();
          }));
          fields.append(button('拒绝本次', async () => {
            requireAuthority(scope, ticket);
            await submitCommand({ ...binding, action:'decide', approve:false });
            if (ticket === dialog.formTicket) dialog.close();
          }));
        } else {
          const fields = scopedForm('提交结构化输入', [], () => {
            const answers = Object.fromEntries(entries.map(([key, inputs, custom]) =>
              [key, [...inputs.filter(input => input.checked).map(input => input.value), ...(custom?.value ? [custom.value] : [])]]));
            return submitCommand({ ...binding, action: 'answer', answers });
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

async function manageTodoReferences(host, offset = 0) {
  const principal = state.principal;
  const { items, next } = await call({ mode:'listTodoReferences', host, offset });
  if (principal !== state.principal || document.hidden) return;
  const fields = form('管理失效 Todo 引用', []);
  for (const row of items) {
    fields.append(element('p', row.id + ' · ' + row.link.task), button('清理此引用', () =>
      form('确认以协作管理员身份清理此引用', [], async () => {
        if (state.principal !== principal) throw new Error('管理员身份已变更');
        const result = await call({ mode:'clearTodoReference', host, id:row.id, revision:row.revision, confirm:true });
        if (result.conflict) throw new Error('修订已变化，请重新读取');
        await manageTodoReferences(host, offset);
      })));
  }
  if (next !== null) fields.append(button('下一页', () => manageTodoReferences(host, next)));
}

byId('hub-reload').before(button('管理失效 Todo 引用', () => form('按源主机查找本协作范围的引用', [
  { label:'源 Host ID', name:'host' },
], data => manageTodoReferences(data.host))), button('恢复原操作', showRecovery),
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
    if (approval.bindingCurrent === false) {
      content.append(element('p', approval.operation + ' · 原审批授权已失效，请重新申请'));
      continue;
    }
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
    element('p', '工作流容量 ' + data.capacity.active + ' / ' + data.capacity.limit +
      ' · 归档 ' + data.capacity.archived + ' / ' + data.capacity.archiveLimit));
  if (archived) content.append(button('整理到期归档', async () => {
    const result = await call({ mode:'workflowCompact' });
    await showWorkflows(true);
    feedback.textContent = '保留 ' + result.archived + ' 条归档；' + result.unlinkFailures + ' 个文件待重试清理。';
  }));
  if (data.next) content.append(button('下一页', () => showWorkflows(true, data.next)));
  for (const flow of data.items) {
    const card = element('section');
    card.className = 'panel';
    if (flow.historyUnavailable) {
      card.append(element('p', flow.id + ' · 完整历史已回收'));
      content.append(card);
      continue;
    }
    card.append(element('h3', flow.title), element('p', flow.state));
    const scope = authority(state.hosts.filter(host => flow.steps.some(step => step.host === host.id)));
    const change = async (action, extra) => {
      await call({ mode:'workflowModify', workflow:flow.id, action, bindings:scope.bindings, ...extra });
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
    if (flow.state === 'paused') card.append(button('继续', () =>
      form('确认继续原工作流', [], () => change('resume'), scope)));
    if (['running','paused'].includes(flow.state)) card.append(button('取消后续派送', () =>
      form('取消后续派送，已派送的任务由各 Bridge 管理。', [], () => change('cancel'))));
    for (const [index, step] of flow.steps.entries()) {
      const host = state.hosts.find(row => row.id === step.host);
      card.append(element('h4', `${step.title} · ${host?.label ?? step.host}`),
        element('p', [step.state, step.reason, step.taskId, step.operationId].filter(Boolean).join(' · ')));
      if (archived && flow.unresolved && step.state === 'unknown' && step.operationId)
        card.append(button('核对停放步骤', async () => {
          await call({ mode:'workflowReconcileParked', workflow:flow.id, index, operationId:step.operationId });
          await showWorkflows(true, before);
        }));
      if (archived && step.operationId) card.append(button('核对步骤回执', async () => {
        const evidence = await call({ mode:'read', host:step.host, view:'receipt', id:step.operationId });
        form('步骤原回执', []).append(element('pre', JSON.stringify(evidence, null, 2)));
      }));
      if (['sending','unknown'].includes(step.state) && !archived)
        card.append(button('核对原操作', () => change('check', { index })));
      if (step.state === 'review') card.append(button('验收并交接摘要', () => form('确认前序结果', [
        { label:'确认过的结果摘要、输入版本证据或交接说明', name:'summary', text:true },
      ], data => change('accept', { index, ...data }), scope)));
      if (['failed','cancelled'].includes(step.state) && flow.state !== 'cancelled')
        card.append(button('重试此步骤', () => form('创建一次新的执行尝试', [
          { label:'本次任务指令', name:'prompt', text:true },
        ], data => change('retry', { index, ...data }), scope)));
    }
    content.append(card);
  }
}

async function newWorkflow() {
  const fields = [];
  const current = page;
  const hosts = state.hosts.filter(row => row.controlPaired && row.enabled);
  const scope = authority(hosts);
  for (const host of hosts) {
    const data = await call({ mode:'read', host:host.id, view:'control', binding:scope.bindings[host.id] });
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
  const confirmWorkflow = () => form('确认创建工作流', [], submit, scope)
    .append(element('p', title + ' · ' + steps.length + ' 个步骤'));
  const submit = async () => {
    const bindings = Object.fromEntries(steps.map(({ host }) =>
      [host, fields.find(row => row.host.id === host)?.host.controlBinding]));
    const selectedScope = { ...scope, bindings };
    const ticket = dialog.formTicket;
    const { id:operationId } = await remember('workflow', null, { title, steps }, selectedScope);
    requireAuthority(selectedScope, ticket);
    await call({ mode:'workflowCreate', operationId, title, steps, bindings });
    await confirmOperation(operationId);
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
