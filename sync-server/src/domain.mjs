import { existsSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';

const here = dirname(fileURLToPath(import.meta.url));
const vendorDir = join(here, 'vendor-core');
const fpkEmbeddedDir = join(here, '../../src');
const fnosDir = join(here, '../../fnos-app/src');
const coreRoot = existsSync(join(vendorDir, 'protocol.mjs'))
  ? vendorDir
  : existsSync(join(fpkEmbeddedDir, 'protocol.mjs'))
    ? fpkEmbeddedDir
    : fnosDir;

async function loadCore(name) {
  return import(pathToFileURL(join(coreRoot, name)).href);
}

const [
  protocol,
  v3Protocol,
  sharedRecords,
  sharedTypesMod,
  sharedColors,
  sharedProductivity,
  productivityMod,
  projection,
  importMod,
  icsExport,
  catalogMod,
  mergeMod,
] = await Promise.all([
  loadCore('protocol.mjs'),
  loadCore('v3-protocol.mjs'),
  loadCore('shared-records.mjs'),
  loadCore('shared-types.mjs'),
  loadCore('shared-course-colors.mjs'),
  loadCore('shared-productivity.mjs'),
  loadCore('productivity.mjs'),
  loadCore('projection.mjs'),
  loadCore('import.mjs'),
  loadCore('ics-export.mjs'),
  loadCore('catalog.mjs'),
  loadCore('merge.mjs'),
]);

export const registry = new sharedRecords.Registry(sharedTypesMod.sharedTypes);
export const { schemas, ensure, date, zone, termKey, overrideKey } = protocol;
export const { projectWeek, monday, addDays, linkedPeriodTimes, validateLinkedCourseOverrides } = projection;
export const { previewImport, commitImport } = importMod;
export const { exportIcs } = icsExport;
export const { Catalog } = catalogMod;
export const { editProductivity } = productivityMod;
export const {
  LIST,
  TASK,
  MEMO,
  PLAN,
  ACADEMIC,
  encodeProductivity,
  decodeProductivity,
  projectProductivity,
} = sharedProductivity;
export const courseColors = sharedColors;
export const { canonicalRecords, wireRecords, durableRecords } = sharedRecords;

export function emptyState() {
  return {
    ...mergeMod.emptyState(),
    sharedRecords: [],
  };
}

/**
 * 将外部 JSON 对象（时间戳可能是 number 或数字字符串）转为内部规范状态（I64 字段为 BigInt），
 * 并运行完整的 DPV3/4（DPXS/1 + DPXR/1）领域校验。
 */
export function parseAndValidateState(raw) {
  ensure(raw && typeof raw === 'object' && !Array.isArray(raw), '状态对象无效');
  const out = {};
  for (const [name, , , fields] of schemas) {
    const list = raw[name] ?? [];
    ensure(Array.isArray(list), `${name} 必须为数组`);
    if (!fields) {
      out[name] = list.map((v) => String(v));
      continue;
    }
    out[name] = list.map((item) => {
      ensure(item && typeof item === 'object' && !Array.isArray(item), `${name} 记录无效`);
      const row = {};
      for (const [field, type] of fields) {
        const val = item[field];
        if (type === 'l') {
          if (typeof val === 'bigint') row[field] = val;
          else if (typeof val === 'number' && Number.isFinite(val)) row[field] = BigInt(Math.trunc(val));
          else if (typeof val === 'string' && /^-?\d+$/.test(val)) row[field] = BigInt(val);
          else throw new Error(`${name}.${field} 必须为整数时间戳`);
        } else if (type === 'i') {
          ensure(typeof val === 'number' && Number.isInteger(val), `${name}.${field} 必须为整数`);
          row[field] = val;
        } else if (type === 'j') {
          if (val === null || val === undefined) row[field] = null;
          else {
            ensure(typeof val === 'number' && Number.isInteger(val), `${name}.${field} 必须为整数或 null`);
            row[field] = val;
          }
        } else if (type === 'n') {
          row[field] = val === null || val === undefined ? null : String(val);
        } else if (type === 't') {
          row[field] = val === null || val === undefined ? '' : String(val);
        } else if (Array.isArray(type)) {
          ensure(Array.isArray(val), `${name}.${field} 必须为数组`);
          row[field] = val.map((ph) => ({
            effectiveFrom: String(ph.effectiveFrom),
            periods: (ph.periods ?? []).map((p) => ({
              periodNumber: Number(p.periodNumber),
              start: String(p.start),
              end: String(p.end),
            })),
          }));
        } else {
          row[field] = val;
        }
      }
      return row;
    });
  }
  const shared = raw.sharedRecords ?? [];
  ensure(Array.isArray(shared), 'sharedRecords 必须为数组');
  out.sharedRecords = canonicalRecords(
    shared.map((r) => ({
      typeId: String(r.typeId),
      recordId: String(r.recordId),
      schemaVersion: Number(r.schemaVersion),
      required: Boolean(r.required),
      dependencies: Array.isArray(r.dependencies) ? r.dependencies.map(String) : [],
      payload: typeof r.payload === 'string' ? r.payload.toLowerCase() : Buffer.from(r.payload).toString('hex'),
    })),
  );
  const canonical = {
    ...v3Protocol.canonicalLegacy(out),
    sharedRecords: out.sharedRecords,
  };
  registry.validateState(canonical);
  v3Protocol.stateBytes(canonical, registry);
  return canonical;
}

export function computeBusinessHash(state) {
  return v3Protocol.businessHash(state, { registry });
}

export function serializeState(state) {
  return JSON.stringify(state, (_key, value) => (typeof value === 'bigint' ? Number(value) : value));
}

export function deserializeState(jsonText) {
  return parseAndValidateState(JSON.parse(jsonText));
}

export function toPublicState(state) {
  const plain = JSON.parse(serializeState(state));
  if (Array.isArray(plain.sources)) {
    plain.sources = plain.sources.map((s) => ({ ...s, locator: null }));
  }
  return plain;
}

export function cloneState(state) {
  return deserializeState(serializeState(state));
}
