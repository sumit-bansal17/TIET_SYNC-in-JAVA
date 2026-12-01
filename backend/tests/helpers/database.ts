import { existsSync, readFileSync } from 'node:fs';
import { PrismaClient } from '@prisma/client';
import { pathToFileURL, fileURLToPath } from 'node:url';
import { join } from 'node:path';

export function fixtureDatabase(directory: string) {
  const path = join(directory, 'fixture.sqlite');
  if (existsSync(path)) throw new Error('Fixture database must start empty');
  const url = pathToFileURL(path).href;
  return { url, prisma: new PrismaClient({ datasourceUrl: url }) };
}

export async function initializeDatabase(prisma: PrismaClient) {
  const sql = readFileSync(fileURLToPath(new URL('../../src/main/resources/schema-sqlite.sql', import.meta.url)), 'utf8');
  await prisma.$executeRawUnsafe('PRAGMA foreign_keys = ON');
  for (const statement of sql.replace(/^--.*$/gm, '').split(';').map((part) => part.trim()).filter(Boolean)) {
    await prisma.$executeRawUnsafe(statement);
  }
}

export async function clearDatabase(prisma: PrismaClient) {
  await prisma.$transaction([
    prisma.auditLog.deleteMany(), prisma.meetingRequest.deleteMany(),
    prisma.user.deleteMany(), prisma.classroom.deleteMany(), prisma.department.deleteMany(),
  ]);
}
