import { Temporal } from '@js-temporal/polyfill';

export const priorities = ['NORMAL', 'LOW', 'HIGH'];
export const repeats = ['NONE', 'DAILY', 'WEEKLY', 'MONTHLY', 'YEARLY'];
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

export const defaultRule = { interval:1, weekdays:0, monthEnd:false, until:null, count:null, zone:null };
export const ruleOf = plan => ({ ...defaultRule, ...plan.rule });
export const planVersion = plan => plan.repeat === 'YEARLY' || plan.ended || !!plan.occurrenceBase ||
  Object.keys(defaultRule).some(key => ruleOf(plan)[key] !== defaultRule[key]) ? 2 : 1;

function dueAt(plan, index) {
  const { anchor, repeat } = plan;
  const { interval, weekdays, monthEnd, until, count, zone } = ruleOf(plan);
  if (anchor === null || index > 3652058 || count !== null && index >= count) return null;
  let date = Temporal.PlainDate.from(anchor.date);
  const step = index * interval;
  try {
    if (repeat === 'DAILY') date = date.add({ days:step });
    if (repeat === 'MONTHLY') {
      date = date.add({ months:step });
      if (monthEnd) date = date.with({ day:date.daysInMonth });
    }
    if (repeat === 'YEARLY') date = date.add({ years:step });
    if (repeat === 'WEEKLY') {
      if (!weekdays) date = date.add({ weeks:step });
      else {
        const days = [1,2,3,4,5,6,7].filter(day => weekdays & 1 << (day - 1));
        const first = days.filter(day => day >= date.dayOfWeek);
        const rest = index - first.length;
        const monday = date.subtract({ days:date.dayOfWeek - 1 });
        date = rest < 0 ? monday.add({ days:first[index] - 1 }) :
          monday.add({ weeks:(1 + Math.floor(rest / days.length)) * interval, days:days[rest % days.length] - 1 });
      }
    }
  } catch (error) {
    if (error instanceof RangeError) return null;
    throw error;
  }
  if (date.year < 1 || date.year > 9999 || until !== null && date.toString() > until) return null;
  if (zone === null) return { ...anchor, date:date.toString() };
  const resolved = date.toPlainDateTime(anchor.time).toZonedDateTime(zone, { disambiguation:'compatible' });
  if (resolved.timeZoneId !== zone || resolved.second !== 0) throw Error('时区或历史偏移不支持分钟精度');
  const due = { date:resolved.toPlainDate().toString(), time:resolved.toPlainTime().toString({ smallestUnit:'minute' }),
    offset:resolved.offset };
  validateDate(due);
  return due;
}

export function taskDue(plan) {
  const { anchor, priority, repeat, occurrence, ended = false, skippedFinal = false, occurrenceBase = 0 } = plan;
  const rule = ruleOf(plan);
  const { interval, weekdays, monthEnd, until, count, zone } = rule;
  if (!Number.isSafeInteger(occurrenceBase + occurrence) || !Number.isSafeInteger(occurrenceBase) || occurrenceBase < 0 ||
      !priorities.includes(priority) || !repeats.includes(repeat) || !Number.isInteger(occurrence) ||
      occurrence < 0 || occurrence > 3652058 || typeof ended !== 'boolean' || typeof skippedFinal !== 'boolean' || skippedFinal && !ended ||
      (repeat === 'NONE' ? occurrence !== 0 || ended || Object.keys(defaultRule).some(key => rule[key] !== defaultRule[key]) : !anchor) ||
      !Number.isInteger(interval) || interval < 1 || interval > 365 ||
      !Number.isInteger(weekdays) || weekdays < 0 || weekdays > 127 || weekdays && repeat !== 'WEEKLY' ||
      typeof monthEnd !== 'boolean' || monthEnd && repeat !== 'MONTHLY' ||
      count !== null && (!Number.isInteger(count) || count < 1 || count > 3652059 || until !== null) ||
      zone !== null && (typeof zone !== 'string' || zone.length > 64 || !/^(?:UTC|[A-Za-z0-9_+-]+(?:\/[A-Za-z0-9_+-]+)+)$/.test(zone) || !anchor?.time))
    throw Error('重复任务需要有效的日期与期次');
  if (until !== null) validateDate({ date:until, time:null, offset:null });
  if (anchor === null) return null;
  validateDate(anchor);
  const due = dueAt(plan, occurrence);
  if (!due || ended && dueAt(plan, occurrence + 1)) throw Error('当前期次超出重复范围');
  return due;
}

export const nextTaskDue = plan => plan.repeat === 'NONE' || plan.ended ? null : dueAt(plan, plan.occurrence + 1);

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
