import { spawn } from 'node:child_process';
import { existsSync } from 'node:fs';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { NOW, TEST_WEB_PORT, testEnv } from './environment.js';

const root = fileURLToPath(new URL('../../../', import.meta.url));
const jar = join(root, 'target/tiet-sync-1.0.0.jar');

export async function startJava(database: string, uploads: string, overrides: Record<string, string> = {}) {
  if (!existsSync(jar)) throw new Error('Build the Java backend first with mvn package');
  const java = process.env.JAVA_HOME ? join(process.env.JAVA_HOME, 'bin', 'java') : 'java';
  const agent = join(root, 'target/jacoco-agent.jar');
  const vm = process.env.TIET_SYNC_COVERAGE === '1' ? [
    `-javaagent:${agent}=destfile=target/jacoco.exec,append=true,includes=edu.tiet.sync.*`,
  ] : [];
  const child = spawn(java, [...vm, '-jar', jar, '--server.address=127.0.0.1'], {
    cwd: root,
    env: { ...process.env, ...testEnv, TZ: 'UTC', PORT: '0', TIET_SYNC_TEST_NOW: NOW,
      CLIENT_URL: `http://127.0.0.1:${TEST_WEB_PORT}`, DATABASE_URL: database, TEST_UPLOADS_DIR: uploads,
      ...overrides },
    stdio: ['ignore', 'pipe', 'pipe'],
  });
  let output = '';
  let exited = false;
  const exit = new Promise<void>((resolve) => child.once('close', () => {
    exited = true;
    resolve();
  }));
  const close = async () => {
    if (!exited) child.kill('SIGTERM');
    await exit;
  };
  const port = await new Promise<string>((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error(`Java API startup timed out\n${output}`)), 25000);
    const read = (chunk: Buffer) => {
      output = (output + chunk.toString()).slice(-32768);
      const port = output.match(/Tomcat started on port (\d+)/)?.[1];
      if (port) {
        clearTimeout(timer);
        resolve(port);
      }
    };
    child.stdout.on('data', read);
    child.stderr.on('data', read);
    child.once('error', (error) => {
      clearTimeout(timer);
      reject(error);
    });
    child.once('close', (code) => {
      clearTimeout(timer);
      reject(new Error(`Java API exited with status ${code}\n${output}`));
    });
  }).catch(async (error) => {
    await close();
    throw error;
  });
  return { url: `http://127.0.0.1:${port}`, close, output: () => output };
}
