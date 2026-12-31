import { Temporal } from '@js-temporal/polyfill'
import { courses, previewCourse } from '../../fnos-app/src/course-management.mjs'
import { Workspace } from '../../fnos-app/src/workspace.mjs'
import { scheduleRecord, scheduleSlots } from '../../fnos-app/src/shared-course-schedule.mjs'
import { academicCourses } from '../../fnos-app/src/productivity-dates.mjs'
import { display as displayColor, identity as colorIdentity } from '../../fnos-app/src/shared-course-colors.mjs'
import { businessHash } from '../../fnos-app/src/v3-protocol.mjs'
import { assignColors, segments } from './grid.js'
import * as d from '../../sync-server/src/domain.mjs'
import * as ops from '../../sync-server/src/state-ops.mjs'

function makeDb(state) {
  const db = {
    frame: {
      local: state,
      revision: 0,
      datasetId: null,
      conflict: null,
      v3: { binding: { format: 4 } },
    },
    courseScheduleCandidate: Workspace.prototype.courseScheduleCandidate,
    courseEditCandidate: Workspace.prototype.courseEditCandidate,
    previewCourseEdit(edit, expected = 0) {
      const next = this.courseEditCandidate(this.frame.local, edit)
      return { state: next, businessHash: businessHash(next), expectedRevision: expected }
    },
  }
  return db
}

function summarizeImportedSeries(state, sourceId, seriesId) {
  const items = state.imported
    .filter((r) => r.sourceId === sourceId && r.seriesId === seriesId)
    .sort((a, b) => Number(a.start) - Number(b.start) || a.id.localeCompare(b.id))
  if (!items.length) return null
  const first = items[0]
  const startDt = Temporal.Instant.fromEpochMilliseconds(Number(first.start)).toZonedDateTimeISO(first.timezone)
  const endDt = Temporal.Instant.fromEpochMilliseconds(Number(first.end)).toZonedDateTimeISO(first.timezone)
  const weekdays = [...new Set(items.map((r) => Temporal.Instant.fromEpochMilliseconds(Number(r.start)).toZonedDateTimeISO(r.timezone).dayOfWeek))].sort((a, b) => a - b)
  const titles = [...new Set(items.map((r) => r.title))]
  return {
    sourceId,
    seriesId,
    title: first.title,
    ambiguousTitles: titles.length > 1 ? titles : [],
    location: first.location,
    description: first.description,
    periodLabel: first.periodLabel,
    timezone: first.timezone,
    day: startDt.dayOfWeek,
    weekdays,
    startMinute: startDt.hour * 60 + startDt.minute,
    endMinute: endDt.hour * 60 + endDt.minute,
    occurrenceCount: items.length,
    firstStart: Number(items[0].start),
    lastEnd: Number(items[items.length - 1].end),
  }
}

