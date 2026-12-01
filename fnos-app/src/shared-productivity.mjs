import { TextDecoder } from 'node:util';
import { priorities, repeats, academicKinds, defaultPlan, planVersion, ruleOf, nextTaskDue, taskDue, validateDate } from './productivity-dates.mjs';

export const LIST = 'todo.list';
export const TASK = 'todo.task';
export const MEMO = 'memo.text';
export const PLAN = 'todo.plan';
export const ACADEMIC = 'academic.item';

const limits = { [LIST]: [128, 260], [TASK]: [2048, 4141], [MEMO]: [256, 33032], [PLAN]:[2048, 39], [ACADEMIC]:[2048, 4804] };
const decoder = new TextDecoder('utf-8', { fatal: true, ignoreBOM: true });
const check = (condition, message = '共享效率记录无效') => { if (!condition) throw new Error(message); };
const identity = value => {
  check(typeof value === 'string' && value.length === 36 &&
    /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/.test(value) &&
    value !== '00000000-0000-0000-0000-000000000000', '共享效率记录 ID 无效');
  return value;
};
const long = value => { const bytes = Buffer.alloc(8); bytes.writeBigUInt64BE(BigInt(value)); return bytes; };
const int = value => { const bytes = Buffer.alloc(4); bytes.writeInt32BE(value); return bytes; };
function field(text, limit, nonBlank = true) {
  check(typeof text === 'string' && text.length <= limit, `文本超过 ${limit} UTF-8 字节`);
  const bytes = Buffer.from(text, 'utf8');
  check(bytes.length <= limit, `文本超过 ${limit} UTF-8 字节`);
  check(decoder.decode(bytes) === text && !text.includes('\0'), '无效的纯文本');
  check(!nonBlank || /[^ \t-\r]/.test(text), '文本不能为空');
  return Buffer.concat([int(bytes.length), bytes]);
}
const dateBytes = value => Buffer.concat([field(value?.date ?? '', 10, false),
  field(value?.time ?? '', 5, false), field(value?.offset ?? '', 6, false)]);

