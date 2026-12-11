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

export async function webTodo(hub, owner, input) {
  ensure(validId(input.id), '任务身份无效');
  const { status } = await hub.call(owner, { host:input.host, view:'task', id:input.id });
  ensure(status === 200, '源 Bridge 未确认任务授权');
  const group = key(owner, input.host);
  return todoRow(hub, group, input.id);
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
  if (todoRead) {
    alive(hub, hostId, token);
    return todoRow(hub, group, input.id);
  }
  return hub.change(async () => {
    alive(hub, hostId, token);
    const rows = structuredClone(readRows());
    ensure(Object.hasOwn(hub.state.collaboration ?? {}, group) || Object.keys(hub.state.collaboration ?? {}).length < 64,
      '协作范围数量超出预算');
    let result;
    if (alertWrite) {
      rows.alerts = Object.fromEntries(Object.entries(rows.alerts).filter(([, time]) => time > Date.now() - 7 * 86_400_000));
      ensure(Object.keys(rows.alerts).length < 512 || Object.hasOwn(rows.alerts, input.id), '提醒记录容量已达上限');
      rows.alerts = { ...rows.alerts, [input.id]:Date.now() };
      result = { sharedHandled:true };
    } else {
      const current = Object.hasOwn(rows.todos, input.id) ? rows.todos[input.id] : null;
      if (input.revision !== (current?.revision ?? 0)) return { conflict:true, ...current };
      const link = input.link;
      ensure(link === null || link && typeof link.dataset === 'string' && uuid.test(link.dataset) &&
        validId(link.owner) && validId(link.task) && (link.occurrence === null || Number.isSafeInteger(link.occurrence) && link.occurrence >= 0),
      '仅可关联已共享的数据集和稳定 Todo 身份');
      ensure(current || Object.keys(rows.todos).length < 1024, 'Todo 关联达到容量');
      result = { revision:input.revision + 1, link:link && {
        dataset:link.dataset, owner:link.owner, task:link.task, occurrence:link.occurrence,
      } };
      rows.todos = { ...rows.todos, [input.id]:result };
    }
    await hub.persist({ ...hub.state, collaboration:{ ...hub.state.collaboration, [group]:rows } });
    return result;
  });
}