export function listCourses(state, arg = {}) {
  const db = makeDb(state)
  const allRows = []
  let offset = 0
  let meta = null
  while (true) {
    const page = courses(db, { offset, limit: 100 })
    if (!meta) meta = { businessHash: page.businessHash, supported: page.supported }
    allRows.push(...page.rows)
    if (page.next === null || allRows.length >= 2000) break
    offset = page.next
  }

  const slots = scheduleSlots(state)
  const academics = ops.readProductivityData(state).academics
  const search = String(arg.search ?? '').trim().toLowerCase()
  const sourceFilter = arg.sourceFilter ?? 'all'
  const modifiedFilter = arg.modifiedFilter ?? 'all'
  const sortBy = arg.sort ?? 'title'

  const enriched = allRows.map((g) => {
    const seriesSet = new Set(g.series)
    const ownedSlots = slots.filter((s) => s.sourceId === g.sourceId && seriesSet.has(s.ownerSeries))
    const ownedOverrides = state.classOverrides.filter(
      (o) => o.sourceId === g.sourceId && seriesSet.has(o.seriesId),
    )
    const allWeeksOverrides = ownedOverrides.filter((o) => o.anchorDate === null)
    const singleOverrides = ownedOverrides.filter((o) => o.anchorDate !== null)
    const linkedAcademics = academics.filter(
      (a) => a.course && a.course.sourceId === g.sourceId && seriesSet.has(a.course.seriesId),
    )
    const hasReplacement = ownedSlots.some((s) => s.replacesSeries !== null)
    const allSuppressed = g.series.every((sid) =>
      ownedSlots.some((s) => s.replacesSeries === sid && !s.enabled),
    )
    const modified = ownedOverrides.length > 0 || ownedSlots.length > 0

    let originalTitle = g.title
    let baseLocation = ''
    let daySummary = ''
    const firstSeries = g.series[0]
    if (g.sourceId === null) {
      const entry = state.entries.find((e) => e.id === firstSeries)
      if (entry) {
        originalTitle = entry.title
        baseLocation = entry.location
        daySummary = `周${'一二三四五六日'[entry.day - 1]} ${String(Math.floor(entry.startMinute / 60)).padStart(2, '0')}:${String(entry.startMinute % 60).padStart(2, '0')}`
      }
    } else {
      const summary = summarizeImportedSeries(state, g.sourceId, firstSeries)
      if (summary) {
        originalTitle = summary.title
        baseLocation = summary.location
        daySummary = `周${'一二三四五六日'[summary.day - 1]} ${String(Math.floor(summary.startMinute / 60)).padStart(2, '0')}:${String(summary.startMinute % 60).padStart(2, '0')}`
      }
    }
    const ov = allWeeksOverrides[0]
    const teacher = ov?.teacher ?? ownedSlots.find((s) => s.teacher)?.teacher ?? ''
    const location = ov?.location ?? baseLocation
    const note = ov?.note ?? ownedSlots.find((s) => s.note)?.note ?? ''

    return {
      ...g,
      originalTitle,
      location,
      teacher,
      note,
      daySummary,
      modified,
      hasSlots: ownedSlots.length > 0,
      sharedSlotCount: ownedSlots.length,
      hasReplacement,
      allSuppressed,
      hasCustomColor: g.color.status === 'MANUAL',
      overrideCount: ownedOverrides.length,
      singleOverrideCount: singleOverrides.length,
      academicCount: linkedAcademics.length,
    }
  })

  let filtered = enriched
  if (sourceFilter === 'local') {
    filtered = filtered.filter((r) => r.sourceId === null)
  } else if (sourceFilter !== 'all' && sourceFilter !== '') {
    filtered = filtered.filter((r) => r.sourceId === sourceFilter)
  }

  switch (modifiedFilter) {
    case 'modified':
      filtered = filtered.filter((r) => r.modified)
      break
    case 'unmodified':
      filtered = filtered.filter((r) => !r.modified)
      break
    case 'hasSlots':
      filtered = filtered.filter((r) => r.hasSlots)
      break
    case 'suppressed':
      filtered = filtered.filter((r) => r.hasReplacement)
      break
    case 'customColor':
      filtered = filtered.filter((r) => r.hasCustomColor)
      break
    default:
      break
  }

  if (search) {
    filtered = filtered.filter((r) =>
      [r.title, r.originalTitle, r.source, r.teacher, r.location, r.note].some((v) =>
        String(v ?? '').toLowerCase().includes(search),
      ),
    )
  }

  filtered.sort((a, b) => {
    if (sortBy === 'source') {
      return a.source.localeCompare(b.source, 'zh') || a.title.localeCompare(b.title, 'zh')
    }
    if (sortBy === 'slots') {
      return b.slotCount - a.slotCount || a.title.localeCompare(b.title, 'zh')
    }
    if (sortBy === 'modified') {
      return Number(b.modified) - Number(a.modified) || b.overrideCount - a.overrideCount || a.title.localeCompare(b.title, 'zh')
    }
    return a.title.localeCompare(b.title, 'zh') || a.key.localeCompare(b.key)
  })

  return {
    ...meta,
    total: enriched.length,
    filteredTotal: filtered.length,
    rows: filtered,
    sources: state.sources.map((s) => ({
      id: s.id,
      displayName: s.displayName,
      filename: s.filename,
      termKey: s.termKey,
      occurrenceCount: s.occurrenceCount,
    })),
  }
}

export function getCourseDetail(state, arg = {}) {
  const db = makeDb(state)
  const detail = courses(db, {
    key: arg.key,
    offset: arg.offset ?? 0,
    limit: arg.limit ?? 100,
  })
  const g = detail.course
  const seriesSet = new Set(g.series)
  const originals = g.series.map((seriesId) => {
    if (g.sourceId === null) {
      const e = state.entries.find((x) => x.id === seriesId)
      return e
        ? {
            sourceId: null,
            seriesId: e.id,
            title: e.title,
            location: e.location,
            day: e.day,
            weekdays: [e.day],
            startMinute: e.startMinute,
            endMinute: e.endMinute,
            occurrenceCount: 0,
            description: '',
            periodLabel: null,
            timezone: null,
          }
        : null
    }
    return summarizeImportedSeries(state, g.sourceId, seriesId)
  }).filter(Boolean)

  const singleOverrides = state.classOverrides.filter(
    (o) => o.anchorDate !== null && o.sourceId === g.sourceId && seriesSet.has(o.seriesId),
  )
  const linkedAcademics = ops.readProductivityData(state).academics.filter(
    (a) => a.course && a.course.sourceId === g.sourceId && seriesSet.has(a.course.seriesId),
  )
  const sourceDetail = g.sourceId ? state.sources.find((s) => s.id === g.sourceId) ?? null : null
  const profile = sourceDetail
    ? state.profiles.find((p) => p.termKey === d.termKey(sourceDetail)) ?? null
    : null

  return {
    ...detail,
    originals,
    singleOverrides,
    linkedAcademics,
    sourceDetail,
    profile,
  }
}

export function previewCourseOp(state, arg = {}) {
  const db = makeDb(state)
  return previewCourse(db, arg.edit, 0)
}

export function saveCourseOp(state, arg = {}) {
  if (arg.expectedBusinessHash) {
    d.ensure(
      businessHash(state) === arg.expectedBusinessHash,
      '课表在预览后已发生变化，请重新预览后再保存',
    )
  }
  const db = makeDb(state)
  const next = db.courseEditCandidate(state, arg.edit)
  return d.parseAndValidateState(next)
}

