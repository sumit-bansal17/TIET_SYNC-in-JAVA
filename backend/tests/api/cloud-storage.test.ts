import { generateKeyPairSync } from 'node:crypto';
import { mkdtemp, rm, writeFile } from 'node:fs/promises';
import { createServer } from 'node:http';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import request from 'supertest';
import { expect, test } from 'vitest';
import { database, prisma, token } from '../helpers/api.js';
import { PDF } from '../helpers/fixtures.js';
import { startJava } from '../helpers/java.js';

test('TC-STOR-003 S3 uploads, signs and deletes an object through the custom endpoint', async () => {
  const objects = new Map<string, { bytes: Buffer; mimeType: string | undefined; authorized: string | undefined }>();
  const bucket = createServer(async (req, res) => {
    const url = new URL(req.url ?? '/', 'http://127.0.0.1');
    if (req.method === 'PUT') {
      const chunks = [];
      for await (const chunk of req) chunks.push(Buffer.from(chunk));
      objects.set(url.pathname, { bytes: Buffer.concat(chunks), mimeType: req.headers['content-type'], authorized: req.headers.authorization });
      res.writeHead(200, { 'Content-Length': '0', ETag: '"fixture"' }).end();
    } else if (req.method === 'DELETE') {
      objects.delete(url.pathname);
      res.writeHead(204).end();
    } else {
      const object = objects.get(url.pathname);
      res.writeHead(object ? 200 : 404).end(object?.bytes);
    }
  });
  await new Promise<void>((resolve, reject) => {
    bucket.once('error', reject);
    bucket.listen(0, '127.0.0.1', resolve);
  });
  let app;
  try {
    const address = bucket.address();
    if (!address || typeof address === 'string') throw new Error('Missing fixture bucket port');
    const endpoint = `http://127.0.0.1:${address.port}`;
    app = await startJava(database, '', {
      STORAGE_DRIVER: 's3', STORAGE_BUCKET: 'fixture-bucket', STORAGE_ENDPOINT: endpoint, AWS_REGION: 'us-east-1',
      AWS_ACCESS_KEY_ID: 'fixture-access-key', AWS_SECRET_ACCESS_KEY: 'fixture-not-a-real-secret', AWS_EC2_METADATA_DISABLED: 'true',
    });
    const api = request(app.url);
    const bearer = `Bearer ${token('student')}`;
    const file = (await api.post('/api/workspace/files').set('Authorization', bearer).attach('file', PDF, 'cloud file.pdf').expect(201)).body;
    const route = '/api/workspace/files/' + file.id;
    await api.get(route + '/download').set('Authorization', `Bearer ${token('other')}`).expect(403);
    const redirect = await api.get(route + '/download').set('Authorization', bearer).expect(302);
    const signed = new URL(redirect.headers.location);
    expect(signed.origin).toBe(endpoint);
    expect(signed.pathname).toMatch(/^\/fixture-bucket\/workspace\/cloud_file_[\w-]+\.pdf$/);
    expect(signed.searchParams.get('X-Amz-Expires')).toBe('900');
    expect(signed.searchParams.get('response-content-disposition')).toBe('attachment; filename="cloud%20file.pdf"');
    expect(objects.get(signed.pathname)).toMatchObject({ bytes: PDF, mimeType: 'application/pdf', authorized: expect.stringMatching(/^AWS4-HMAC-SHA256 /) });
    expect(Buffer.from(await (await fetch(signed)).arrayBuffer())).toEqual(PDF);
    await api.delete(route).set('Authorization', bearer).expect(200);
    expect(objects.size).toBe(0);
  } finally {
    await app?.close();
    await new Promise<void>((resolve) => bucket.close(() => resolve()));
  }
}, 30000);

test('TC-STOR-004 GCS generates a V4 signed download URL with fixture credentials', async () => {
  const directory = await mkdtemp(join(tmpdir(), 'tiet-sync-gcs-'));
  let app;
  try {
    const privateKey = generateKeyPairSync('rsa', {
      modulusLength: 2048, privateKeyEncoding: { type: 'pkcs8', format: 'pem' }, publicKeyEncoding: { type: 'spki', format: 'pem' },
    }).privateKey;
    const credentials = join(directory, 'credentials.json');
    await writeFile(credentials, JSON.stringify({
      type: 'service_account', project_id: 'fixture-project', private_key_id: 'fixture-key', private_key: privateKey,
      client_email: 'fixture@fixture-project.iam.gserviceaccount.com', client_id: '1234567890', token_uri: 'http://127.0.0.1:1/unused',
    }), { mode: 0o600 });
    const file = await prisma.fileUpload.create({ data: {
      ownerId: 'student', fileName: 'cloud file.pdf', url: 'https://storage.googleapis.com/fixture-bucket/workspace/cloud_file_fixture.pdf',
      sizeBytes: PDF.length, mimeType: 'application/pdf',
    } });
    app = await startJava(database, directory, {
      STORAGE_DRIVER: 'gcs', STORAGE_BUCKET: 'fixture-bucket', GOOGLE_CLOUD_PROJECT: 'fixture-project', GOOGLE_APPLICATION_CREDENTIALS: credentials,
    });
    const signedResponse = await request(app.url).get('/api/workspace/files/' + file.id + '/download')
      .set('Authorization', `Bearer ${token('student')}`).expect(302);
    const signed = new URL(signedResponse.headers.location);
    expect(signed.origin).toBe('https://storage.googleapis.com');
    expect(signed.pathname).toBe('/fixture-bucket/workspace/cloud_file_fixture.pdf');
    expect(signed.searchParams.get('X-Goog-Algorithm')).toBe('GOOG4-RSA-SHA256');
    expect(signed.searchParams.get('X-Goog-Expires')).toBe('900');
    expect(signed.searchParams.get('X-Goog-Signature')).toMatch(/^[a-f0-9]+$/);
    expect(signed.searchParams.get('response-content-disposition')).toBe('attachment; filename="cloud%20file.pdf"');
  } finally {
    await app?.close();
    await rm(directory, { recursive: true, force: true });
  }
}, 30000);
