import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { createSyncServer } from './server.mjs';

const here = dirname(fileURLToPath(import.meta.url));
const host = process.env.HOST || '0.0.0.0';
const port = Number(process.env.PORT || 8780);
const dataDir = process.env.DATA_DIR || join(here, '../data');
const publicUrl = process.env.PUBLIC_URL || `http://100.93.75.119:${port}`;

const app = await createSyncServer({
  dbPath: join(dataDir, 'dormpanel-sync.sqlite'),
  webDir: join(here, '../web'),
  publicUrl,
  secureCookie: process.env.SECURE_COOKIE === 'true',
  bootstrapAdmin: process.env.ADMIN_USERNAME && process.env.ADMIN_PASSWORD
    ? {
        username: process.env.ADMIN_USERNAME,
        password: process.env.ADMIN_PASSWORD,
        displayName: process.env.ADMIN_DISPLAY_NAME || process.env.ADMIN_USERNAME,
      }
    : null,
});

await app.listen(port, host);
console.log(`[DormPanel Sync Server] listening on http://${host}:${port} (public: ${publicUrl})`);

const shutdown = async () => {
  await app.close();
  process.exit(0);
};
process.on('SIGINT', shutdown);
process.on('SIGTERM', shutdown);