export function batchCourseOp(state, arg = {}) {
  const edits = arg.edits
  d.ensure(Array.isArray(edits) && edits.length > 0 && edits.length <= 100, '批量操作范围须为 1–100 门课程')
  let next = d.cloneState(state)
  for (const edit of edits) {
    const db = makeDb(next)
    next = db.courseEditCandidate(next, edit)
  }
  return d.parseAndValidateState(next)
}

export function duplicateCourseOp(state, arg = {}) {
  const sourceId = arg.sourceId ?? null
  const seriesId = String(arg.seriesId ?? '')
  const suffix = String(arg.titleSuffix ?? '（副本）')
  d.ensure(seriesId.length > 0, '缺少课程身份')

  let baseTitle = ''
  let baseLocation = ''
  let day = 1
  let startMinute = 480
  let endMinute = 570
  if (sourceId === null) {
    const entry = state.entries.find((e) => e.id === seriesId)
    d.ensure(entry, '待复制的本地课程不存在')
    baseTitle = entry.title
    baseLocation = entry.location
    day = entry.day
    startMinute = entry.startMinute
    endMinute = entry.endMinute
  } else {
    const summary = summarizeImportedSeries(state, sourceId, seriesId)
    d.ensure(summary, '待复制的导入课程不存在')
    baseTitle = summary.title
    baseLocation = summary.location
    day = summary.day
    startMinute = summary.startMinute
    endMinute = summary.endMinute > summary.startMinute ? summary.endMinute : Math.min(1439, summary.startMinute + 45)
  }

  const ov = state.classOverrides.find(
    (o) => o.sourceId === sourceId && o.seriesId === seriesId && o.anchorDate === null,
  )
  const title = ((ov?.title ?? baseTitle) + suffix).trim()
  const location = ov?.location ?? baseLocation
  const finalDay = ov?.weekday ?? day
  const finalStart = ov?.timingMode === 'custom' && ov.startMinute != null ? ov.startMinute : startMinute
  const finalEnd = ov?.timingMode === 'custom' && ov.endMinute != null ? ov.endMinute : endMinute

  const created = ops.upsertLocalEntry(state, {
    title,
    location,
    day: finalDay,
    startMinute: finalStart,
    endMinute: finalEnd,
  })
  let next = created.state
  const newId = created.id

  if (ov && (ov.teacher !== null || ov.note !== null)) {
    next = ops.upsertOverride(next, {
      sourceId: null,
      seriesId: newId,
      anchorDate: null,
      teacher: ov.teacher,
      note: ov.note,
    })
  }

  const colorInfo = displayColor(state, sourceId, seriesId)
  if (colorInfo.status === 'MANUAL') {
    next = ops.setCourseColor(next, { sourceId: null, seriesId: newId, rgb: colorInfo.rgb })
  }

  const ownedSlots = scheduleSlots(state).filter(
    (s) => s.sourceId === sourceId && s.ownerSeries === seriesId,
  )
  if (ownedSlots.length) {
    let records = d.wireRecords(next.sharedRecords)
    for (const slot of ownedSlots) {
      const cloned = scheduleRecord({
        ...slot,
        id: nativeUUID(),
        sourceId: null,
        ownerSeries: newId,
        replacesSeries: slot.replacesSeries ? newId : null,
        periodStart: 0,
        periodEnd: 0,
        title: slot.title === (ov?.title ?? baseTitle) ? title : slot.title,
      })
      records = d.registry.replace(records, cloned)
    }
    next.sharedRecords = d.durableRecords(records)
  }

  return d.parseAndValidateState(next)
}

export function courseDeleteImpact(state, arg = {}) {
  const sourceId = arg.sourceId ?? null
  const series = Array.isArray(arg.series) ? arg.series : arg.id ? [arg.id] : []
  d.ensure(series.length > 0, '缺少目标课程身份')
  const set = new Set(series)
  const slots = scheduleSlots(state).filter((s) => s.sourceId === sourceId && set.has(s.ownerSeries))
  const linkedAcademics = ops.readProductivityData(state).academics.filter(
    (a) => a.course && a.course.sourceId === sourceId && set.has(a.course.seriesId),
  )
  const overridesCount = state.classOverrides.filter(
    (o) => o.sourceId === sourceId && set.has(o.seriesId),
  ).length
  const hasColor = series.some((sid) => {
    try {
      return displayColor(state, sourceId, sid).status === 'MANUAL'
    } catch {
      return false
    }
  })
  return {
    slots,
    linkedAcademics,
    overridesCount,
    hasColor,
    canDeleteDirectly: sourceId === null && slots.length === 0 && linkedAcademics.length === 0,
  }
}

