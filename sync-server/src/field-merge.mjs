import { randomUUID } from 'node:crypto';
import {
  schemas,
  parseAndValidateState,
  canonicalRecords,
  wireRecords,
  durableRecords,
  LIST,
  TASK,
  MEMO,
  PLAN,
  ACADEMIC,
  encodeProductivity,
  decodeProductivity,
  termKey,
} from './domain.mjs';

const eq = (a, b) => {
  if (a === b) return true;
  if (a === undefined || b === undefined || a === null || b === null) return false;
  return JSON.stringify(a, (_k, v) => (typeof v === 'bigint' ? v.toString() : v)) ===
    JSON.stringify(b, (_k, v) => (typeof v === 'bigint' ? v.toString() : v));
};

function mergeFields(baseObj, localObj, remoteObj, fieldNames, notes, label) {
  const merged = {};
  let fieldConflict = false;
  for (const field of fieldNames) {
    const b = baseObj[field];
    const l = localObj[field];
    const r = remoteObj[field];
    if (eq(l, r)) {
      merged[field] = l;
    } else if (eq(l, b)) {
      merged[field] = r;
    } else if (eq(r, b)) {
      merged[field] = l;
    } else {
      // 同字段冲突：按服务端接收顺序采纳最新提交（local），旧值保存在历史快照中
      merged[field] = l;
      fieldConflict = true;
    }
  }
  if (fieldConflict) {
    notes.push(`${label}同字段冲突已按最新提交合并（旧版可在历史中回退）`);
  }
  return merged;
}

function toMap(list, keyField) {
  const map = new Map();
  for (const item of list) map.set(item[keyField], item);
  return map;
}

function mergeKeyedCollection(baseList, localList, remoteList, keyField, fieldNames, label, notes, sanitize = null) {
  const bMap = toMap(baseList, keyField);
  const lMap = toMap(localList, keyField);
  const rMap = toMap(remoteList, keyField);
  const keys = [...new Set([...bMap.keys(), ...lMap.keys(), ...rMap.keys()])].sort();
  const out = [];

  for (const key of keys) {
    const b = bMap.get(key);
    const l = lMap.get(key);
    const r = rMap.get(key);

    if (eq(l, r)) {
      if (l !== undefined) out.push(l);
      continue;
    }
    if (eq(l, b)) {
      if (r !== undefined) out.push(r);
      continue;
    }
    if (eq(r, b)) {
      if (l !== undefined) out.push(l);
      continue;
    }
    // 两端都有变更且不同
    if (b !== undefined && l !== undefined && r !== undefined) {
      let merged = mergeFields(b, l, r, fieldNames, notes, `${label}[${key}]`);
      if (sanitize) merged = sanitize(merged, l, r, notes, `${label}[${key}]`);
      out.push(merged);
    } else if (l !== undefined && r !== undefined) {
      // 同 ID 并发新建，按最新提交保留
      out.push(l);
      notes.push(`${label}[${key}]并发新建已采纳最新提交`);
    } else if (l === undefined && r !== undefined) {
      // local 删除、remote 修改：采纳最新提交（删除），旧版留存历史
      notes.push(`${label}[${key}]删除与修改冲突，已按最新提交删除`);
    } else if (l !== undefined && r === undefined) {
      // remote 删除、local 修改：采纳最新提交（保留修改）
      out.push(l);
      notes.push(`${label}[${key}]修改与删除冲突，已按最新提交保留`);
    }
  }
  return out;
}

function isoWeekday(isoDate) {
  const [y, m, d] = String(isoDate).split('-').map(Number);
  const dow = new Date(Date.UTC(y, m - 1, d)).getUTCDay();
  return dow === 0 ? 7 : dow;
}

function sanitizeEvent(merged, local, _remote, notes, label) {
  if (BigInt(merged.end) <= BigInt(merged.start)) {
    notes.push(`${label}起止时间跨字段冲突，已整条采纳最新提交`);
    return local;
  }
  return merged;
}

