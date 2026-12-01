import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { randomUUID } from 'node:crypto';
import { taskDue, nextTaskDue } from '../src/productivity-dates.mjs';
import { PLAN, encodeProductivity, decodeProductivity } from '../src/shared-productivity.mjs';
import { productivityFixture } from '../test-fixtures/productivity-fixture.mjs';

const vectors = JSON.parse(readFileSync(new URL('../../test-vectors/sync-v3-productivity/recurrence.json', import.meta.url)));
const label = due => due === null ? null : due.date + (due.time ? ` ${due.time} UTC${due.offset}` : '');
test('复用 Kotlin 固定向量验证日期、DST 和规范字节', () => {
  for (const v of vectors) {
    const value = { typeId:PLAN, id:'00000000-0000-0000-0000-000000000002', plan:v.plan };
    assert.equal(label(taskDue(v.plan)), v.due, v.name);
    assert.equal(label(nextTaskDue(v.plan)), v.nextDue, v.name);
    const row = encodeProductivity(value);
    assert.equal(row.schemaVersion, v.schemaVersion, v.name);
    assert.equal(row.payload.toString('hex'), v.payloadHex, v.name);
    assert.deepEqual(encodeProductivity(decodeProductivity(row)), row, v.name);
  }
});

test('正式 Writer 保护新版规则、旧版本、期次及最后一期的保存核对', async t => {
  const f = await productivityFixture(t), list = randomUUID(), id = randomUUID();
  const apply = async (action, input) => {
    const result = await f.edit(action, input);
    assert.equal(result.status, 200, JSON.stringify(result.data));
  };
  await apply('todo.createList', { id:list, name:'重复任务' });
  const plan = { anchor:{ date:'2024-01-31', time:null, offset:null }, priority:'NORMAL', repeat:'MONTHLY',
    rule:{ interval:1, weekdays:0, monthEnd:true, until:null, count:2, zone:null } };
  await apply('todo.createTask', { id, listId:list, text:'读书', plan });
  const old = f.ctx();
  await apply('todo.skipTask', { id, occurrence:0 });
  assert.notEqual((await f.edit('todo.skipTask', { id, occurrence:0 })).status, 200);
  assert.notEqual((await f.post('/api/productivity/edit',
    { ...old, action:'todo.setCompleted', id, occurrence:1, completed:true })).status, 200);
  const { rule, ...oldPlan } = plan;
  assert.notEqual((await f.edit('todo.editTask', { id, text:'会丢弃新版字段', plan:oldPlan })).status, 200);
  await apply('todo.editTask', { id, text:'重读', plan:{ ...plan, priority:'HIGH' } });
  assert.equal(f.app.db.productivity().tasks[0].plan.occurrence, 1);
  const action = { ...f.ctx(), action:'todo.setCompleted', id, occurrence:1, completed:true };
  const expected = await f.post('/api/productivity/check', action);
  assert.equal(expected.status, 200);
  await apply(action.action, { id, occurrence:1, completed:true });
  const result = await f.post('/api/productivity/check', { workspaceId:action.workspaceId, datasetId:action.datasetId, expectation:expected.data });
  assert.equal(result.data.match, true);
  assert.equal(f.app.db.productivity().tasks[0].plan.ended, true);
  assert.equal(f.app.db.productivity().tasks[0].completed, true);
  assert.equal(f.app.db.productivity().tasks[0].nextDue, null);
  assert.notEqual((await f.edit('todo.setCompleted', { id, occurrence:1, completed:true })).status, 200);
});
