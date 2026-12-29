import { randomUUID } from 'node:crypto';
import {
  ensure,
  date,
  zone,
  overrideKey,
  parseAndValidateState,
  cloneState,
  courseColors,
  editProductivity,
  projectProductivity,
  wireRecords,
  durableRecords,
} from './domain.mjs';

export function upsertLocalEntry(state, input) {
  const next = cloneState(state);
  const id = input.id || randomUUID();
  const title = String(input.title ?? '').trim();
  ensure(title.length > 0, '课程名称不能为空');
  const day = Number(input.day);
  const startMinute = Number(input.startMinute);
  const endMinute = Number(input.endMinute);
  ensure(Number.isInteger(day) && day >= 1 && day <= 7, '星期必须为 1-7');
  ensure(
    Number.isInteger(startMinute) && Number.isInteger(endMinute) && startMinute >= 0 && startMinute < endMinute && endMinute <= 1439,
    '时间范围无效',
  );
  const location = String(input.location ?? '');
  const idx = next.entries.findIndex((e) => e.id === id);
  const entry = { id, title, day, startMinute, endMinute, location };
  if (idx >= 0) next.entries[idx] = entry;
  else next.entries.push(entry);
  return { state: parseAndValidateState(next), id };
}

export function deleteLocalEntry(state, id) {
  const next = cloneState(state);
  const before = next.entries.length;
  next.entries = next.entries.filter((e) => e.id !== id);
  ensure(next.entries.length < before, '课程不存在');
  next.classOverrides = next.classOverrides.filter((o) => !(o.sourceId === null && o.seriesId === id));
  return parseAndValidateState(next);
}

export function upsertOverride(state, input) {
  const next = cloneState(state);
  const sourceId = input.sourceId ?? null;
  const seriesId = String(input.seriesId ?? '');
  const anchorDate = input.anchorDate ? String(input.anchorDate) : null;
  ensure(seriesId.length > 0, '缺少 seriesId');
  if (anchorDate !== null) date(anchorDate);
  const key = overrideKey(sourceId, seriesId, anchorDate);
  if (input.reset) {
    next.classOverrides = next.classOverrides.filter((o) => o.key !== key);
    return parseAndValidateState(next);
  }
  const ov = {
    key,
    sourceId,
    seriesId,
    anchorDate,
    title: input.title === undefined ? null : input.title,
    weekday: anchorDate === null ? (input.weekday ?? null) : null,
    date: anchorDate !== null ? (input.date ?? null) : null,
    periodStart: input.periodStart ?? null,
    periodEnd: input.periodEnd ?? null,
    timingMode: input.timingMode ?? null,
    startMinute: input.startMinute ?? null,
    endMinute: input.endMinute ?? null,
    location: input.location === undefined ? null : input.location,
    teacher: input.teacher === undefined ? null : input.teacher,
    note: input.note === undefined ? null : input.note,
  };
  const idx = next.classOverrides.findIndex((o) => o.key === key);
  if (idx >= 0) next.classOverrides[idx] = ov;
  else next.classOverrides.push(ov);
  return parseAndValidateState(next);
}

export function setCourseColor(state, { sourceId = null, seriesId, rgb = null }) {
  const next = cloneState(state);
  const updated = courseColors.change(next, sourceId, String(seriesId), rgb === null ? null : Number(rgb));
  return parseAndValidateState(updated);
}

export function upsertEvent(state, input) {
  const next = cloneState(state);
  const id = input.id || randomUUID();
  const title = String(input.title ?? '').trim();
  ensure(title.length > 0, '事件标题不能为空');
  const start = BigInt(Math.trunc(Number(input.start)));
  const end = BigInt(Math.trunc(Number(input.end)));
  ensure(end > start, '结束时间必须晚于开始时间');
  const note = String(input.note ?? '');
  const row = { id, title, start, end, note };
  const idx = next.events.findIndex((e) => e.id === id);
  if (idx >= 0) next.events[idx] = row;
  else next.events.push(row);
  return { state: parseAndValidateState(next), id };
}

export function deleteEvent(state, id) {
  const next = cloneState(state);
  const before = next.events.length;
  next.events = next.events.filter((e) => e.id !== id);
  ensure(next.events.length < before, '事件不存在');
  return parseAndValidateState(next);
}

export function upsertDayAdjustment(state, input) {
  const next = cloneState(state);
  const targetDate = String(input.date ?? '');
  date(targetDate);
  if (input.remove) {
    next.dayAdjustments = next.dayAdjustments.filter((d) => d.date !== targetDate);
    return parseAndValidateState(next);
  }
  const mode = String(input.mode);
  ensure(mode === 'none' || mode === 'weekday', 'mode 必须为 none 或 weekday');
  const weekday = mode === 'weekday' ? Number(input.weekday) : null;
  const label = String(input.label ?? '');
  const row = { date: targetDate, mode, weekday, label };
  const idx = next.dayAdjustments.findIndex((d) => d.date === targetDate);
  if (idx >= 0) next.dayAdjustments[idx] = row;
  else next.dayAdjustments.push(row);
  return parseAndValidateState(next);
}

export function upsertProfile(state, input) {
  const next = cloneState(state);
  const tk = String(input.termKey ?? '').trim();
  ensure(tk.length > 0, '学期标识不能为空');
  if (input.remove) {
    next.profiles = next.profiles.filter((p) => p.termKey !== tk);
    next.customProfileKeys = next.customProfileKeys.filter((k) => k !== tk);
    return parseAndValidateState(next);
  }
  const tz = zone(String(input.timezone || 'Asia/Shanghai'));
  date(String(input.week1Monday));
  const phases = (input.phases ?? []).map((ph) => ({
    effectiveFrom: String(ph.effectiveFrom),
    periods: (ph.periods ?? []).map((p) => ({
      periodNumber: Number(p.periodNumber),
      start: String(p.start),
      end: String(p.end),
    })),
  }));
  const profile = { termKey: tk, timezone: tz, week1Monday: String(input.week1Monday), phases };
  const idx = next.profiles.findIndex((p) => p.termKey === tk);
  if (idx >= 0) next.profiles[idx] = profile;
  else next.profiles.push(profile);
  if (!next.customProfileKeys.includes(tk)) next.customProfileKeys.push(tk);
  return parseAndValidateState(next);
}

export function deleteSource(state, sourceId) {
  const next = cloneState(state);
  const before = next.sources.length;
  next.sources = next.sources.filter((s) => s.id !== sourceId);
  ensure(next.sources.length < before, '课表来源不存在');
  next.imported = next.imported.filter((o) => o.sourceId !== sourceId);
  next.classOverrides = next.classOverrides.filter((o) => o.sourceId !== sourceId);
  return parseAndValidateState(next);
}

export function applyProductivityEdit(state, edit) {
  const next = cloneState(state);
  const edited = editProductivity(next, edit);
  return parseAndValidateState(edited);
}

export function readProductivityData(state) {
  return projectProductivity(wireRecords(state.sharedRecords ?? []));
}

export function summarizeDiff(beforeState, afterState) {
  const counts = (s) => ({
    entries: s.entries.length,
    imported: s.imported.length,
    overrides: s.classOverrides.length,
    events: s.events.length,
    dayAdjustments: s.dayAdjustments.length,
    profiles: s.profiles.length,
    shared: (s.sharedRecords ?? []).length,
  });
  const a = counts(beforeState);
  const b = counts(afterState);
  const changes = {};
  for (const key of Object.keys(a)) {
    if (a[key] !== b[key]) changes[key] = { before: a[key], after: b[key] };
  }
  return { before: a, after: b, changes };
}
