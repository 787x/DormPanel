import { ensure } from './protocol.mjs';
import { stateBytes } from './v3-protocol.mjs';
import { Registry, courseColor, durableRecords, wireRecords } from './shared-records.mjs';
import { sharedTypes } from './shared-types.mjs';
import { records } from './merge.mjs';
import { decodeSchedule } from './shared-course-schedule.mjs';
import { LIST, TASK, MEMO, PLAN, ACADEMIC, decodeProductivity, encodeProductivity, projectProductivity,
  supportedProductivity } from './shared-productivity.mjs';
import { academicCourses, defaultPlan, ruleOf, planVersion, taskDue, nextTaskDue } from './productivity-dates.mjs';

const conflictSides = ['base','local','remote'];
const efficiencyTypes = [LIST, TASK, MEMO, PLAN, ACADEMIC];
const scheduleTypes = ['class','event','date','edit','source','term'];

function reviewPages(row) {
  // Escape-sensitive limits apply to serialized JSON, including imported sources
  // whose related occurrences can span many pages.
  const text = conflictSides.map(side => JSON.stringify(row[side], (key, value) =>
    key === 'locator' ? undefined : typeof value === 'bigint' ? value.toString() : value, 2));
  const size = 64 * 1024;
  const count = Math.ceil(Math.max(...text.map(value => value.length)) / size);
  if (count <= 1) return [row];
  const boundary = (value, i) => /[\uDC00-\uDFFF]/.test(value.charAt(i)) ? i-1 : i;
  return Array.from({ length:count }, (_, page) => {
    const fragment = { ...row, part:page+1, parts:count };
    for (const [index, side] of conflictSides.entries()) {
      const value = text[index];
      fragment[side] = row[side] === null ? null :
        value.slice(boundary(value, page*size), boundary(value, (page+1)*size));
    }
    return fragment;
  });
}

export function productivityConflict(frame, full = false) {
  const conflict = frame.v3?.conflict;
  if (!conflict) return null;
  const groups = conflict.conflicts;
  const indexes = conflictSides.map(side => records(conflict[side]));
  const rows = [];
  let hidden = 0, unreadable = 0;
  for (const [group, entry] of groups.entries()) {
    const keys = entry.keys?.length ? entry.keys : [entry.key ?? 'unknown:'];
    for (const key of keys) {
      const separator = typeof key === 'string' ? key.indexOf(':') : -1;
      const prefix = separator > 0 ? key.slice(0, separator) : 'unknown';
      const [sharedType, recordId, extra] = prefix === 'shared' ? key.slice(7).split('/') : [];
      const validKey = prefix === 'shared' ? !!recordId && extra === undefined : separator > 0 && key.length > separator+1;
      const typeId = sharedType ?? prefix;
      const efficiency = efficiencyTypes.includes(sharedType);
      if (!efficiency && !full) { hidden++; continue; }
      const row = { group:group+1, key, typeId, recordId:recordId ?? (validKey ? key.slice(separator+1) : '无法识别'), unknownSides:[] };
      for (const [index, side] of conflictSides.entries()) {
        const value = indexes[index].get(key);
        try {
          if (!validKey || !efficiency && !scheduleTypes.includes(prefix) && !['course.schedule','course.color'].includes(sharedType))
            throw Error('Unsupported conflict record');
          if (!value) row[side] = null;
          else if (efficiency) row[side] = decodeProductivity(wireRecords([value])[0]);
          else if (sharedType === 'course.schedule') row[side] = decodeSchedule(value);
          else if (sharedType === 'course.color') {
            const color = wireRecords([value])[0];
            ensure(color.schemaVersion === courseColor.schemaVersion, '颜色记录版本无法读取');
            courseColor.validate(color);
            row[side] = { rgb:color.payload[0] === 0 ? null : color.payload.readUIntBE(1, 3) };
          } else row[side] = value;
        } catch {
          row[side] = null;
          row.unknownSides.push(side);
        }
      }
      if (row.unknownSides.length) unreadable++;
      if (full && !efficiency) for (const page of reviewPages(row)) rows.push(page);
      else rows.push(row);
    }
  }
  return { token:conflict.id, revision:frame.revision, groups:groups.length,
    rows, hidden, unreadable, complete:rows.length > 0 && rows.length <= 100001 && hidden === 0 && unreadable === 0 };
}

export function productivityBlock(frame) {
  if (frame.v3?.binding?.format !== 4 || !frame.local.sharedRecords) return '共享效率数据需要 DPV3/4';
  if (!frame.v3.baselinePath) return '请先完成共享数据集初始化或加入验证';
  if (frame.v3.conflict) return '请先处理共享数据冲突';
  try { new Registry(sharedTypes).writable(wireRecords(frame.local.sharedRecords)); }
  catch (error) { return error.message; }
  return null;
}

export function productivityView(frame, guard) {
  let writeBlock = productivityBlock(frame);
  try { guard?.(); } catch (error) { writeBlock = error.message; }
  return {
    ...projectProductivity(wireRecords(frame.local.sharedRecords ?? [])),
    courses:academicCourses(frame.local),
    datasetId: frame.v3?.binding?.datasetId ?? null,
    revision: frame.revision, writeBlock, conflict:productivityConflict(frame),
  };
}

