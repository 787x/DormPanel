import assert from 'node:assert/strict'
import vm from 'node:vm'
import { readFileSync } from 'node:fs'

const ctx = { nativeUUID: () => crypto.randomUUID(), nativeGB: () => null }
vm.runInNewContext(readFileSync('Generated/Domain.js', 'utf8'), ctx)
const run = (op, state, arg) => JSON.parse(ctx.runDomain(JSON.stringify({ op, state, arg })))

const zone = 'Asia/Shanghai'
const week1 = '2026-03-02'

// 1. Term profiles: multi-phase effective dates, overlap detection, cross-timezone, duplicate, preview
{
  const badOverlap = run('profilePreview', {}, {
    termKey: '2025-2026-2',
    timezone: 'Asia/Shanghai',
    week1Monday: week1,
    phases: [{
      effectiveFrom: week1,
      periods: [
        { periodNumber: 1, start: '08:00', end: '08:50' },
        { periodNumber: 2, start: '08:45', end: '09:35' },
      ],
    }],
  })
  assert.equal(badOverlap.valid, false)
  assert.equal(badOverlap.overlaps.length, 1)

  const summerWinterProfile = {
    termKey: '2025-2026-2',
    timezone: 'Asia/Shanghai',
    week1Monday: week1,
    phases: [
      {
        effectiveFrom: week1,
        periods: [
          { periodNumber: 1, start: '08:00', end: '08:45' },
          { periodNumber: 2, start: '08:55', end: '09:40' },
          { periodNumber: 3, start: '10:00', end: '10:45' },
          { periodNumber: 4, start: '10:55', end: '11:40' },
          { periodNumber: 5, start: '14:00', end: '14:45' },
          { periodNumber: 6, start: '14:55', end: '15:40' },
        ],
      },
      {
        effectiveFrom: '2026-05-01',
        periods: [
          { periodNumber: 1, start: '08:00', end: '08:45' },
          { periodNumber: 2, start: '08:55', end: '09:40' },
          { periodNumber: 3, start: '10:00', end: '10:45' },
          { periodNumber: 4, start: '10:55', end: '11:40' },
          { periodNumber: 5, start: '14:30', end: '15:15' },
          { periodNumber: 6, start: '15:25', end: '16:10' },
        ],
      },
    ],
  }
  const okPreview = run('profilePreview', {}, summerWinterProfile)
  assert.equal(okPreview.valid, true)
  let s = run('profile', {}, summerWinterProfile)
  s = run('duplicateProfile', s, { fromTermKey: '2025-2026-2', newTermKey: '2026-2027-1', week1Monday: '2026-09-07' })
  assert.equal(s.profiles.length, 2)
  assert.equal(s.profiles.find((p) => p.termKey === '2026-2027-1').phases[0].effectiveFrom, '2026-09-07')

  // Hubei CSV import with multi-phase profile
  const csvText = [
    '湖北大学个人课表',
    '学年学期：2025-2026-2',
    '节次,星期一,星期二,星期三,星期四,星期五',
    '"第一节(1,2小节)","高等数学\n1-12周[01-02节]\n教1-101\n王教授",,,,',
    '"第三节(5,6小节)",,,"大学物理\n1-12周[05-06节]\n教2-205\n李教授",,',
  ].join('\n')
  const csvB64 = Buffer.from(csvText, 'utf8').toString('base64')
  const impPreview = run('importPreview', s, { bytes: csvB64, name: 'hubei.csv' })
  assert.equal(impPreview.seriesCount, 2)
  assert.equal(impPreview.occurrenceCount, 24)
  assert.equal(impPreview.duplicateSource, null)

  s = run('import', s, { bytes: csvB64, name: 'hubei.csv', displayName: '2026春课表' })
  assert.equal(s.sources.length, 1)

  // Duplicate import detection
  const dupPreview = run('importPreview', s, { bytes: csvB64, name: 'hubei.csv' })
  assert.equal(dupPreview.duplicateSource.id, s.sources[0].id)
  assert.equal(dupPreview.replaceImpacts[s.sources[0].id].identical, true)

  // Verify phase shift on May 1 (week 1: 14:00, week 10 May 6: 14:30)
  const w1Physics = run('view', s, { first: '2026-03-02', zone }).rows.find((r) => r.title === '大学物理')
  const w10Physics = run('view', s, { first: '2026-05-04', zone }).rows.find((r) => r.title === '大学物理')
  assert.equal(w1Physics.startMinute, 14 * 60)
  assert.equal(w10Physics.startMinute, 14 * 60 + 30)

  // Cross-timezone check (UTC is -8h from Asia/Shanghai)
  const w1Utc = run('view', s, { first: '2026-03-02', zone: 'UTC' }).rows.find((r) => r.title === '大学物理')
  assert.equal(w1Utc.startMinute, 6 * 60)

  // Profile change preview reports both imported period matches and immediate linked course shifts
  const mathSeries = s.imported.find((r) => r.title === '高等数学').seriesId
  const srcId = s.sources[0].id
  const sWithLinked = run('course', s, {
    sourceId: srcId,
    seriesId: mathSeries,
    anchorDate: null,
    patch: { timingMode: 'linked', periodStart: 1, periodEnd: 2 },
  })
  const shiftedProfile = structuredClone(summerWinterProfile)
  shiftedProfile.phases[0].periods[0].start = '08:10'
  shiftedProfile.phases[0].periods[1].end = '09:50'
  const shiftPreview = run('profilePreview', sWithLinked, shiftedProfile)
  assert.equal(shiftPreview.valid, true)
  assert.ok(shiftPreview.affectedCount >= 8)
  assert.ok(shiftPreview.sourcePeriodMatchCount >= 8)
  assert.equal(shiftPreview.linkedSources.length, 1)
}
console.log('Profiles, multi-phase, cross-timezone & CSV import preview OK')