export function deleteCourseSafe(state, arg = {}) {
  const ids = Array.isArray(arg.ids) ? arg.ids : [arg.id]
  d.ensure(ids.length > 0 && ids.every((x) => typeof x === 'string' && x.length > 0), '缺少课程 ID')
  const removeSlots = Boolean(arg.removeSlots)
  const unbindAcademics = Boolean(arg.unbindAcademics)
  let next = d.cloneState(state)

  for (const id of ids) {
    d.ensure(next.entries.some((e) => e.id === id), '待删除的本地课程不存在')
    const ownedSlots = scheduleSlots(next).filter((s) => s.sourceId === null && s.ownerSeries === id)
    if (ownedSlots.length > 0) {
      d.ensure(
        removeSlots,
        `该课程仍有 ${ownedSlots.length} 条共享时段规则（含停用规则），请先确认移除规则后再删除课程`,
      )
      let records = d.wireRecords(next.sharedRecords)
      for (const s of ownedSlots) {
        records = d.registry.remove(records, 'course.schedule', s.id)
      }
      next.sharedRecords = d.durableRecords(records)
    }

    const linked = ops.readProductivityData(next).academics.filter(
      (a) => a.course && a.course.sourceId === null && a.course.seriesId === id,
    )
    if (linked.length > 0) {
      d.ensure(
        unbindAcademics,
        `该课程关联了 ${linked.length} 项作业或考试，请确认解绑后保留这些事项再删除`,
      )
      for (const item of linked) {
        next = ops.applyProductivityEdit(next, {
          action: 'editAcademic',
          value: { ...item, course: null },
        })
      }
    }

    // Remove color record cleanly before deleting parent entry
    const colorId = colorIdentity(next, null, id)
    const colorRecs = d.wireRecords(next.sharedRecords).filter(
      (r) => !(r.typeId === 'course.color' && r.recordId === colorId),
    )
    next.sharedRecords = d.durableRecords(colorRecs)
    next = ops.deleteLocalEntry(next, id)
  }

  return d.parseAndValidateState(next)
}

export function sourceDeleteImpact(state, arg = {}) {
  const id = String(arg.id ?? '')
  const source = state.sources.find((s) => s.id === id)
  d.ensure(source, '导入来源不存在')
  const occurrences = state.imported.filter((r) => r.sourceId === id)
  const seriesCount = new Set(occurrences.map((r) => r.seriesId)).size
  const overridesCount = state.classOverrides.filter((o) => o.sourceId === id).length
  const slots = scheduleSlots(state).filter((s) => s.sourceId === id)
  const linkedAcademics = ops.readProductivityData(state).academics.filter(
    (a) => a.course && a.course.sourceId === id,
  )
  return {
    source,
    occurrenceCount: occurrences.length,
    seriesCount,
    overridesCount,
    slots,
    linkedAcademics,
    canDeleteDirectly: slots.length === 0 && linkedAcademics.length === 0,
  }
}

export function deleteSourceSafe(state, arg = {}) {
  const id = String(arg.id ?? '')
  const removeSlots = Boolean(arg.removeSlots)
  const unbindAcademics = Boolean(arg.unbindAcademics)
  let next = d.cloneState(state)
  d.ensure(next.sources.some((s) => s.id === id), '导入来源不存在')

  const slots = scheduleSlots(next).filter((s) => s.sourceId === id)
  if (slots.length > 0) {
    d.ensure(
      removeSlots,
      `该来源仍有 ${slots.length} 条共享时段规则引用，请先确认移除受影响规则后再删除来源`,
    )
    let records = d.wireRecords(next.sharedRecords)
    for (const s of slots) {
      records = d.registry.remove(records, 'course.schedule', s.id)
    }
    next.sharedRecords = d.durableRecords(records)
  }

  const linked = ops.readProductivityData(next).academics.filter(
    (a) => a.course && a.course.sourceId === id,
  )
  if (linked.length > 0) {
    d.ensure(
      unbindAcademics,
      `该来源关联了 ${linked.length} 项作业或考试，请确认解绑并保留这些事项后再删除来源`,
    )
    for (const item of linked) {
      next = ops.applyProductivityEdit(next, {
        action: 'editAcademic',
        value: { ...item, course: null },
      })
    }
  }

  return ops.deleteSource(next, id)
}

