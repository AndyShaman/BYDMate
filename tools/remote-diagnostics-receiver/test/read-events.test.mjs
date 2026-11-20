import test from 'node:test';
import assert from 'node:assert/strict';
import { execFile } from 'node:child_process';
import { promisify } from 'node:util';
import { createHash } from 'node:crypto';
import { mkdtemp, readFile, readdir, rm, stat, symlink, writeFile } from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { MAX_AGE_MS } from '../src/server.mjs';

const run = promisify(execFile);
const cli = fileURLToPath(new URL('../src/read-events.mjs', import.meta.url));
const vectors = fileURLToPath(new URL('./receiver.test.mjs', import.meta.url));
const install = 'a'.repeat(64);
const tokenHash = 'b'.repeat(64);
const id = n => `00000000-0000-4000-8000-${String(n).padStart(12, '0')}`;
const requestId = id(31);
const digest = bytes => 'sha256=' + createHash('sha256').update(bytes).digest('hex');
const voice = { type: 'voice.command', atMs: 110, occurrenceId: id(11), requestId,
  route: 'local', action: 'heating', outcome: 'success', durationMs: 55 };
const hybrid = { type: 'hybrid.summary', atMs: 120, stage: 'sampling', outcome: 'gap',
  category: 'sampling_gap', count: 2 };
const lifecycle = { type: 'voice.lifecycle', atMs: 90, requestId, state: 'listening', durationMs: 0 };

async function fixture(t) {
  const dir = await mkdtemp(path.join(os.tmpdir(), 'bydmate-reader-'));
  t.after(() => rm(dir, { recursive: true, force: true }));
  const { stdout } = await run(process.execPath, [vectors, '--fixtures']);
  const template = JSON.parse(JSON.parse(stdout).acceptedBatchJson);
  const now = Date.now();
  const filename = (n, hash = tokenHash) => path.join(dir, `${hash}.${id(n)}.batch.json`);
  function record(n, { events = [], logcat = [], hash = install, receivedAtMs = now, changeBody = b => b } = {}) {
    const batch = structuredClone(template);
    batch.batchId = id(n);
    batch.app.installIdHash = hash;
    batch.events = events;
    batch.logcat.entries = logcat;
    const body = Buffer.from(changeBody(JSON.stringify(batch)));
    return { tokenHash, batchId: id(n), digest: digest(body), receivedAtMs, body: body.toString('base64') };
  }
  async function write(n, options) { await writeFile(filename(n), JSON.stringify(record(n, options))); }
  async function lookup(...args) {
    const { stdout } = await run(process.execPath, [cli, '--data-dir', dir, '--install-hash', install,
      '--from-ms', '90', '--to-ms', '120', ...args]);
    return JSON.parse(stdout);
  }
  return { dir, filename, record, write, lookup, now };
}

test('looks up an entire voice request and the adjacent hybrid incident in event time order', async t => {
  const f = await fixture(t);
  await f.write(1, { events: [hybrid, voice, { ...hybrid, atMs: 121 }] });
  await f.write(2, { logcat: [lifecycle], events: [{ ...lifecycle, atMs: 89 }] });
  await f.write(3, { hash: 'c'.repeat(64), events: [voice] });
  const result = await f.lookup();
  assert.deepEqual(result.events.map(row => [row.batchId, row.source, row.event]),
    [[id(2), 'logcat', lifecycle], [id(1), 'events', voice], [id(1), 'events', hybrid]]);
  assert.deepEqual((await f.lookup('--request-id', requestId)).events.map(row => row.event), [lifecycle, voice]);
  for (const privateValue of [tokenHash, 'digest', 'body', 'head_unit', 'Bearer']) {
    assert.ok(!JSON.stringify(result).includes(privateValue));
  }
});

test('counts invalid, unreadable and expired records while leaving every file intact', async t => {
  const f = await fixture(t);
  await f.write(1, { events: [voice] });
  await f.write(2, { receivedAtMs: f.now - MAX_AGE_MS });
  await f.write(3, { events: [{ ...voice, transcript: 'private' }] });
  await f.write(4, { changeBody: body => body.replace('"schemaVersion":1', '"schemaVersion":1,"schemaVersion":1') });
  await writeFile(f.filename(5), JSON.stringify({ ...f.record(5), digest: digest('mismatch') }));
  await writeFile(f.filename(6), JSON.stringify({ ...f.record(6), bearerToken: 'private' }));
  await writeFile(f.filename(7), JSON.stringify(f.record(8)));
  await writeFile(f.filename(9), '{');
  await writeFile(f.filename(10), JSON.stringify({ ...f.record(10), body: f.record(10).body + '\n' }));
  await writeFile(f.filename(11), JSON.stringify(f.record(11)).replace('{"tokenHash":', '{"receivedAtMs":0,"tokenHash":'));
  await symlink(f.filename(1), f.filename(12));
  await writeFile(f.filename(13), 'x'.repeat(100_000));
  await writeFile(path.join(f.dir, 'unrelated.tmp'), 'private');
  const contents = async () => Promise.all((await readdir(f.dir)).sort().map(async name => {
    const file = path.join(f.dir, name);
    return [name, (await stat(file)).mtimeMs, await readFile(file, 'utf8')];
  }));
  const before = await contents();
  const result = await f.lookup();
  assert.deepEqual(result.events.map(row => row.event), [voice]);
  assert.deepEqual(result.skipped, { expired: 1, invalid: 9, unreadable: 1 });
  assert.deepEqual(await contents(), before);
});

test('keeps the newest matching events within the limit and prints them oldest first', async t => {
  const f = await fixture(t);
  await f.write(1, { events: [hybrid, voice] });
  await f.write(2, { logcat: [lifecycle] });
  const result = await f.lookup('--limit', '2');
  assert.deepEqual(result.events.map(row => row.event), [voice, hybrid]);
  assert.equal(result.omittedByLimit, 1);
  for (const args of [['--limit', '1001'], ['--limit', '0'], ['--request-id', 'bad'], ['--unknown', 'value'],
    ['--from-ms', '90'], ['--install-hash', install]]) {
    await assert.rejects(f.lookup(...args), { code: 1, stdout: '', stderr: 'invalid_arguments\n' });
  }
});

test('rejects reversed windows and reports inaccessible stores without printing the path', async () => {
  const args = ['--data-dir', cli, '--install-hash', install];
  const read = (from, to) => run(process.execPath, [cli, ...args, '--from-ms', from, '--to-ms', to]);
  await assert.rejects(read('120', '90'), { code: 1, stdout: '', stderr: 'invalid_arguments\n' });
  await assert.rejects(read('90', '120'), { code: 1, stdout: '', stderr: 'store_unavailable\n' });
});
