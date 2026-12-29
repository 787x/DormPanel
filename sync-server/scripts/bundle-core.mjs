import { mkdirSync, copyFileSync, readFileSync, rmSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const here = dirname(fileURLToPath(import.meta.url));
const srcDir = join(here, '../../fnos-app/src');
const outDir = join(here, '../src/vendor-core');

const ENTRY_FILES = [
  'protocol.mjs',
  'v3-protocol.mjs',
  'shared-records.mjs',
  'shared-types.mjs',
  'shared-course-colors.mjs',
  'shared-course-schedule.mjs',
  'shared-productivity.mjs',
  'productivity.mjs',
  'productivity-dates.mjs',
  'projection.mjs',
  'catalog.mjs',
  'import.mjs',
  'xls.mjs',
  'ics-export.mjs',
  'merge.mjs',
];

const visited = new Set();
const queue = [...ENTRY_FILES];
const importRe = /(?:import|export)\s+(?:[^'"]*\s+from\s+)?['"]\.\/([^'"]+\.mjs)['"]/g;

while (queue.length) {
  const file = queue.shift();
  if (visited.has(file)) continue;
  visited.add(file);
  const content = readFileSync(join(srcDir, file), 'utf8');
  for (const match of content.matchAll(importRe)) {
    const dep = match[1];
    if (!visited.has(dep)) queue.push(dep);
  }
}

rmSync(outDir, { recursive: true, force: true });
mkdirSync(outDir, { recursive: true });
for (const file of visited) {
  copyFileSync(join(srcDir, file), join(outDir, file));
}
console.log(`Bundled ${visited.size} core files (transitive closure) into ${outDir}`);
