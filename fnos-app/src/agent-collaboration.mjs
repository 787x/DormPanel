import { createHash } from 'node:crypto';
import { upstream } from './agent-hub.mjs';
import { ensure } from './protocol.mjs';

const identity = /^[a-zA-Z0-9_.:-]{1,128}$/;
const uuid = /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/;
const key = (...parts) => createHash('sha256').update(JSON.stringify(parts)).digest('hex');
const validId = value => typeof value === 'string' && identity.test(value);
const todoRow = (hub, group, task) => {
  const rows = hub.state.collaboration?.[group]?.todos ?? {};
  return (Object.hasOwn(rows, task) ? rows[task] : null) ?? { revision:0, link:null };
};
export function sharedHandled(hub, client) {
  if (!client?.collaborate) return [];
  const group = key(client.owner, client.hostId);
  return Object.entries(hub.state.collaboration?.[group]?.alerts ?? {})
    .filter(([, time]) => time > Date.now() - 7 * 86_400_000).map(([id]) => id);
}

async function changeTodo(hub, group, input, validate) {
  const scopes = hub.state.collaboration ?? {};
  ensure(Object.hasOwn(scopes, group) || Object.keys(scopes).length < 64, '协作范围数量超出预算');
  const scope = scopes[group] ?? { alerts:{}, todos:{} };
  const current = todoRow(hub, group, input.id);
  if (input.revision !== current.revision) return { conflict:true, ...current };
  const link = input.link;
  ensure(link === null || link && typeof link.dataset === 'string' && uuid.test(link.dataset) &&
    validId(link.owner) && validId(link.task) && (link.occurrence === null ||
      Number.isSafeInteger(link.occurrence) && link.occurrence >= 0), '需要已验证的共享 Todo 和期次');
  if (link === null) {
    ensure(current.revision > 0, '此范围中没有可解除的关系');
    if (current.link === null) return current;
  } else await validate(link);
  ensure(current.revision > 0 || Object.keys(scope.todos).length < 1024, 'Todo 协作已达容量，解除标记继续保护离线设备');
  const result = { revision:current.revision + 1, link:link && {
    dataset:link.dataset, owner:link.owner, task:link.task, occurrence:link.occurrence,
  } };
  await hub.persist({ ...hub.state, collaboration:{ ...scopes,
    [group]:{ ...scope, todos:{ ...scope.todos, [input.id]:result } } } });
  return result;
}

export async function webTodo(hub, owner, input, validate) {
  ensure(validId(input.host), '源主机身份无效');
  const group = key(owner, input.host);
  if (input.mode === 'listTodoReferences') {
    const rows = hub.state.collaboration?.[group]?.todos ?? {};
    const offset = input.offset ?? 0;
    ensure(Number.isSafeInteger(offset) && offset >= 0 && offset <= 1024, '无效分页');
    const active = Object.entries(rows).filter(([, row]) => row.link);
    return { items:active.slice(offset, offset + 32).map(([id, row]) => ({ id, ...row })),
      next:offset + 32 < active.length ? offset + 32 : null };
  }
  ensure(validId(input.id), '任务身份无效');
  if (input.mode === 'clearTodoReference') {
    ensure(input.confirm === true, '需要管理员明确确认清理失效引用');
    return hub.change(() => changeTodo(hub, group, { ...input, link:null }, validate));
  }
  const authorize = async () => {
    const { status } = await hub.call(owner, { host:input.host, view:'task', id:input.id, binding:input.binding });
    ensure(status === 200, '源 Bridge 未确认任务授权');
  };
  if (input.mode === 'sharedTodo') {
    await authorize();
    return todoRow(hub, group, input.id);
  }
  return hub.change(async () => {
    hub.requireBindings(owner, { [input.host]:input.binding });
    await authorize();
    return await changeTodo(hub, group, input, validate);
  });
}

export async function todoTasks(hub, owner, link) {
  const rows = [];
  for (const host of hub.status(owner).hosts.filter(row => row.enabled && row.controlPaired)) {
    const todos = hub.state.collaboration?.[key(owner, host.id)]?.todos ?? {};
    for (const [id, row] of Object.entries(todos)) {
      if (!row.link || !['dataset','owner','task','occurrence'].every(field => row.link[field] === link[field])) continue;
      ensure(rows.length < 32, '此 Todo 有过多 Agent 关联');
      const evidence = await hub.call(owner, { host:host.id, view:'task', id }).catch(() => null);
      if (evidence?.status === 200) rows.push({ host:host.id, id, revision:row.revision, state:evidence.body.state });
    }
  }
  return rows;
}
const alive = (hub, hostId, token) => {
  const auth = hub.mobileAuth(hostId, token);
  ensure(auth?.client.collaborate, '客户端没有加入协作范围');
  return auth;
};

export async function collaborate(hub, hostId, token, input) {
  const { host, client } = alive(hub, hostId, token);
  const group = key(client.owner, hostId);
  const readRows = () => hub.state.collaboration?.[group] ?? { alerts:{}, todos:{} };
  if (input.action === 'alerts') {
    return { sharedHandled: sharedHandled(hub, client) };
  }
  const alertWrite = input.action === 'handleAlert';
  const todoWrite = input.action === 'saveTodo';
  const todoRead = input.action === 'readTodo';
  ensure((alertWrite || todoWrite || todoRead) && validId(input.id), '协作请求无效');
  const authorized = await upstream(host, alertWrite ? 'alerts' : 'control/tasks/' + encodeURIComponent(input.id),
    { grant:client.grant });
  ensure(authorized.status === 200 && (!alertWrite || authorized.body.items?.some(row => row.id === input.id)),
    '源 Bridge 无法确认关联对象');
  const checkBinding = () => {
    const current = alive(hub, hostId, token);
    ensure(current.host.url === host.url && current.host.pin === host.pin &&
      current.client.grant.clientId === client.grant.clientId, '协作连接或授权已变化');
  };
  if (todoRead) {
    checkBinding();
    return todoRow(hub, group, input.id);
  }
  return hub.change(async () => {
    checkBinding();
    if (todoWrite) {
      return changeTodo(hub, group, input, async link => {
        ensure(hub.validateTodo, 'Hub 无法确认共享数据集及 Todo');
        await hub.validateTodo(link);
      });
    }
    const rows = structuredClone(readRows());
    ensure(Object.hasOwn(hub.state.collaboration ?? {}, group) || Object.keys(hub.state.collaboration ?? {}).length < 64,
      '协作范围数量超出预算');
    rows.alerts = Object.fromEntries(Object.entries(rows.alerts).filter(([, time]) => time > Date.now() - 7 * 86_400_000));
    ensure(Object.keys(rows.alerts).length < 512 || Object.hasOwn(rows.alerts, input.id), '提醒记录容量已达上限');
    rows.alerts = { ...rows.alerts, [input.id]:Date.now() };
    await hub.persist({ ...hub.state, collaboration:{ ...hub.state.collaboration, [group]:rows } });
    return { sharedHandled:true };
  });
}