export function editProductivity(state, edit) {
  const registry = new Registry(sharedTypes);
  const rows = wireRecords(state.sharedRecords);
  const find = (type, id) => {
    const row = rows.find(r => r.typeId === type && r.recordId === id);
    ensure(row, '记录已不存在');
    return row;
  };
  const read = (type, id) => decodeProductivity(find(type, id));
  const put = value => registry.replace(rows, encodeProductivity(value));
  const remove = type => {
    read(type, edit.id);
    return registry.remove(rows, type, edit.id);
  };
  const taskPlan = id => {
    const row = rows.find(r => r.typeId === PLAN && r.recordId === id);
    return row ? decodeProductivity(row).plan : defaultPlan;
  };
  const taskRows = (row, id) => row.recordId === id && (row.typeId === TASK || row.typeId === PLAN);
  const writeTask = (task, plan) => {
    taskDue(plan);
    const next = [...rows.filter(row => !taskRows(row, task.id)), encodeProductivity(task)];
    if (plan.anchor !== null || plan.priority !== 'NORMAL' || plan.repeat !== 'NONE' || plan.occurrence !== 0 || plan.occurrenceBase)
      next.push(encodeProductivity({ typeId:PLAN, id:task.id, plan }));
    registry.writable(next);
    return next;
  };
  const act = (task, plan, complete, stop = false) => {
    ensure(edit.occurrence === plan.occurrence && plan.repeat !== 'NONE' && (stop || !plan.ended),
      '重复任务期次已变化，请重新读取');
    if (stop) return writeTask(task, { ...defaultPlan, anchor:taskDue(plan), priority:plan.priority,
      occurrenceBase:(plan.occurrenceBase ?? 0) + plan.occurrence });
    const ended = nextTaskDue(plan) === null;
    return writeTask({ ...task, completed:complete && ended }, { ...plan, ended, skippedFinal:ended && !complete,
      occurrence:ended ? plan.occurrence : plan.occurrence + 1 });
  };
  registry.writable(rows);
  let next;
  switch (edit.action) {
    case 'create': {
      const record = encodeProductivity(edit.value);
      ensure(rows.every(r => r.typeId !== record.typeId || r.recordId !== record.recordId), '创建 ID 已使用，请重新读取');
      if (record.typeId === TASK) {
        const plan = edit.plan ?? defaultPlan;
        ensure(plan.occurrence === 0 && !plan.ended && !plan.occurrenceBase, '新任务必须从第一期开始');
        next = writeTask(edit.value, plan);
      } else next = registry.replace(rows, record);
      break;
    }
    case 'renameList': next = put({ ...read(LIST, edit.id), name: edit.name }); break;
    case 'editTask': {
      const task = read(TASK, edit.id), previous = taskPlan(edit.id), proposed = edit.plan ?? previous;
      const sameAnchor = ['date','time','offset'].every(key => proposed.anchor?.[key] === previous.anchor?.[key]);
      ensure(!edit.plan || planVersion(previous) === 1 || edit.plan.rule, '请使用支持新版重复规则的客户端');
      const sameRule = sameAnchor && proposed.repeat === previous.repeat &&
        Object.keys(ruleOf(previous)).every(key => ruleOf(previous)[key] === ruleOf(proposed)[key]);
      const plan = { ...proposed, occurrence:sameRule ? previous.occurrence : 0, ended:sameRule && !!previous.ended,
        skippedFinal:sameRule && !!previous.skippedFinal,
        occurrenceBase:(previous.occurrenceBase ?? 0) + (sameRule || previous.repeat === 'NONE' ? 0 : previous.occurrence + 1) };
      next = writeTask({ ...task, text:edit.text, completed:task.completed && (plan.repeat === 'NONE' || plan.ended) }, plan);
      break;
    }
    case 'setTaskCompleted': {
      const task = read(TASK, edit.id), plan = taskPlan(edit.id);
      if (plan.repeat === 'NONE') {
        ensure(edit.occurrence === undefined, '任务已变化，请重新读取');
        next = put({ ...task, completed:edit.completed });
      } else {
        ensure(edit.completed === true, '重复任务只能完成当前期次');
        next = act(task, plan, true);
      }
      break;
    }
    case 'skipTask':
    case 'stopTaskRepeat':
      next = act(read(TASK, edit.id), taskPlan(edit.id), false, edit.action === 'stopTaskRepeat');
      break;
    case 'renameMemo': next = put({ ...read(MEMO, edit.id), title: edit.title }); break;
    case 'editMemo': next = put({ ...read(MEMO, edit.id), ...(edit.title === undefined ? {} : { title:edit.title }), body: edit.body }); break;
    case 'deleteTask':
      read(TASK, edit.id);
      taskPlan(edit.id);
      next = rows.filter(row => !taskRows(row, edit.id));
      break;
    case 'editAcademic':
      read(ACADEMIC, edit.value.id);
      next = put(edit.value);
      break;
    case 'deleteAcademic': next = remove(ACADEMIC); break;
    case 'deleteMemo': next = remove(MEMO); break;
    case 'deleteList': {
      read(LIST, edit.id);
      const taskIds = edit.taskIds ?? [];
      ensure(Array.isArray(taskIds) && new Set(taskIds).size === taskIds.length, '任务删除范围无效');
      const tasks = rows.filter(r => r.typeId === TASK);
      ensure(tasks.every(supportedProductivity), '有未知任务版本，无法验证清单删除范围');
      const actual = new Set(tasks.map(decodeProductivity).filter(v => v.listId === edit.id).map(v => v.id));
      ensure(taskIds.length === actual.size && taskIds.every(id => actual.has(id)), '请明确选择清单下的所有任务');
      ensure(rows.every(r => r.typeId !== PLAN || !actual.has(r.recordId) || supportedProductivity(r)), '任务属性版本不受支持');
      next = rows.filter(r => !(r.typeId === LIST && r.recordId === edit.id) &&
        !(actual.has(r.recordId) && (r.typeId === TASK || r.typeId === PLAN)));
      registry.writable(next);
      break;
    }
    default: throw new Error('未知共享效率操作');
  }
  const result = { ...state, sharedRecords: durableRecords(next) };
  stateBytes(result);
  return result;
}