export function coursePatchEdit(state, arg = {}) {
  // Supports explicit 3-state semantics in arg.patch:
  //   key omitted (undefined) -> keep existing override value
  //   key === null -> clear override (inherit baseline)
  //   key === "" -> explicit empty string override (mask baseline)
  //   key === "value" -> explicit string override
  let s = d.cloneState(state)
  let id = arg.seriesId
  const sourceId = arg.sourceId ?? null
  const anchorDate = arg.anchorDate ?? null

  if (!id) {
    const r = ops.upsertLocalEntry(s, arg)
    s = r.state
    id = r.id
    if (arg.teacher !== undefined || arg.note !== undefined) {
      s = ops.upsertOverride(s, {
        sourceId: null,
        seriesId: id,
        anchorDate: null,
        teacher: arg.teacher ?? null,
        note: arg.note ?? null,
      })
    }
    return arg.rgb === undefined
      ? s
      : ops.setCourseColor(s, { seriesId: arg.colorSeriesId ?? id, sourceId: null, rgb: arg.rgb })
  }

  if (arg.reset) {
    s = ops.upsertOverride(s, { sourceId, seriesId: id, anchorDate, reset: true })
    return arg.rgb === undefined
      ? s
      : ops.setCourseColor(s, { seriesId: arg.colorSeriesId ?? id, sourceId, rgb: arg.rgb })
  }

  if (arg.patch && typeof arg.patch === 'object') {
    const patch = arg.patch
    if (anchorDate && patch.date) {
      d.ensure(d.monday(anchorDate) === d.monday(patch.date), '单次调课需在同一周内')
    }
    const old = s.classOverrides.find(
      (x) => x.seriesId === id && x.sourceId === sourceId && x.anchorDate === anchorDate,
    )
    const fields = ['title', 'weekday', 'date', 'periodStart', 'periodEnd', 'timingMode', 'startMinute', 'endMinute', 'location', 'teacher', 'note']
    const merged = {}
    for (const k of fields) {
      merged[k] = Object.hasOwn(patch, k) ? patch[k] : (old?.[k] ?? null)
    }
    if (Object.hasOwn(patch, 'timingMode')) {
      if (patch.timingMode === 'custom') {
        merged.periodStart = null
        merged.periodEnd = null
      } else if (patch.timingMode === 'linked') {
        merged.startMinute = null
        merged.endMinute = null
      } else if (patch.timingMode === null) {
        merged.startMinute = null
        merged.endMinute = null
        merged.periodStart = null
        merged.periodEnd = null
      }
    }
    const allNull = fields.every((k) => merged[k] === null)
    s = ops.upsertOverride(s, allNull
      ? { sourceId, seriesId: id, anchorDate, reset: true }
      : { sourceId, seriesId: id, anchorDate, ...merged })
    if (anchorDate === null && ['weekday', 'timingMode', 'startMinute', 'endMinute', 'periodStart', 'periodEnd'].some((k) => Object.hasOwn(patch, k))) {
      d.validateLinkedCourseOverrides(s, sourceId, [id])
    }
  }

  return arg.rgb === undefined
    ? s
    : ops.setCourseColor(s, { seriesId: arg.colorSeriesId ?? id, sourceId, rgb: arg.rgb })
}

