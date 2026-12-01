import { mkdirSync, mkdtempSync, rmSync, readdirSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import request from 'supertest';
import jwt from 'jsonwebtoken';
import { afterAll, beforeAll, beforeEach, vi } from 'vitest';
import { NOW, testEnv } from './environment.js';
import { clearDatabase, fixtureDatabase, initializeDatabase } from './database.js';
import { PASSWORD, seed, users, type Account } from './fixtures.js';
import { startJava } from './java.js';

const directory = mkdtempSync(join(tmpdir(), 'tiet-sync-api-'));
const uploads = join(directory, 'uploads');
mkdirSync(uploads);
export const { prisma, url: database } = fixtureDatabase(directory);
export let api: ReturnType<typeof request>;
let running: Awaited<ReturnType<typeof startJava>> | undefined;

beforeAll(async () => {
  await initializeDatabase(prisma);
  running = await startJava(database, uploads);
  api = request(running.url);
}, 30000);
beforeEach(async () => {
  vi.setSystemTime(new Date(NOW));
  await clearDatabase(prisma);
  for (const name of readdirSync(uploads)) rmSync(join(uploads, name), { recursive: true, force: true });
  await seed(prisma);
});
afterAll(async () => {
  vi.useRealTimers();
  try {
    await running?.close();
    await prisma.$disconnect();
  } finally {
    rmSync(directory, { recursive: true, force: true });
  }
});

export function token(account: Account, expiresIn = 3600) {
  return jwt.sign({ id: users[account].id, role: users[account].role }, testEnv.JWT_SECRET, {
    issuer: testEnv.JWT_ISSUER, audience: testEnv.JWT_AUDIENCE, expiresIn,
  });
}

export async function loginAs(account: Account) {
  return api.post('/api/auth/login').send({ email: users[account].email, password: PASSWORD });
}
