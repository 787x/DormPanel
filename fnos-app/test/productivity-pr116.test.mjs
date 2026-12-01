import test from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { randomUUID } from 'node:crypto';
import { productivityFixture } from '../test-fixtures/productivity-fixture.mjs';
import { emptyState, merge } from '../src/merge.mjs';
import { decode as readLegacy } from '../src/protocol.mjs';
import { businessHash, stateBytes } from '../src/v3-protocol.mjs';
import { Registry, encode, wireRecords, durableRecords } from '../src/shared-records.mjs';
import { PLAN, ACADEMIC, encodeProductivity, decodeProductivity, projectProductivity } from '../src/shared-productivity.mjs';
import { sharedTypes } from '../src/shared-types.mjs';
import { academicOn, onDate, taskDue, validateDate } from '../src/productivity-dates.mjs';
import { editProductivity } from '../src/productivity.mjs';
import { productivityExpectation } from '../src/productivity-api.mjs';

const vector = JSON.parse(await readFile(new URL('../../test-vectors/sync-v3-productivity/pr116.json', import.meta.url)));
const [list, task, metadata, homework, exam] = vector.records;
const rows = vector.records.map(encodeProductivity);
const base = { ...emptyState(), entries:[vector.course], sharedRecords:durableRecords(rows) };
const view = state => projectProductivity(wireRecords(state.sharedRecords));
const { occurrence, ...plan } = metadata.plan;

test('扩展规范字节、哈希、无效数据和旧 Writer 保护', () => {
  assert.deepEqual(rows.map(decodeProductivity), vector.records);
  assert.equal(encode(rows).toString('hex'), vector.recordBlockHex);
  assert.equal(stateBytes(base).toString('hex'), vector.rawHex);
  assert.equal(businessHash(base), vector.businessHash);
  const old = new Registry(sharedTypes.filter(x => x.typeId !== PLAN && x.typeId !== ACADEMIC));
  assert.equal(stateBytes(base, old).toString('hex'), vector.rawHex);
  for (const batch of [rows, rows.filter(r => r.typeId !== PLAN), rows.filter(r => r.typeId !== ACADEMIC)])
    assert.throws(() => old.writable(batch), /Unsupported required capability/);
  const registry = new Registry(sharedTypes);
  assert.throws(() => registry.validate(rows.filter(r => r.typeId !== task.typeId)), /Todo 不存在/);
  assert.throws(() => registry.validate(Array.from({ length:2049 }, () => encodeProductivity({ ...exam, id:randomUUID() }))));
  assert.throws(() => encodeProductivity({ ...homework, note:'课'.repeat(1366) }));
  assert.throws(() => encodeProductivity({ ...exam, completed:true }));
  for (const date of [
    { date:'2023-02-29', time:null, offset:null }, { date:'0000-01-01', time:null, offset:null },
    { date:'2024-02-29', time:'24:00', offset:'+08:00' }, { date:'2024-02-29', time:'12:00', offset:'Asia/Shanghai' },
    { date:'2024-02-29', time:null, offset:'+08:00' }, { date:'2024-02-29', time:'12:00', offset:'-00:00' },
  ]) assert.throws(() => validateDate(date));
  assert.throws(() => taskDue({ ...metadata.plan, anchor:null }));
  assert.throws(() => taskDue({ ...metadata.plan, repeat:'DAILY', anchor:{ date:'9999-12-31', time:null, offset:null } }));
});

test('重复一期、日期投影、课程重绑及关联冲突', () => {
  assert.equal(taskDue(metadata.plan).date, '2024-02-29');
  const complete = { action:'setTaskCompleted', id:task.id, completed:true, occurrence };
  const advanced = editProductivity(base, complete);
  assert.throws(() => editProductivity(advanced, complete), /期次已变化/);
  const stored = view(advanced).tasks[0];
  assert.equal(stored.completed, false);
  assert.deepEqual(stored.due, { date:'2024-03-31', time:'23:30', offset:'-05:00' });
  assert.equal(onDate(stored.due, 'America/New_York'), '2024-04-01');
  assert.equal(onDate(homework.due, 'America/New_York'), '2024-02-29');
  assert.deepEqual(academicOn(view(base).academics, '2024-03-30', 'UTC'), [exam]);
  const deletedTask = editProductivity(base, { action:'deleteTask', id:task.id });
  assert.deepEqual(new Set(merge(base, deletedTask, advanced).conflicts[0].keys),
    new Set([`shared:${task.typeId}/${task.id}`, `shared:${PLAN}/${task.id}`]));
  assert.equal(view(merge(base, deletedTask, advanced, 'remote').state).tasks[0].plan.occurrence, 2);
  const renamed = { ...base, entries:[{ ...vector.course, title:'改名' }] };
  assert.doesNotThrow(() => stateBytes(renamed));
  assert.throws(() => stateBytes({ ...renamed, entries:[] }), /先解绑/);
  const unlinked = editProductivity(renamed, { action:'editAcademic', value:{ ...homework, course:null } });
  const removed = { ...unlinked, entries:[] };
  const modified = editProductivity(renamed, { action:'editAcademic', value:{ ...homework, note:'另一端备注' } });
  assert.deepEqual(new Set(merge(renamed, removed, modified).conflicts[0].keys),
    new Set([`class:${vector.course.id}`, `shared:${ACADEMIC}/${homework.id}`]));
  assert.equal(view(merge(renamed, removed, modified, 'remote').state).academics[0].note, '另一端备注');
  assert.equal(view(merge(base, advanced, modified).state).academics[0].note, '另一端备注');
});