// 2. Course management: grouping, null vs "" override semantics, slots, preview, batch, duplicate, safe delete
{
  let s = run('course', {}, { title: '数据结构', day: 2, startMinute: 480, endMinute: 570, location: '计科楼 301', teacher: '张老师', note: '带笔记本' })
  s = run('course', s, { title: '操作系统', day: 4, startMinute: 600, endMinute: 690, location: '计科楼 402' })
  const dsId = s.entries.find((e) => e.title === '数据结构').id
  const osId = s.entries.find((e) => e.title === '操作系统').id

  // Distinguish explicit empty string "" (masks baseline location) vs null (inherits baseline location)
  s = run('course', s, { sourceId: null, seriesId: dsId, anchorDate: null, patch: { location: '' } })
  let viewRow = run('view', s, { first: week1, zone }).rows.find((r) => r.seriesId === dsId)
  assert.equal(viewRow.location, '')
  assert.equal(s.classOverrides.find((o) => o.seriesId === dsId).location, '')

  // Reset location back to null -> inherits '计科楼 301'
  s = run('course', s, { sourceId: null, seriesId: dsId, anchorDate: null, patch: { location: null } })
  viewRow = run('view', s, { first: week1, zone }).rows.find((r) => r.seriesId === dsId)
  assert.equal(viewRow.location, '计科楼 301')

  // List, search, filter, sort
  const listAll = run('coursesList', s, { sort: 'title' })
  assert.equal(listAll.total, 2)
  const listMod = run('coursesList', s, { modifiedFilter: 'modified' })
  assert.equal(listMod.rows.length, 1)
  assert.equal(listMod.rows[0].title, '数据结构')

  // Course detail + canonical coursePreview & courseSave with common fields + slot + color
  const dsKey = listAll.rows.find((r) => r.title === '数据结构').key
  const detail = run('courseDetail', s, { key: dsKey })
  assert.equal(detail.originals.length, 1)
  assert.equal(detail.originals[0].location, '计科楼 301')

  const slotId = crypto.randomUUID()
  const edit = {
    target: { sourceId: null, series: [dsId] },
    slots: [{
      id: slotId,
      sourceId: null,
      ownerSeries: dsId,
      replacesSeries: dsId,
      week1,
      weeks: [1, 3, 5],
      weekday: 2,
      startMinute: 480,
      endMinute: 570,
      periodStart: 0,
      periodEnd: 0,
      enabled: true,
      title: '数据结构',
      location: '实验楼 102',
      teacher: '张教授',
      note: '单周实验',
    }],
    deleteIds: [],
    overrides: [],
    common: { teacher: '张教授' },
    colors: [{ seriesId: dsId, rgb: 0x0040ff }],
  }
  const prev = run('coursePreview', s, { edit })
  assert.ok(prev.total > 0)
  assert.equal(prev.unboundedLocal, true)

  // Stale expectedBusinessHash must be rejected
  assert.throws(() => run('courseSave', s, { edit, expectedBusinessHash: '0'.repeat(64) }), /重新预览/)
  s = run('courseSave', s, { edit, expectedBusinessHash: detail.businessHash })

  // Batch edit: reset color & unify note on both courses atomically
  s = run('batchCourseEdit', s, {
    edits: [
      { target: { sourceId: null, series: [dsId] }, common: { note: '期末闭卷' }, colors: [{ seriesId: dsId, rgb: null }] },
      { target: { sourceId: null, series: [osId] }, common: { note: '期末闭卷' }, colors: [{ seriesId: osId, rgb: 0xff0040 }] },
    ],
  })
  const afterBatch = run('coursesList', s, {})
  assert.equal(afterBatch.rows.find((r) => r.series.includes(dsId)).color.status, 'AUTO')
  assert.equal(afterBatch.rows.find((r) => r.series.includes(osId)).color.status, 'MANUAL')

  // Duplicate course -> new local entry + new slot ID, original untouched
  s = run('duplicateCourse', s, { sourceId: null, seriesId: dsId, titleSuffix: '（复制）' })
  assert.equal(s.entries.length, 3)
  const copyEntry = s.entries.find((e) => e.title.includes('（复制）'))
  assert.ok(copyEntry)
  assert.notEqual(copyEntry.id, dsId)

  // Link an academic item to dsId, then test safe delete enforcement & unbind preservation
  s = run('edit', s, {
    edits: [{
      action: 'create',
      value: {
        typeId: 'academic.item',
        kind: 'EXAM',
        title: '数据结构期中',
        due: { date: '2026-04-15', time: '09:00', offset: '+08:00' },
        note: '地点：教1-305\n闭卷',
        completed: false,
        course: { sourceId: null, seriesId: dsId },
      },
    }],
  })
  const impact = run('courseDeleteImpact', s, { sourceId: null, id: dsId })
  assert.equal(impact.canDeleteDirectly, false)
  assert.equal(impact.slots.length, 1)
  assert.equal(impact.linkedAcademics.length, 1)

  // Must refuse without explicit flags
  assert.throws(() => run('deleteCourseSafe', s, { id: dsId }), /共享时段规则/)
  assert.throws(() => run('deleteCourseSafe', s, { id: dsId, removeSlots: true }), /关联了 1 项作业或考试/)

  // Succeeds when explicitly confirmed; academic item is preserved and unbound!
  s = run('deleteCourseSafe', s, { id: dsId, removeSlots: true, unbindAcademics: true })
  assert.equal(s.entries.some((e) => e.id === dsId), false)
  const preservedExam = run('view', s, { first: week1, zone }).academics[0]
  assert.equal(preservedExam.title, '数据结构期中')
  assert.equal(preservedExam.course, null)
}
console.log('Course management, inheritance vs empty string, batch, duplicate & safe delete OK')