export function previewProfileOp(state, arg = {}) {
  const errors = []
  const overlaps = []
  const tk = String(arg.termKey ?? '').trim()
  if (!tk) errors.push('学期标识不能为空')

  let nextState = null
  if (!arg.remove) {
    try {
      d.zone(String(arg.timezone || 'Asia/Shanghai'))
    } catch (e) {
      errors.push('时区无效：' + e.message)
    }
    try {
      const m = d.date(String(arg.week1Monday ?? ''))
      if (m.dayOfWeek !== 1) errors.push('第一教学周开始日期应为星期一')
    } catch (e) {
      errors.push('第一周日期无效：' + e.message)
    }
    const phases = Array.isArray(arg.phases) ? arg.phases : []
    if (!phases.length) errors.push('至少需要一个作息阶段')
    const seenDates = new Set()
    for (const ph of phases) {
      const eff = String(ph.effectiveFrom ?? '')
      try {
        d.date(eff)
      } catch {
        errors.push(`阶段生效日期无效：${eff}`)
      }
      if (seenDates.has(eff)) errors.push(`存在重复的生效日期：${eff}`)
      seenDates.add(eff)
      const periods = Array.isArray(ph.periods) ? ph.periods : []
      if (!periods.length) errors.push(`阶段 ${eff} 至少需要一个节次`)
      let prevEnd = -1
      const seenNums = new Set()
      for (const p of periods) {
        const num = Number(p.periodNumber)
        if (!Number.isInteger(num) || num < 1 || num > 30) {
          errors.push(`阶段 ${eff} 节次编号须在 1–30 之间`)
        }
        if (seenNums.has(num)) errors.push(`阶段 ${eff} 存在重复节次编号：第 ${num} 节`)
        seenNums.add(num)
        const sm = parseHHMM(p.start)
        const em = parseHHMM(p.end)
        if (sm === null || em === null || em <= sm) {
          errors.push(`阶段 ${eff} 第 ${num} 节时间无效（${p.start}–${p.end}）`)
        } else {
          if (sm < prevEnd) {
            overlaps.push(`阶段 ${eff} 第 ${num} 节（${p.start}–${p.end}）与上一节重叠`)
          }
          prevEnd = Math.max(prevEnd, em)
        }
      }
    }
  }

  let brokenSlots = []
  if (!errors.length && !overlaps.length) {
    try {
      nextState = ops.upsertProfile(state, arg)
    } catch (e) {
      errors.push(e.message)
      // Also surface linked slots referencing this term
      const matchingSourceIds = new Set(
        state.sources.filter((s) => d.termKey(s) === tk).map((s) => s.id),
      )
      brokenSlots = scheduleSlots(state)
        .filter((s) => s.enabled && s.periodStart > 0 && matchingSourceIds.has(s.sourceId))
        .map((s) => ({ id: s.id, title: s.title, periodStart: s.periodStart, periodEnd: s.periodEnd }))
    }
  }

  const linkedSources = state.sources
    .filter((s) => d.termKey(s) === tk)
    .map((s) => ({ id: s.id, displayName: s.displayName, occurrenceCount: s.occurrenceCount }))

  const affectedSample = []
  let affectedCount = 0
  if (nextState) {
    const sampleWeeks = new Set()
    const baseProfile = state.profiles.find((p) => p.termKey === tk)
    const startMonday = arg.week1Monday || baseProfile?.week1Monday
    if (startMonday && /^\d{4}-\d{2}-\d{2}$/.test(startMonday)) {
      for (let w = 0; w < 24; w++) sampleWeeks.add(d.addDays(startMonday, w * 7))
    }
    for (const r of state.imported) {
      if (linkedSources.some((src) => src.id === r.sourceId)) {
        const dt = Temporal.Instant.fromEpochMilliseconds(Number(r.start)).toZonedDateTimeISO(r.timezone).toPlainDate()
        sampleWeeks.add(d.monday(dt.toString()))
      }
    }
    const zone = arg.timezone || baseProfile?.timezone || 'Asia/Shanghai'
    const weeksSorted = [...sampleWeeks].sort().slice(0, 32)
    for (const week of weeksSorted) {
      const beforeRows = d.projectWeek(state, week, zone)
      const afterRows = d.projectWeek(nextState, week, zone)
      const beforeMap = new Map(beforeRows.map((r) => [`${r.id}@${r.anchorDate}`, r]))
      const afterMap = new Map(afterRows.map((r) => [`${r.id}@${r.anchorDate}`, r]))
      for (const k of new Set([...beforeMap.keys(), ...afterMap.keys()])) {
        const a = beforeMap.get(k)
        const b = afterMap.get(k)
        if (!a || !b || a.start !== b.start || a.end !== b.end) {
          affectedCount++
          if (affectedSample.length < 50) {
            affectedSample.push({
              title: (b ?? a).title,
              date: (b ?? a).date,
              beforeTime: a ? `${fmtMin(a.startMinute)}–${fmtMin(a.endMinute)}` : '无',
              afterTime: b ? `${fmtMin(b.startMinute)}–${fmtMin(b.endMinute)}` : '无',
              periodLabel: (b ?? a).periodLabel ?? '',
            })
          }
        }
      }
    }
  }

  const baseProfile = state.profiles.find((p) => p.termKey === tk)
  let sourcePeriodMatchCount = 0
  if (linkedSources.length && !arg.remove && Array.isArray(arg.phases)) {
    const linkedIds = new Set(linkedSources.map((s) => s.id))
    const newPhases = [...arg.phases].sort((a, b) => String(a.effectiveFrom).localeCompare(String(b.effectiveFrom)))
    const oldPhases = baseProfile ? [...baseProfile.phases].sort((a, b) => a.effectiveFrom.localeCompare(b.effectiveFrom)) : []
    const findPeriod = (phases, dStr, num) => {
      const ph = phases.filter((p) => p.effectiveFrom <= dStr).at(-1)
      return ph?.periods?.find((p) => Number(p.periodNumber) === num) ?? null
    }
    const tz = String(arg.timezone || baseProfile?.timezone || 'Asia/Shanghai')
    for (const r of state.imported) {
      if (!linkedIds.has(r.sourceId) || !r.periodLabel) continue
      const nums = (r.periodLabel.match(/\d+/g) ?? []).map(Number)
      if (!nums.length) continue
      const dStr = Temporal.Instant.fromEpochMilliseconds(Number(r.start)).toZonedDateTimeISO(r.timezone || tz).toPlainDate().toString()
      const oA = findPeriod(oldPhases, dStr, nums[0]), oB = findPeriod(oldPhases, dStr, nums.at(-1))
      const nA = findPeriod(newPhases, dStr, nums[0]), nB = findPeriod(newPhases, dStr, nums.at(-1))
      if (!oA || !oB || !nA || !nB || oA.start !== nA.start || oB.end !== nB.end) {
        sourcePeriodMatchCount++
      }
    }
  }

  return {
    valid: errors.length === 0 && overlaps.length === 0,
    errors,
    overlaps,
    linkedSources,
    affectedCount,
    sourcePeriodMatchCount,
    affectedSample,
    brokenSlots,
  }
}

export function duplicateProfileOp(state, arg = {}) {
  const fromKey = String(arg.fromTermKey ?? '')
  const newKey = String(arg.newTermKey ?? '').trim()
  d.ensure(newKey.length > 0, '新学期标识不能为空')
  d.ensure(!state.profiles.some((p) => p.termKey === newKey), `学期 ${newKey} 已存在`)
  const src = state.profiles.find((p) => p.termKey === fromKey)
  d.ensure(src, '待复制的学期不存在')
  const week1 = String(arg.week1Monday || src.week1Monday)
  const tz = String(arg.timezone || src.timezone)
  const deltaDays = Temporal.PlainDate.from(src.week1Monday).until(Temporal.PlainDate.from(week1)).days
  const phases = src.phases.map((ph) => ({
    effectiveFrom: Temporal.PlainDate.from(ph.effectiveFrom).add({ days: deltaDays }).toString(),
    periods: ph.periods.map((p) => ({ ...p })),
  }))
  return ops.upsertProfile(state, { termKey: newKey, timezone: tz, week1Monday: week1, phases })
}