function sanitizeEntry(merged, local, _remote, notes, label) {
  if (merged.endMinute <= merged.startMinute) {
    notes.push(`${label}起止时间跨字段冲突，已整条采纳最新提交`);
    return local;
  }
  return merged;
}

function sanitizeDayAdjustment(merged, local, _remote, notes, label) {
  if (merged.mode === 'none') {
    return { ...merged, weekday: null };
  }
  if (
    merged.mode === 'weekday' &&
    (merged.weekday == null || merged.weekday < 1 || merged.weekday > 7 || merged.weekday === isoWeekday(merged.date))
  ) {
    notes.push(`${label}调休规则跨字段冲突，已整条采纳最新提交`);
    return local;
  }
  return merged;
}

function sanitizeOverride(merged, local, _remote, notes, label) {
  const badMinutes = merged.startMinute != null && merged.endMinute != null && merged.endMinute <= merged.startMinute;
  const badPeriods = merged.periodStart != null && merged.periodEnd != null && merged.periodEnd < merged.periodStart;
  const badScope = (merged.anchorDate == null && merged.date != null) || (merged.anchorDate != null && merged.weekday != null);
  if (badMinutes || badPeriods || badScope) {
    notes.push(`${label}时间/范围跨字段冲突，已整条采纳最新提交`);
    return local;
  }
  return merged;
}

function mergeSources(base, local, remote, notes) {
  const pack = (state) => {
    const map = new Map();
    for (const src of state.sources) {
      map.set(src.id, {
        source: src,
        occurrences: state.imported.filter((o) => o.sourceId === src.id),
      });
    }
    return map;
  };
  const comparableSource = (entry) =>
    entry ? { ...entry, source: { ...entry.source, importedAt: 0n } } : undefined;

  const bMap = pack(base);
  const lMap = pack(local);
  const rMap = pack(remote);
  const keys = [...new Set([...bMap.keys(), ...lMap.keys(), ...rMap.keys()])].sort();
  const sources = [];
  const imported = [];

  for (const key of keys) {
    const b = bMap.get(key);
    const l = lMap.get(key);
    const r = rMap.get(key);
    let chosen;
    if (eq(comparableSource(l), comparableSource(r))) chosen = l;
    else if (eq(comparableSource(l), comparableSource(b))) chosen = r;
    else if (eq(comparableSource(r), comparableSource(b))) chosen = l;
    else {
      chosen = l;
      notes.push(`导入来源[${key}]并发变更已按最新提交采纳`);
    }
    if (chosen) {
      sources.push(chosen.source);
      imported.push(...chosen.occurrences);
    }
  }
  return { sources, imported };
}

function mergeProfiles(base, local, remote, notes) {
  const bMap = toMap(base.profiles, 'termKey');
  const lMap = toMap(local.profiles, 'termKey');
  const rMap = toMap(remote.profiles, 'termKey');
  const bCustom = new Set(base.customProfileKeys);
  const lCustom = new Set(local.customProfileKeys);
  const rCustom = new Set(remote.customProfileKeys);

  const keys = [...new Set([...bMap.keys(), ...lMap.keys(), ...rMap.keys()])].sort();
  const profiles = [];
  const customProfileKeys = [];

  for (const key of keys) {
    const b = bMap.get(key);
    const l = lMap.get(key);
    const r = rMap.get(key);
    let chosen;
    if (eq(l, r)) chosen = l;
    else if (eq(l, b)) chosen = r;
    else if (eq(r, b)) chosen = l;
    else {
      chosen = l;
      notes.push(`学期配置[${key}]并发修改已按最新提交采纳`);
    }
    if (chosen) {
      profiles.push(chosen);
      const bc = bCustom.has(key);
      const lc = lCustom.has(key);
      const rc = rCustom.has(key);
      const isCustom = lc === rc ? lc : lc === bc ? rc : lc;
      if (isCustom) customProfileKeys.push(key);
    }
  }
  return { profiles, customProfileKeys };
}

function formatConflictStamp(now = Date.now()) {
  const d = new Date(now);
  const pad = (n) => String(n).padStart(2, '0');
  return `${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`;
}