// 3. Todo v2: lists, move, reorder, exact time, interval/weekdays/monthEnd/until/count, skip, stop, stale occurrence
{
  let s = run('edit', {}, {
    edits: [
      { action: 'create', value: { typeId: 'todo.list', name: '学习' } },
      { action: 'create', value: { typeId: 'todo.list', name: '生活' } },
    ],
  })
  let v = run('view', s, { first: week1, zone })
  const listA = v.lists.find((l) => l.name === '学习').id
  const listB = v.lists.find((l) => l.name === '生活').id

  // Weekly recurring task on Mon/Wed/Fri with exact time + count=3
  s = run('edit', s, {
    edits: [
      {
        action: 'create',
        value: { typeId: 'todo.task', text: '背单词', completed: false, position: 0, listId: listA },
        plan: {
          anchor: { date: '2026-03-02', time: '21:30', offset: '+08:00' },
          priority: 'HIGH',
          repeat: 'WEEKLY',
          occurrence: 0,
          rule: { interval: 1, weekdays: (1 << 0) | (1 << 2) | (1 << 4), monthEnd: false, until: null, count: 3, zone: 'Asia/Shanghai' },
        },
      },
      {
        action: 'create',
        value: { typeId: 'todo.task', text: '交水电费', completed: false, position: 1, listId: listA },
        plan: {
          anchor: { date: '2026-01-31', time: null, offset: null },
          priority: 'NORMAL',
          repeat: 'MONTHLY',
          occurrence: 0,
          rule: { interval: 1, weekdays: 0, monthEnd: true, until: '2026-12-31', count: null, zone: null },
        },
      },
    ],
  })
  v = run('view', s, { first: week1, zone })
  const wordTask = v.tasks.find((t) => t.text === '背单词')
  const billTask = v.tasks.find((t) => t.text === '交水电费')
  assert.equal(wordTask.due.date, '2026-03-02')
  assert.equal(wordTask.due.time, '21:30')
  assert.equal(wordTask.nextDue.date, '2026-03-04')
  assert.equal(billTask.nextDue.date, '2026-02-28') // monthEnd!

  // Reorder tasks in listA
  s = run('reorderTasks', s, { listId: listA, orderedIds: [billTask.id, wordTask.id] })
  v = run('view', s, { first: week1, zone })
  assert.equal(v.tasks.find((t) => t.id === billTask.id).position, 0)
  assert.equal(v.tasks.find((t) => t.id === wordTask.id).position, 1)

  // Move task to listB preserving its plan
  s = run('moveTask', s, { id: billTask.id, targetListId: listB })
  v = run('view', s, { first: week1, zone })
  const movedBill = v.tasks.find((t) => t.id === billTask.id)
  assert.equal(movedBill.listId, listB)
  assert.equal(movedBill.plan.rule.monthEnd, true)

  // Occurrence-checked complete & stale occurrence rejection
  assert.throws(
    () => run('edit', s, { edits: [{ action: 'setTaskCompleted', id: wordTask.id, completed: true, occurrence: 1 }] }),
    /期次已变化/,
  )
  s = run('edit', s, { edits: [{ action: 'setTaskCompleted', id: wordTask.id, completed: true, occurrence: 0 }] })
  assert.equal(run('view', s, { first: week1, zone }).tasks.find((t) => t.id === wordTask.id).plan.occurrence, 1)

  // Skip occurrence 1 -> advances to occurrence 2 (2026-03-06, final)
  s = run('edit', s, { edits: [{ action: 'skipTask', id: wordTask.id, occurrence: 1 }] })
  let w2 = run('view', s, { first: week1, zone }).tasks.find((t) => t.id === wordTask.id)
  assert.equal(w2.plan.occurrence, 2)
  assert.equal(w2.due.date, '2026-03-06')

  // Stop repeat on billTask
  s = run('edit', s, { edits: [{ action: 'stopTaskRepeat', id: billTask.id, occurrence: 0 }] })
  assert.equal(run('view', s, { first: week1, zone }).tasks.find((t) => t.id === billTask.id).plan.repeat, 'NONE')

  // Rename & delete list (with exact taskIds)
  s = run('edit', s, { edits: [{ action: 'renameList', id: listB, name: '日常' }] })
  assert.equal(run('view', s, { first: week1, zone }).lists.find((l) => l.id === listB).name, '日常')
  s = run('edit', s, { edits: [{ action: 'deleteList', id: listB, taskIds: [billTask.id] }] })
  assert.equal(run('view', s, { first: week1, zone }).lists.some((l) => l.id === listB), false)
}
console.log('Todo v2 lists, move, reorder, recurrence, skip & stop OK')

