import { Temporal } from '@js-temporal/polyfill';

export const priorities = ['NORMAL', 'LOW', 'HIGH'];
export const repeats = ['NONE', 'DAILY', 'WEEKLY', 'MONTHLY'];
export const academicKinds = ['HOMEWORK', 'EXAM'];
export const defaultPlan = { anchor:null, priority:'NORMAL', repeat:'NONE', occurrence:0 };

export function validateDate(value) {
  if (!value || typeof value.date !== 'string' || !/^[0-9]{4}-[0-9]{2}-[0-9]{2}$/.test(value.date) ||
      Temporal.PlainDate.from(value.date).year < 1) throw Error('日期格式为 YYYY-MM-DD');
  const { time, offset } = value;
  if (time === null && offset === null) return;
  if (typeof time !== 'string' || time.length !== 5 || !/^(?:[01][0-9]|2[0-3]):[0-5][0-9]$/.test(time) ||
    typeof offset !== 'string' || offset.length !== 6 || !/^[+-](?:(?:0[0-9]|1[0-7]):[0-5][0-9]|18:00)$/.test(offset) ||
    offset === '-00:00') throw Error('具体时间需要 HH:mm 和有效的 UTC 偏移');
}

export function taskDue(plan) {
  const { anchor, priority, repeat, occurrence } = plan;
  if (!priorities.includes(priority) || !repeats.includes(repeat) || !Number.isInteger(occurrence) ||
      occurrence < 0 || occurrence > 3652058 || (repeat === 'NONE' ? occurrence !== 0 : !anchor))
    throw Error('重复任务需要有效的日期与期次');
  if (anchor === null) return null;
  validateDate(anchor);
  const unit = { DAILY:'days', WEEKLY:'weeks', MONTHLY:'months' }[repeat];
  const date = unit ? Temporal.PlainDate.from(anchor.date).add({ [unit]:occurrence }).toString() : anchor.date;
  const due = { ...anchor, date };
  validateDate(due);
  return due;
}

export function onDate(value, zone) {
  return value.time === null ? value.date :
    Temporal.Instant.from(`${value.date}T${value.time}${value.offset}`).toZonedDateTimeISO(zone).toPlainDate().toString();
}

export function academicOn(items, date, zone) {
  return items.filter(item => onDate(item.due, zone) === date);
}

export function academicCourses(state) {
  const bySeries = new Map(), titles = new Map();
  for (const edit of state.classOverrides ?? []) {
    if (edit.anchorDate === null && edit.title?.trim()) titles.set(JSON.stringify([edit.sourceId, edit.seriesId]), edit.title);
  }
  for (const item of state.imported ?? []) {
    const key = JSON.stringify([item.sourceId, item.seriesId]);
    if (!bySeries.has(key) || item.id < bySeries.get(key).id) bySeries.set(key, item);
  }
  const choice = (sourceId, seriesId, title) => ({ course:{ sourceId, seriesId },
    title:titles.get(JSON.stringify([sourceId, seriesId])) ?? title });
  const compare = (a,b) => a < b ? -1 : a > b ? 1 : 0;
  return [...(state.entries ?? []).map(entry => choice(null, entry.id, entry.title)),
    ...Array.from(bySeries.values(), row => choice(row.sourceId, row.seriesId, row.title))]
    .sort((a,b) => compare(a.title,b.title) || compare(a.course.sourceId ?? '',b.course.sourceId ?? '') ||
      compare(a.course.seriesId,b.course.seriesId));
}