function truncateUtf8(text, maxBytes) {
  let out = text;
  while (Buffer.byteLength(out, 'utf8') > maxBytes) {
    out = out.slice(0, -1);
  }
  return out;
}

function tryDecodeShared(record) {
  try {
    if ([LIST, TASK, MEMO, PLAN, ACADEMIC].includes(record.typeId)) {
      return decodeProductivity(wireRecords([record])[0]);
    }
  } catch {
    // fallback to raw bytes
  }
  return null;
}

function encodeSharedBack(typeId, value, recordId) {
  const wire = encodeProductivity({ ...value, typeId, id: recordId });
  return durableRecords([wire])[0];
}

function mergeSharedRecords(base, local, remote, notes, now) {
  const toSharedMap = (state) => {
    const map = new Map();
    for (const r of canonicalRecords(state.sharedRecords ?? [])) {
      map.set(`${r.typeId}/${r.recordId}`, r);
    }
    return map;
  };
  const bMap = toSharedMap(base);
  const lMap = toSharedMap(local);
  const rMap = toSharedMap(remote);
  const keys = [...new Set([...bMap.keys(), ...lMap.keys(), ...rMap.keys()])].sort();
  const out = [];
  let memoCount = [...new Set([...lMap.values(), ...rMap.values()].filter((x) => x.typeId === MEMO).map((x) => x.recordId))].length;
  let totalCount = keys.length;

  for (const key of keys) {
    const b = bMap.get(key);
    const l = lMap.get(key);
    const r = rMap.get(key);

    if (eq(l, r)) {
      if (l !== undefined) out.push(l);
      continue;
    }
    if (eq(l, b)) {
      if (r !== undefined) out.push(r);
      continue;
    }
    if (eq(r, b)) {
      if (l !== undefined) out.push(l);
      continue;
    }

    // 均存在且都改了：尝试结构化字段级合并
    if (b && l && r && b.typeId === l.typeId && b.typeId === r.typeId) {
      const bd = tryDecodeShared(b);
      const ld = tryDecodeShared(l);
      const rd = tryDecodeShared(r);
      if (bd && ld && rd) {
        if (b.typeId === MEMO) {
          const titleSame = ld.title === rd.title;
          const bodySame = ld.body === rd.body;
          if (!titleSame && ld.title !== bd.title && rd.title !== bd.title || !bodySame && ld.body !== bd.body && rd.body !== bd.body) {
            // 备忘录正文或标题同字段冲突：若未达上限（256 备忘 / 4096 总记录）则保留 remote + 生成冲突副本，否则 LWW 保留历史
            if (memoCount < 256 && totalCount < 4096) {
              out.push(r);
              const suffix = ` (冲突副本 ${formatConflictStamp(now)})`;
              const copyTitle = truncateUtf8(`${ld.title}${suffix}`, 256);
              const copyId = randomUUID();
              out.push(encodeSharedBack(MEMO, { title: copyTitle, body: ld.body }, copyId));
              memoCount++;
              totalCount++;
              notes.push(`备忘录「${rd.title}」并发编辑，已自动保留冲突副本`);
            } else {
              out.push(l);
              notes.push(`备忘录「${rd.title}」并发编辑但备忘数量已达上限，已采纳最新提交（旧版可在历史中回退）`);
            }
            continue;
          }
          const mergedMemo = {
            title: ld.title === bd.title ? rd.title : ld.title,
            body: ld.body === bd.body ? rd.body : ld.body,
          };
          out.push(encodeSharedBack(MEMO, mergedMemo, b.recordId));
          continue;
        }
        if (b.typeId === TASK) {
          const mergedTask = mergeFields(bd, ld, rd, ['listId', 'position', 'completed', 'text'], notes, `任务「${ld.text.slice(0, 16)}」`);
          out.push(encodeSharedBack(TASK, mergedTask, b.recordId));
          continue;
        }
        if (b.typeId === ACADEMIC) {
          const mergedAcademic = mergeFields(
            bd,
            ld,
            rd,
            ['kind', 'completed', 'title', 'note', 'due', 'course'],
            notes,
            `学业事项「${ld.title.slice(0, 16)}」`,
          );
          if (mergedAcademic.kind === 'EXAM') mergedAcademic.completed = false;
          out.push(encodeSharedBack(ACADEMIC, mergedAcademic, b.recordId));
          continue;
        }
        if (b.typeId === LIST) {
          const mergedList = mergeFields(bd, ld, rd, ['name'], notes, `Todo清单「${ld.name}」`);
          out.push(encodeSharedBack(LIST, mergedList, b.recordId));
          continue;
        }
      }
    }

    // 备忘录一端删除、一端修改：保留修改的备忘录，避免丢失用户长文本
    if ((l?.typeId === MEMO || r?.typeId === MEMO) && (l === undefined || r === undefined)) {
      const survivor = l ?? r;
      out.push(survivor);
      notes.push('备忘录删除与编辑冲突，已自动保留编辑后的内容');
      continue;
    }

    // 其他情况（如 course.color / todo.plan / 删除与修改）：按最新提交（local）采纳
    if (l !== undefined) {
      out.push(l);
      notes.push(`共享记录[${key}]并发修改已按最新提交采纳`);
    } else {
      notes.push(`共享记录[${key}]已按最新提交删除`);
    }
  }
  return out;
}