export function previewAdjustmentOp(state, arg = {}) {
  const targetDate = String(arg.date ?? '')
  d.date(targetDate)
  const zone = String(arg.zone || 'Asia/Shanghai')
  const weekStart = d.monday(targetDate)
  const beforeRows = d.projectWeek(state, weekStart, zone).filter((r) => r.date === targetDate)
  const next = ops.upsertDayAdjustment(state, arg)
  const afterRows = d.projectWeek(next, weekStart, zone).filter((r) => r.date === targetDate)
  return {
    date: targetDate,
    before: beforeRows.map((r) => ({ title: r.title, startMinute: r.startMinute, endMinute: r.endMinute, location: r.location })),
    after: afterRows.map((r) => ({ title: r.title, startMinute: r.startMinute, endMinute: r.endMinute, location: r.location })),
  }
}

export function moveTaskOp(state, arg = {}) {
  const id = String(arg.id ?? '')
  const targetListId = String(arg.targetListId ?? '')
  const rows = d.wireRecords(state.sharedRecords ?? [])
  const existing = rows.find((r) => r.typeId === d.TASK && r.recordId === id)
  d.ensure(existing, '待移动的任务不存在')
  const targetList = rows.find((r) => r.typeId === d.LIST && r.recordId === targetListId)
  d.ensure(targetList, '目标清单不存在')
  const task = d.decodeProductivity(existing)
  const targetTasks = rows
    .filter((r) => r.typeId === d.TASK && r.recordId !== id)
    .map(d.decodeProductivity)
    .filter((t) => t.listId === targetListId)
  const position = Number.isInteger(arg.position)
    ? arg.position
    : (targetTasks.reduce((m, t) => Math.max(m, t.position), -1) + 1)
  const updated = d.encodeProductivity({ ...task, listId: targetListId, position })
  const nextRows = d.registry.replace(rows, updated)
  d.registry.writable(nextRows)
  return d.parseAndValidateState({ ...state, sharedRecords: d.durableRecords(nextRows) })
}

export function reorderTasksOp(state, arg = {}) {
  const listId = String(arg.listId ?? '')
  const orderedIds = Array.isArray(arg.orderedIds) ? arg.orderedIds.map(String) : []
  d.ensure(orderedIds.length > 0 && new Set(orderedIds).size === orderedIds.length, '排序任务列表无效')
  let rows = d.wireRecords(state.sharedRecords ?? [])
  d.ensure(rows.some((r) => r.typeId === d.LIST && r.recordId === listId), '目标清单不存在')
  for (let i = 0; i < orderedIds.length; i++) {
    const rec = rows.find((r) => r.typeId === d.TASK && r.recordId === orderedIds[i])
    d.ensure(rec, '排序包含不存在的任务')
    const task = d.decodeProductivity(rec)
    d.ensure(task.listId === listId, '跨清单任务不能在同一列表排序')
    rows = d.registry.replace(rows, d.encodeProductivity({ ...task, position: i }))
  }
  d.registry.writable(rows)
  return d.parseAndValidateState({ ...state, sharedRecords: d.durableRecords(rows) })
}

export function importPreviewDetailed(state, arg = {}) {
  const raw = Buffer.from(arg.bytes, 'base64')
  const preview = d.previewImport(raw, arg.name, state)
  const incomingSeries = new Map()
  for (const occ of preview.occurrences) {
    if (!incomingSeries.has(occ.seriesId)) {
      incomingSeries.set(occ.seriesId, { seriesId: occ.seriesId, title: occ.title, count: 0 })
    }
    incomingSeries.get(occ.seriesId).count++
  }
  const duplicateSource = state.sources.find((s) => s.sha256 === preview.sha256) ?? null
  const firstStart = Math.min(...preview.occurrences.map((r) => Number(r.start)))
  const lastEnd = Math.max(...preview.occurrences.map((r) => Number(r.end)))
  const timezones = [...new Set(preview.occurrences.map((r) => r.timezone))].sort()

  const slots = scheduleSlots(state)
  const academics = ops.readProductivityData(state).academics
  const replaceImpacts = {}
  for (const src of state.sources) {
    const oldOccs = state.imported.filter((r) => r.sourceId === src.id)
    const oldSeries = new Map()
    for (const occ of oldOccs) {
      if (!oldSeries.has(occ.seriesId)) {
        oldSeries.set(occ.seriesId, { seriesId: occ.seriesId, title: occ.title, count: 0 })
      }
      oldSeries.get(occ.seriesId).count++
    }
    const addedSeries = [...incomingSeries.values()].filter((x) => !oldSeries.has(x.seriesId))
    const removedSeries = [...oldSeries.values()].filter((x) => !incomingSeries.has(x.seriesId))
    const keptSeries = [...incomingSeries.values()].filter((x) => oldSeries.has(x.seriesId))
    const invalidatedOverrides = state.classOverrides
      .filter((o) => o.sourceId === src.id && !incomingSeries.has(o.seriesId))
      .map((o) => ({
        seriesId: o.seriesId,
        anchorDate: o.anchorDate,
        title: o.title ?? oldSeries.get(o.seriesId)?.title ?? o.seriesId,
      }))
    const affectedSlots = slots
      .filter((s) => s.sourceId === src.id && !incomingSeries.has(s.ownerSeries))
      .map((s) => ({ id: s.id, title: s.title, ownerSeries: s.ownerSeries }))
    const affectedAcademics = academics
      .filter((a) => a.course && a.course.sourceId === src.id && !incomingSeries.has(a.course.seriesId))
      .map((a) => ({ id: a.id, kind: a.kind, title: a.title, seriesId: a.course.seriesId }))

    replaceImpacts[src.id] = {
      sourceId: src.id,
      displayName: src.displayName,
      identical: src.sha256 === preview.sha256,
      oldOccurrenceCount: oldOccs.length,
      newOccurrenceCount: preview.occurrences.length,
      addedSeriesCount: addedSeries.length,
      removedSeriesCount: removedSeries.length,
      keptSeriesCount: keptSeries.length,
      addedSample: addedSeries.slice(0, 20),
      removedSample: removedSeries.slice(0, 20),
      invalidatedOverrides,
      affectedSlots,
      affectedAcademics,
    }
  }

  return {
    filename: preview.filename,
    calendarName: preview.calendarName,
    termKey: preview.termKey,
    sha256: preview.sha256,
    occurrenceCount: preview.occurrences.length,
    seriesCount: incomingSeries.size,
    seriesSample: [...incomingSeries.values()].slice(0, 30),
    firstStart,
    lastEnd,
    timezones,
    warnings: preview.warnings,
    duplicateSource: duplicateSource
      ? { id: duplicateSource.id, displayName: duplicateSource.displayName }
      : null,
    sources: state.sources.map((s) => ({
      id: s.id,
      displayName: s.displayName,
      occurrenceCount: s.occurrenceCount,
    })),
    replaceImpacts,
  }
}

