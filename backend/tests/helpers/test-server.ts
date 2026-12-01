import { mkdir, mkdtemp, readdir, rm } from 'node:fs/promises';
import { createServer, request } from 'node:http';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { TEST_API_PORT } from './environment.js';
import { clearDatabase, fixtureDatabase, initializeDatabase } from './database.js';
import { booking, meeting, seed, timetable, users } from './fixtures.js';
import { startJava } from './java.js';

export async function startTestServer({ port = 0, browserControl = false } = {}) {
  const directory = await mkdtemp(join(tmpdir(), 'tiet-sync-server-'));
  const uploads = join(directory, 'uploads');
  await mkdir(uploads);
  const { prisma, url } = fixtureDatabase(directory);
  let java: Awaited<ReturnType<typeof startJava>> | undefined;

  async function reset(scenario = 'empty') {
    await clearDatabase(prisma);
    for (const name of await readdir(uploads)) await rm(join(uploads, name), { force: true, recursive: true });
    await seed(prisma);
    await timetable(prisma);
    if (['pending', 'double'].includes(scenario)) await meeting(prisma);
    if (scenario === 'double') {
      await meeting(prisma, { studentId: users.other.id, reason: 'Competing request for same period' });
    }
    if (scenario === 'notification') {
      await prisma.notification.create({ data: { userId: users.student.id, title: 'Fixture notice', message: 'One unread notification' } });
    }
  }

  const server = createServer(async (req, res) => {
    if (browserControl && req.method === 'POST' && req.url?.startsWith('/__test/reset/')) {
      const scenario = req.url.split('/').at(-1);
      if (req.headers['x-test-control'] !== 'tiet-sync-playwright' || !scenario || !['empty', 'pending', 'double', 'notification'].includes(scenario)) {
        res.writeHead(404).end();
        return;
      }
      try {
        await reset(scenario);
        res.writeHead(204).end();
      } catch (error) {
        console.error(error);
        res.writeHead(500).end();
      }
      return;
    }
    const upstream = request(java!.url + req.url, { method: req.method, headers: req.headers }, (response) => {
      res.writeHead(response.statusCode ?? 502, response.headers);
      response.pipe(res);
    });
    upstream.on('error', (error) => {
      console.error(error, java?.output());
      if (!res.headersSent) res.writeHead(502);
      res.end();
    });
    req.pipe(upstream);
  });

  async function close() {
    if (server.listening) await new Promise<void>((resolve, reject) => server.close((error) => error ? reject(error) : resolve()));
    await java?.close();
    await prisma.$disconnect();
    await rm(directory, { recursive: true, force: true });
  }

  try {
    await initializeDatabase(prisma);
    await reset();
    java = await startJava(url, uploads);
    if (!browserControl) return { url: java.url, close, booking };
    await new Promise<void>((resolve, reject) => {
      server.once('error', reject);
      server.listen(port, '127.0.0.1', resolve);
    });
  } catch (error) {
    await close();
    throw error;
  }
  const address = server.address();
  if (!address || typeof address === 'string') throw new Error('Test listener did not bind a TCP port');
  return { url: `http://127.0.0.1:${address.port}`, close, booking };
}

if (process.argv.includes('--browser')) {
  const running = await startTestServer({ port: TEST_API_PORT, browserControl: true });
  console.log(`TIET-Sync browser test server at ${running.url}`);
  for (const signal of ['SIGINT', 'SIGTERM'] as const) {
    process.once(signal, () => void running.close());
  }
}