/**
 * 保证合并后的状态 100% 满足 DPV3/4 关联引用完整性，不因并发删父/改子导致校验失败。
 */
function repairReferentialIntegrity(state, base, local, remote, notes) {
  // 1. 若某 source 引用的 termKey 被另一端删除，从 remote/base/local 恢复该 profile
  const profileKeys = new Set(state.profiles.map((p) => p.termKey));
  const fallbackProfiles = new Map(
    [...local.profiles, ...remote.profiles, ...base.profiles].map((p) => [p.termKey, p]),
  );
  for (const src of state.sources) {
    const tk = termKey(src);
    if (tk && !profileKeys.has(tk) && fallbackProfiles.has(tk)) {
      state.profiles.push(fallbackProfiles.get(tk));
      profileKeys.add(tk);
      notes.push(`已自动保留被课程来源引用的学期配置[${tk}]`);
    }
  }

  // 2. 清理悬空的 classOverrides（指向已被删除的本地 entry 或 source）
  const entryIds = new Set(state.entries.map((e) => e.id));
  const sourceIds = new Set(state.sources.map((s) => s.id));
  state.classOverrides = state.classOverrides.filter((ov) =>
    ov.sourceId === null ? entryIds.has(ov.seriesId) : sourceIds.has(ov.sourceId),
  );

  // 3. 共享记录关联修复：todo.task -> todo.list, todo.plan -> todo.task, academic.item -> entry/source+series
  const sharedByKey = new Map(state.sharedRecords.map((r) => [`${r.typeId}/${r.recordId}`, r]));
  const fallbackShared = new Map(
    [...(local.sharedRecords ?? []), ...(remote.sharedRecords ?? []), ...(base.sharedRecords ?? [])].map((r) => [
      `${r.typeId}/${r.recordId}`,
      r,
    ]),
  );

  // 如果存在子任务引用了已被删除的清单，自动恢复该清单，避免丢任务
  for (const r of [...sharedByKey.values()]) {
    if (r.typeId === TASK) {
      const task = tryDecodeShared(r);
      if (task && !sharedByKey.has(`${LIST}/${task.listId}`)) {
        const recovered = fallbackShared.get(`${LIST}/${task.listId}`);
        if (recovered) {
          sharedByKey.set(`${LIST}/${task.listId}`, recovered);
          notes.push('并发删除清单与新增/编辑任务，已自动保留该清单');
        }
      }
    }
  }

  // 清理没有对应任务的悬空 todo.plan，并协调 task.completed 与重复计划状态的一致性
  for (const [k, r] of [...sharedByKey.entries()]) {
    if (r.typeId === PLAN) {
      const taskRec = sharedByKey.get(`${TASK}/${r.recordId}`);
      if (!taskRec) {
        sharedByKey.delete(k);
        continue;
      }
      const decodedPlan = tryDecodeShared(r);
      const task = tryDecodeShared(taskRec);
      const p = decodedPlan?.plan;
      if (p && task) {
        const repeatActive = p.repeat && p.repeat !== 'NONE' && !p.ended;
        const terminalSkipped = Boolean(p.skippedFinal);
        const terminalDone = Boolean(p.ended) && !p.skippedFinal;
        if ((repeatActive || terminalSkipped) && task.completed) {
          sharedByKey.set(`${TASK}/${r.recordId}`, encodeSharedBack(TASK, { ...task, completed: false }, r.recordId));
          notes.push(`任务「${task.text.slice(0, 16)}」存在活跃重复计划，已自动保持未完成状态`);
        } else if (terminalDone && !task.completed) {
          sharedByKey.set(`${TASK}/${r.recordId}`, encodeSharedBack(TASK, { ...task, completed: true }, r.recordId));
          notes.push(`任务「${task.text.slice(0, 16)}」重复计划已终止完成，已自动同步完成状态`);
        }
      }
    }
  }

  // academic.item 关联的课程若已被删除，自动解绑为独立学业事项，保留用户作业/考试记录
  const importedSeriesBySource = new Map();
  for (const occ of state.imported) {
    if (!importedSeriesBySource.has(occ.sourceId)) importedSeriesBySource.set(occ.sourceId, new Set());
    importedSeriesBySource.get(occ.sourceId).add(occ.seriesId);
  }
  for (const [k, r] of [...sharedByKey.entries()]) {
    if (r.typeId === ACADEMIC) {
      const item = tryDecodeShared(r);
      if (!item || !item.course) continue;
      let broken = false;
      if (item.course.sourceId !== null) {
        broken = !importedSeriesBySource.get(item.course.sourceId)?.has(item.course.seriesId);
      } else {
        broken = !entryIds.has(item.course.seriesId);
      }
      if (broken) {
        sharedByKey.set(k, encodeSharedBack(ACADEMIC, { ...item, course: null }, r.recordId));
        notes.push(`学业事项「${item.title}」原关联课程已删除，已自动转为独立事项`);
      }
    }
  }

  state.sharedRecords = canonicalRecords([...sharedByKey.values()]);
  return state;
}