// 4. Memo long-text conflict copy via fieldMerge replay
{
  const base = run('edit', {}, {
    edits: [{ action: 'create', value: { typeId: 'memo.text', title: '复习提纲', body: '第一章：进程管理\n'.repeat(100) } }],
  })
  const memoId = run('view', base, { first: week1, zone }).memos[0].id
  const local = run('edit', base, {
    edits: [{ action: 'editMemo', id: memoId, body: '本地长文本更新：\n' + 'A'.repeat(2000) }],
  })
  const remote = run('edit', base, {
    edits: [{ action: 'editMemo', id: memoId, body: '远端长文本更新：\n' + 'B'.repeat(2000) }],
  })
  const merged = run('replay', local, { base, remote })
  const memos = run('view', merged, { first: week1, zone }).memos
  assert.equal(memos.length, 2)
  assert.ok(memos.some((m) => m.title.includes('冲突副本') && m.body.includes('本地长文本更新')))
  assert.ok(memos.some((m) => m.title === '复习提纲' && m.body.includes('远端长文本更新')))
}
console.log('Memo long-text conflict copy OK')

// 5. Calendar events, day adjustment preview, ICS export preview, range projection & failed import rollback
{
  let s = run('course', {}, { title: '离散数学', day: 1, startMinute: 480, endMinute: 570, location: '教3-101' })
  const startMs = Date.parse('2026-03-04T06:00:00Z')
  const endMs = Date.parse('2026-03-04T07:30:00Z')
  s = run('upsertEvent', s, { title: '班会', start: startMs, end: endMs, note: '教学楼 501' })
  assert.equal(run('view', s, { first: week1, zone }).events.length, 1)

  const adjPrev = run('adjustPreview', s, { date: '2026-03-02', mode: 'none', weekday: 0, zone })
  assert.equal(adjPrev.before.length, 1)
  assert.equal(adjPrev.after.length, 0)

  const icsPrev = run('icsPreview', s, { start: '2026-03-02', end: '2026-03-08', zone, includeEvents: true })
  assert.equal(icsPrev.courseCount, 1)
  assert.equal(icsPrev.eventCount, 1)
  assert.ok(icsPrev.ics.includes('SUMMARY:离散数学'))
  assert.ok(icsPrev.ics.includes('SUMMARY:班会'))

  const range = run('projectRange', s, { start: '2026-03-02', end: '2026-03-22', zone })
  assert.equal(range.weeks.length, 3)
  assert.equal(range.events.length, 1)

  // Import source replacement diff & failure rollback:
  // (a) ICS import & replace diff preview (including override invalidation detection)
  const ics1 = run('ics', s, { start: '2026-03-02', end: '2026-03-08', zone, includeEvents: false })
  s = run('import', s, { bytes: Buffer.from(ics1).toString('base64'), name: 'a.ics', displayName: '来源A' })
  const srcId = s.sources[0].id
  const impSeries = s.imported[0].seriesId
  s = run('course', s, { sourceId: srcId, seriesId: impSeries, anchorDate: null, patch: { note: '旧覆盖' } })
  const otherState = run('course', {}, { title: '全新课程', day: 3, startMinute: 600, endMinute: 690 })
  const ics2 = run('ics', otherState, { start: '2026-03-02', end: '2026-03-08', zone, includeEvents: false })
  const icsReplacePrev = run('importPreview', s, { bytes: Buffer.from(ics2).toString('base64'), name: 'b.ics' })
  assert.equal(icsReplacePrev.replaceImpacts[srcId].addedSeriesCount, 1)
  assert.equal(icsReplacePrev.replaceImpacts[srcId].removedSeriesCount, 1)
  assert.equal(icsReplacePrev.replaceImpacts[srcId].invalidatedOverrides.length, 1)

  // (b) CSV source replacement rollback with linked academic.item (explicit unbind preserves homework) and course.schedule
  let sCsv = run('profile', {}, {
    termKey: '2025-2026-2',
    timezone: zone,
    week1Monday: week1,
    phases: [{ effectiveFrom: week1, periods: [{ periodNumber: 1, start: '08:00', end: '08:45' }, { periodNumber: 2, start: '08:55', end: '09:40' }] }],
  })
  const csvA = Buffer.from('湖北大学个人课表\n学年学期：2025-2026-2\n节次,星期一,星期二,星期三,星期四,星期五\n"第一节(1,2小节)","线代\n1-4周[01-02节]\n教1-101",,,,', 'utf8').toString('base64')
  const csvB = Buffer.from('湖北大学个人课表\n学年学期：2025-2026-2\n节次,星期一,星期二,星期三,星期四,星期五\n"第一节(1,2小节)","概率论\n1-4周[01-02节]\n教1-202",,,,', 'utf8').toString('base64')
  sCsv = run('import', sCsv, { bytes: csvA, name: 'a.csv', displayName: 'CSV来源' })
  const csvSrcId = sCsv.sources[0].id
  const csvSeries = sCsv.imported[0].seriesId
  sCsv = run('edit', sCsv, {
    edits: [{
      action: 'create',
      value: {
        typeId: 'academic.item',
        kind: 'HOMEWORK',
        title: '线代作业1',
        due: { date: '2026-03-10', time: null, offset: null },
        note: null,
        completed: false,
        course: { sourceId: csvSrcId, seriesId: csvSeries },
      },
    }],
  })
  const csvPrevAc = run('importPreview', sCsv, { bytes: csvB, name: 'b.csv' })
  assert.equal(csvPrevAc.replaceImpacts[csvSrcId].affectedAcademics.length, 1)
  // Without explicit unbind, replacement MUST fail cleanly
  assert.throws(() => run('import', sCsv, { bytes: csvB, name: 'b.csv', target: csvSrcId }), /课程关联不存在/)
  // With explicit unbindOrphanedAcademics, replacement succeeds and preserves the homework unbound
  const csvReplaced = run('import', sCsv, {
    bytes: csvB,
    name: 'b.csv',
    displayName: 'CSV来源',
    target: csvSrcId,
    unbindOrphanedAcademics: true,
  })
  assert.equal(run('view', csvReplaced, { first: week1, zone }).academics[0].course, null)

  // Add a course.schedule slot -> replacement MUST fail cleanly
  const sCsvSlot = run('slot', sCsv, {
    sourceId: csvSrcId,
    ownerSeries: csvSeries,
    week1,
    weeks: [1, 2],
    weekday: 5,
    startMinute: 600,
    endMinute: 660,
    replace: false,
    title: '线代习题课',
  })
  const csvPrevSlot = run('importPreview', sCsvSlot, { bytes: csvB, name: 'b.csv' })
  assert.equal(csvPrevSlot.replaceImpacts[csvSrcId].affectedSlots.length, 1)
  assert.throws(() => run('import', sCsvSlot, { bytes: csvB, name: 'b.csv', target: csvSrcId, unbindOrphanedAcademics: true }), /已消失/)

  // Delete calendar event
  const evId = s.events[0].id
  s = run('deleteEvent', s, { id: evId })
  assert.equal(s.events.length, 0)
}
console.log('Events, adjustments preview, ICS/range export & failed import rollback OK')
console.log('ALL STAGE C BRIDGE TESTS PASSED')