test('导入来源替换必须保留具体系列或先改绑事项', async () => {
  const fixture = await readFile(new URL('../../schedule-core/src/test/resources/sync-v2/complex-root.dpc', import.meta.url));
  const state = { ...readLegacy(fixture).state, classOverrides:[], sharedRecords:[] };
  const original = state.imported[0];
  const item = { ...homework, course:{ sourceId:original.sourceId, seriesId:original.seriesId } };
  const linked = editProductivity(state, { action:'create', value:item });
  const replacement = [{ ...original, seriesId:'same-name-different-series' }];
  assert.throws(() => stateBytes({ ...linked, imported:replacement }), /先解绑/);
  const removed = { ...linked, sources:[], imported:[] };
  assert.throws(() => stateBytes(removed), /先解绑/);
  const unlinked = editProductivity(linked, { action:'editAcademic', value:{ ...item, course:null } });
  const renamed = { ...linked, imported:[{ ...original, title:'同系列新名称' }] };
  assert.doesNotThrow(() => stateBytes(renamed));
  const left = { ...unlinked, imported:replacement };
  const right = editProductivity(linked, { action:'editAcademic', value:{ ...item, note:'保留此修改' } });
  assert(merge(linked, left, right).conflicts[0].keys.includes('source:'+original.sourceId));
  const newCourse = { ...item.course, seriesId:replacement[0].seriesId };
  const rebound = editProductivity(left, { action:'editAcademic', value:{ ...item, course:newCourse } });
  assert.deepEqual(view(rebound).academics[0].course, newCourse);
});

test('正式 Workspace API 校验版本、分页、发布与重复操作回执核对', async t => {
  const f = await productivityFixture(t);
  const edit = async (action, input, scope) => {
    const response = await f.edit(action, input, scope);
    assert.equal(response.status, 200, JSON.stringify(response.data));
    assert.equal(response.data.localSaved, true);
    return response.data;
  };
  const { id:listId, name } = list;
  await edit('todo.createList', { id:listId, name });
  await edit('todo.createTask', { id:task.id, listId, text:task.text, plan });
  const before = f.ctx();
  const complete = { id:task.id, completed:true, occurrence:0 };
  await edit('todo.setCompleted', complete, before);
  assert.notEqual((await f.edit('todo.setCompleted', complete, before)).status, 200);
  assert.notEqual((await f.edit('todo.setCompleted', complete)).status, 200);
  const expectation = productivityExpectation({ ...before, action:'todo.setCompleted', ...complete });
  const checked = await f.post('/api/productivity/check', { workspaceId:before.workspaceId, datasetId:before.datasetId, expectation });
  assert.equal(checked.data.match, true, JSON.stringify(checked.data));
  assert.equal((await f.read('todo.task', { id:task.id })).data.task.due.date, '2024-02-29');
  const { typeId, ...item } = exam;
  assert.notEqual((await f.edit('academic.create', { ...item, course:homework.course })).status, 200);
  await f.app.db.edit({ kind:'entry', action:'upsert', value:vector.course }, f.ctx().version);
  await edit('academic.create', { ...item, course:homework.course });
  await assert.rejects(f.app.db.edit({ kind:'entry', action:'delete', id:vector.course.id }, f.ctx().version), /先解绑/);
  assert.equal((await f.read('academic.list', { seriesId:vector.course.id })).data.total, 1);
  await edit('academic.edit', { ...item, title:'已更改考试', course:null });
  await f.app.db.edit({ kind:'entry', action:'delete', id:vector.course.id }, f.ctx().version);
  assert.equal((await f.read('academic.list', { limit:1 })).data.rows[0].title, '已更改考试');
  assert.equal((await f.read('academic.list', { seriesId:vector.course.id })).data.total, 0);
  await f.settle();
  assert.equal((await f.read('academic.get', { id:item.id })).data.remoteConfirmed, true);
  await edit('academic.delete', { id:item.id });
  await edit('todo.deleteList', { id:listId, taskIds:[task.id] });
  assert(!f.app.db.frame.local.sharedRecords.some(r => r.typeId === PLAN || r.typeId === ACADEMIC));
});