/**
 * 确定性字段级三方自动合并。
 * @param {object} base 共同基线状态（baseRevision 对应快照）
 * @param {object} local 新提交状态（最新到达服务端）
 * @param {object} remote 服务端当前最新状态
 * @returns {{ state: object, notes: string[] }}
 */
export function fieldMerge(base, local, remote, now = Date.now()) {
  const notes = [];
  const eventsFields = schemas.find(([n]) => n === 'events')[3].map(([f]) => f);
  const entriesFields = schemas.find(([n]) => n === 'entries')[3].map(([f]) => f);
  const dayAdjFields = schemas.find(([n]) => n === 'dayAdjustments')[3].map(([f]) => f);
  const overrideFields = schemas.find(([n]) => n === 'classOverrides')[3].map(([f]) => f);

  const events = mergeKeyedCollection(base.events, local.events, remote.events, 'id', eventsFields, '事件', notes, sanitizeEvent);
  const entries = mergeKeyedCollection(base.entries, local.entries, remote.entries, 'id', entriesFields, '课程', notes, sanitizeEntry);
  const dayAdjustments = mergeKeyedCollection(
    base.dayAdjustments,
    local.dayAdjustments,
    remote.dayAdjustments,
    'date',
    dayAdjFields,
    '日期调整',
    notes,
    sanitizeDayAdjustment,
  );
  const classOverrides = mergeKeyedCollection(
    base.classOverrides,
    local.classOverrides,
    remote.classOverrides,
    'key',
    overrideFields,
    '课程修改',
    notes,
    sanitizeOverride,
  );
  const { sources, imported } = mergeSources(base, local, remote, notes);
  const { profiles, customProfileKeys } = mergeProfiles(base, local, remote, notes);
  const sharedRecords = mergeSharedRecords(base, local, remote, notes, now);

  const draft = {
    events,
    entries,
    sources,
    imported,
    dayAdjustments,
    classOverrides,
    profiles,
    customProfileKeys,
    sharedRecords,
  };

  repairReferentialIntegrity(draft, base, local, remote, notes);
  const validated = parseAndValidateState(draft);
  return { state: validated, notes };
}