export function encodeProductivity(value) {
  const { typeId, id } = value;
  let payload, schemaVersion = 1;
  switch (typeId) {
    case LIST: payload = field(value.name, 256); break;
    case TASK:
      check(Number.isInteger(value.position) && value.position >= 0 && value.position <= 2147483647, '任务顺序无效');
      check(typeof value.completed === 'boolean', '任务完成状态无效');
      payload = Buffer.concat([Buffer.from(identity(value.listId), 'ascii'), int(value.position),
        Buffer.from([value.completed ? 1 : 0]), field(value.text, 4096)]);
      break;
    case MEMO: payload = Buffer.concat([field(value.title, 256), field(value.body, 32768, false)]); break;
    case PLAN: {
      const plan = value.plan;
      taskDue(plan);
      check(plan.anchor !== null || plan.priority !== 'NORMAL' || plan.occurrenceBase, '默认任务属性应省略');
      schemaVersion = planVersion(plan);
      const rule = ruleOf(plan);
      const extras = schemaVersion === 2 ? [
        Buffer.from([rule.interval >> 8, rule.interval & 255, rule.weekdays, Number(rule.monthEnd)]),
        field(rule.until ?? '', 10, false), int(rule.count ?? 0), field(rule.zone ?? '', 64, false),
        Buffer.from([plan.skippedFinal ? 2 : Number(plan.ended ?? false)]), long(plan.occurrenceBase ?? 0),
      ] : [];
      payload = Buffer.concat([dateBytes(plan.anchor), Buffer.from([priorities.indexOf(plan.priority),
        repeats.indexOf(plan.repeat)]), int(plan.occurrence), ...extras]);
      break;
    }
    case ACADEMIC: {
      check(academicKinds.includes(value.kind) && typeof value.completed === 'boolean' &&
        (value.kind === 'HOMEWORK' || !value.completed), '学业事项类型或完成状态无效');
      validateDate(value.due);
      const course = value.course;
      if (course !== null) {
        check(typeof course.seriesId === 'string' && /[^ \t-\r]/.test(course.seriesId) &&
          (course.sourceId === null || typeof course.sourceId === 'string' && /[^ \t-\r]/.test(course.sourceId)), '课程身份无效');
      }
      payload = Buffer.concat([Buffer.from([academicKinds.indexOf(value.kind), Number(value.completed)]),
        field(value.title, 256), Buffer.from([Number(value.note !== null)]),
        ...(value.note === null ? [] : [field(value.note, 4096, false)]), dateBytes(value.due),
        field(course?.sourceId ?? '', 200, false), field(course?.seriesId ?? '', 200, false)]);
      break;
    }
    default: throw new Error('未知共享效率类型');
  }
  return { typeId, recordId: identity(id), schemaVersion, required: typeId !== MEMO,
    dependencies: typeId === TASK ? [LIST] : typeId === PLAN ? [TASK] : [], payload };
}
export const supportedProductivity = r => r.schemaVersion === 1 && Object.hasOwn(limits, r.typeId) || r.typeId === PLAN && r.schemaVersion === 2;
export function decodeProductivity(record) {
  check(supportedProductivity(record));
  const { typeId, recordId: id, payload } = record;
  let position = 0;
  const take = size => {
    check(size >= 0 && size <= payload.length - position, '共享效率记录数据截断');
    const bytes = payload.subarray(position, position + size);
    position += size;
    return bytes;
  };
  const read = limit => {
    const size = take(4).readInt32BE();
    check(size <= limit, `文本超过 ${limit} UTF-8 字节`);
    return decoder.decode(take(size));
  };
  const flag = () => { const v = take(1)[0]; check(v <= 1); return v === 1; };
  const readDate = () => {
    const date = read(10) || null, time = read(5) || null, offset = read(6) || null;
    check(date !== null || time === null && offset === null);
    return date === null ? null : { date, time, offset };
  };
  let value;
  switch (typeId) {
    case LIST: value = { typeId, id, name: read(256) }; break;
    case TASK: {
      const listId = take(36).toString('latin1');
      const index = take(4).readInt32BE();
      const flag = take(1)[0];
      check(flag <= 1);
      value = { typeId, id, listId, position: index, completed: flag === 1, text: read(4096) };
      break;
    }
    case MEMO: value = { typeId, id, title: read(256), body: read(32768) }; break;
    case PLAN: value = { typeId, id, plan:{ anchor:readDate(), priority:priorities[take(1)[0]],
      repeat:repeats[take(1)[0]], occurrence:take(4).readInt32BE() } };
      if (record.schemaVersion === 2) {
        value.plan.rule = { interval:take(2).readUInt16BE(), weekdays:take(1)[0], monthEnd:flag(),
          until:read(10) || null, count:take(4).readInt32BE() || null, zone:read(64) || null };
        const terminal = take(1)[0];
        check(terminal <= 2);
        value.plan.ended = terminal !== 0;
        value.plan.skippedFinal = terminal === 2;
        value.plan.occurrenceBase = Number(take(8).readBigUInt64BE());
      }
      break;
    case ACADEMIC: {
      const kind = academicKinds[take(1)[0]], completed = flag(), title = read(256);
      const note = flag() ? read(4096) : null, due = readDate();
      const sourceId = read(200) || null, seriesId = read(200) || null;
      check(sourceId === null || seriesId !== null);
      value = { typeId, id, kind, title, note, due, course:seriesId === null ? null : { sourceId, seriesId }, completed };
      break;
    }
  }
  const canonical = encodeProductivity(value);
  check(position === payload.length && canonical.schemaVersion === record.schemaVersion && canonical.payload.equals(payload) && canonical.required === record.required &&
    canonical.dependencies.length === record.dependencies.length &&
    canonical.dependencies.every((type, index) => type === record.dependencies[index]), '共享效率记录编码不规范');
  return value;
}
export const productivityAdapters = [...Object.entries(limits), [PLAN, [2048, 138], 2]].map(([typeId, [maxRecords, maxPayload], schemaVersion = 1]) => ({
  typeId, schemaVersion, maxRecords, maxPayload,
  validate(record, records) {
    const value = decodeProductivity(record);
    if (typeId === TASK) check(records.some(r => r.typeId === LIST && r.schemaVersion === 1 && r.recordId === value.listId),
      '任务引用的 Todo 清单不存在');
    if (typeId === PLAN) {
      const task = records.find(r => r.typeId === TASK && r.recordId === value.id && r.schemaVersion === 1);
      check(task, '任务属性引用的 Todo 不存在');
      check(value.plan.repeat === 'NONE' ||
        decodeProductivity(task).completed === Boolean(value.plan.ended && !value.plan.skippedFinal), '重复任务的完成状态无效');
    }
  },
  relatedKeys(record) {
    if (typeId === TASK) return [`shared:${LIST}/${decodeProductivity(record).listId}`];
    if (typeId === PLAN) return [`shared:${TASK}/${record.recordId}`];
    if (typeId === ACADEMIC) {
      const course = decodeProductivity(record).course;
      if (course) return [course.sourceId === null ? `class:${course.seriesId}` : `source:${course.sourceId}`];
    }
    return [];
  },
  validateState(state) {
    if (typeId !== ACADEMIC) return;
    const items = (state.sharedRecords ?? []).filter(r => r.typeId === ACADEMIC && supportedProductivity(r));
    if (!items.length) return;
    const local = new Set(state.entries.map(r => r.id));
    const sources = new Set(state.sources.map(r => r.id));
    const imported = new Set(state.imported.map(r => JSON.stringify([r.sourceId, r.seriesId])));
    for (const item of items) {
      const { course } = decodeProductivity({ ...item, payload:typeof item.payload === 'string' ? Buffer.from(item.payload, 'hex') : item.payload });
      if (course) check(course.sourceId === null ? local.has(course.seriesId) :
        sources.has(course.sourceId) && imported.has(JSON.stringify([course.sourceId, course.seriesId])),
      '课程关联不存在，请先解绑、重绑或删除相关作业／考试');
    }
  },
}));
const compare = (a, b) => (a < b ? -1 : a > b ? 1 : 0);
export function projectProductivity(records) {
  const values = records.filter(supportedProductivity).map(decodeProductivity);
  const byId = (a, b) => compare(a.id, b.id);
  const plans = new Map(values.filter(v => v.typeId === PLAN).map(v => [v.id, v.plan]));
  return {
    lists: values.filter(v => v.typeId === LIST).sort(byId),
    tasks: values.filter(v => v.typeId === TASK).sort((a, b) =>
      compare(a.listId, b.listId) || a.position - b.position || byId(a, b)).map(task => {
      const plan = plans.get(task.id) ?? defaultPlan;
      return plan === defaultPlan ? task : { ...task, plan, due:taskDue(plan), ...(plan.repeat === 'NONE' ? {} : { nextDue:nextTaskDue(plan) }) };
    }),
    memos: values.filter(v => v.typeId === MEMO).sort(byId),
    academics: values.filter(v => v.typeId === ACADEMIC).sort((a, b) =>
      compare(a.due.date, b.due.date) || compare(a.due.time ?? '', b.due.time ?? '') || byId(a, b)),
    unreadableTypes:[...new Set(records.filter(r => Object.hasOwn(limits, r.typeId) && !supportedProductivity(r)).map(r => r.typeId))].sort(),
  };
}
export function productivityConflictRows(keys, sides) {
  const indexes = sides.map(rows => new Map(rows.filter(supportedProductivity).map(r => [`shared:${r.typeId}/${r.recordId}`, r])));
  return [...keys].sort().flatMap(key => {
    const [base, local, remote] = indexes.map(index => index.has(key) ? decodeProductivity(index.get(key)) : null);
    return base || local || remote ? [{ key, base, local, remote }] : [];
  });
}