export function commitImportSafe(state, arg = {}) {
  const next = d.cloneState(state)
  const preview = d.previewImport(Buffer.from(arg.bytes, 'base64'), arg.name, next)
  const target = arg.target || undefined
  const displayName = String(arg.displayName || arg.name || preview.calendarName || '导入课表').trim()
  if (target && arg.unbindOrphanedAcademics) {
    const incomingSet = new Set(preview.occurrences.map((r) => r.seriesId))
    const orphans = ops.readProductivityData(next).academics.filter(
      (a) => a.course && a.course.sourceId === target && !incomingSet.has(a.course.seriesId),
    )
    let updated = next
    for (const item of orphans) {
      updated = ops.applyProductivityEdit(updated, {
        action: 'editAcademic',
        value: { ...item, course: null },
      })
    }
    d.commitImport(updated, preview, displayName, target)
    return d.parseAndValidateState(updated)
  }
  d.commitImport(next, preview, displayName, target)
  return d.parseAndValidateState(next)
}

export function icsPreviewOp(state, arg = {}) {
  const res = d.exportIcs(state, {
    start: arg.start,
    end: arg.end,
    zone: arg.zone || 'Asia/Shanghai',
    includeEvents: Boolean(arg.includeEvents),
  })
  return {
    ics: res.bytes.toString('utf8'),
    courseCount: res.courseCount,
    eventCount: res.eventCount,
    byteLength: res.bytes.length,
    start: res.start,
    end: res.end,
    zone: res.zone,
  }
}

export function projectRangeOp(state, arg = {}) {
  const start = String(arg.start)
  const end = String(arg.end)
  const zone = String(arg.zone || 'Asia/Shanghai')
  const a = d.date(start)
  const b = d.date(end)
  const spanDays = a.until(b).days
  d.ensure(spanDays >= 0 && spanDays <= 366, '导出范围须在 1–366 天内')
  const weeks = []
  for (let first = d.monday(start); first <= end && weeks.length < 54; first = d.addDays(first, 7)) {
    const rows = d.projectWeek(state, first, zone)
    if (state.sharedRecords === undefined) assignColors(state, rows)
    const segs = segments(rows, first, zone)
    const adjustments = state.dayAdjustments.filter(
      (adj) => adj.date >= first && adj.date <= d.addDays(first, 6),
    )
    weeks.push({ first, rows, segments: segs, adjustments })
  }
  const minMs = a.toZonedDateTime({ timeZone: zone, plainTime: '00:00' }).epochMilliseconds
  const maxMs = b.add({ days: 1 }).toZonedDateTime({ timeZone: zone, plainTime: '00:00' }).epochMilliseconds
  const events = state.events.filter((e) => Number(e.start) < maxMs && Number(e.end) > minMs)
  return { start, end, zone, weeks, events, profiles: state.profiles }
}

export function listAcademicCourses(state) {
  return academicCourses(state).map((item) => ({
    ...item,
    linkable: !item.course.seriesId.includes('\0') && !(item.course.sourceId ?? '').includes('\0'),
  }))
}

function parseHHMM(text) {
  if (typeof text !== 'string' || !/^([01][0-9]|2[0-3]):[0-5][0-9]$/.test(text)) return null
  const [h, m] = text.split(':').map(Number)
  return h * 60 + m
}

function fmtMin(m) {
  return `${String(Math.floor(m / 60)).padStart(2, '0')}:${String(m % 60).padStart(2, '0')}`
}