/**
 * 长期离线设备的安全降级合并：当设备携带的 baseRevision 已被历史保留策略清理时，
 * 不允许用老旧离线状态覆盖服务端最新数据；以服务端最新状态 (remote) 为主，
 * 仅安全合入 local 中服务端不存在的新增记录，并对备忘录差异保留冲突副本。
 */
export function fieldMergeStale(local, remote, now = Date.now()) {
  const notes = ['设备离线较久（基线版本已归档），已以服务端最新版本为主并保留本机新增记录'];
  const mergeAdditive = (lList, rList, keyField) => {
    const rMap = toMap(rList, keyField);
    const out = [...rList];
    for (const item of lList) {
      if (!rMap.has(item[keyField])) out.push(item);
    }
    return out;
  };

  const events = mergeAdditive(local.events, remote.events, 'id');
  const entries = mergeAdditive(local.entries, remote.entries, 'id');
  const dayAdjustments = mergeAdditive(local.dayAdjustments, remote.dayAdjustments, 'date');
  const classOverrides = mergeAdditive(local.classOverrides, remote.classOverrides, 'key');

  const rSourceIds = new Set(remote.sources.map((s) => s.id));
  const sources = [...remote.sources];
  const imported = [...remote.imported];
  for (const s of local.sources) {
    if (!rSourceIds.has(s.id)) {
      sources.push(s);
      imported.push(...local.imported.filter((o) => o.sourceId === s.id));
    }
  }

  const rProfileKeys = new Set(remote.profiles.map((p) => p.termKey));
  const profiles = [...remote.profiles];
  const customSet = new Set(remote.customProfileKeys);
  for (const p of local.profiles) {
    if (!rProfileKeys.has(p.termKey)) {
      profiles.push(p);
      if (local.customProfileKeys.includes(p.termKey)) customSet.add(p.termKey);
    }
  }

  const rShared = new Map(canonicalRecords(remote.sharedRecords ?? []).map((r) => [`${r.typeId}/${r.recordId}`, r]));
  const sharedOut = [...rShared.values()];
  let memoCount = sharedOut.filter((r) => r.typeId === MEMO).length;
  let totalCount = sharedOut.length;

  for (const r of canonicalRecords(local.sharedRecords ?? [])) {
    const k = `${r.typeId}/${r.recordId}`;
    const existing = rShared.get(k);
    if (!existing) {
      if (totalCount < 4096 && (r.typeId !== MEMO || memoCount < 256)) {
        sharedOut.push(r);
        totalCount++;
        if (r.typeId === MEMO) memoCount++;
      }
    } else if (r.typeId === MEMO && !eq(r, existing) && memoCount < 256 && totalCount < 4096) {
      const ld = tryDecodeShared(r);
      const rd = tryDecodeShared(existing);
      if (ld && rd) {
        const suffix = ` (离线副本 ${formatConflictStamp(now)})`;
        const copyTitle = truncateUtf8(`${ld.title}${suffix}`, 256);
        sharedOut.push(encodeSharedBack(MEMO, { title: copyTitle, body: ld.body }, randomUUID()));
        memoCount++;
        totalCount++;
        notes.push(`备忘录「${rd.title}」存在离线差异，已自动保留离线副本`);
      }
    }
  }

  const draft = {
    events,
    entries,
    sources,
    imported,
    dayAdjustments,
    classOverrides,
    profiles,
    customProfileKeys: [...customSet],
    sharedRecords: sharedOut,
  };

  repairReferentialIntegrity(draft, remote, local, remote, notes);
  const validated = parseAndValidateState(draft);
  return { state: validated, notes };
}
