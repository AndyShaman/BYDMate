import test from 'node:test';
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { mkdtemp, mkdir, writeFile, readFile, readdir, rm, stat } from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import http from 'node:http';
import { createReceiver } from '../src/server.mjs';
import { provisionInstall } from '../src/provision-install.mjs';
import { ENDPOINT, HOST, validateBatch, validateImport } from '../src/protocol.mjs';

const hash = value => createHash('sha256').update(value).digest('hex');
const token = 'a'.repeat(43);
const tokenHash = hash(token);
const id = '12345678-1234-4234-8234-123456789abc';
// Exported JSON strings are the compatibility vectors for the app's Step 2 tests.
export const acceptedBatchJson = JSON.stringify({
  schemaVersion: 1, batchId: id, createdAtMs: 1,
  app: { version: '1.0-2', versionCode: 1, buildType: 'debug', installIdHash: 'a'.repeat(64) },
  environment: { apiLevel: 29, manufacturer: 'byd', model: 'head_unit', capabilities: { microphone: true, overlay: false, notificationListener: true } },
  logcat: { entries: [{ type: 'voice.lifecycle', atMs: 0, state: 'listening', durationMs: 300000, reason: 'none' }], droppedUnrecognisedLines: 0, truncatedLogEvents: 0 },
  events: [
    { type: 'voice.failure', atMs: 1, stage: 'failed', reason: 'unknown', exceptionClass: 'Other' },
    { type: 'connection.request', atMs: 2, backend: 'local_asr', operation: 'recognize', durationMs: 120000, outcome: 'success', httpStatus: 200 },
    { type: 'connection.failure', atMs: 3, backend: 'openclaw', phase: 'connect', reason: 'transport', exceptionClass: 'IOException', retryable: true }
  ], counters: { captureDropped: 0, queueDropped: 0, storageFailures: 0 }
});
export const acceptedImportJson = JSON.stringify({ schemaVersion: 1, endpoint: ENDPOINT, bearerToken: token });
const changed = fn => { const v = JSON.parse(acceptedBatchJson); fn(v); return JSON.stringify(v); };
export const rejectedBatchJson = [
  changed(v => { v.message = 'secret'; }), changed(v => { v.schemaVersion = 2; }),
  changed(v => { delete v.counters; }), changed(v => { v.app.version = 'https://example.com'; }),
  changed(v => { v.app.versionCode = 0; }), changed(v => { v.app.extra = true; }),
  changed(v => { v.environment.manufacturer = 'BYD raw'; }), changed(v => { v.environment.apiLevel = 28; }),
  changed(v => { v.environment.capabilities.microphone = 1; }), changed(v => { v.environment.capabilities.extra = true; }),
  changed(v => { v.logcat.entries[0].message = 'token'; }), changed(v => { v.logcat.entries[0].state = 'arbitrary'; }),
  changed(v => { v.logcat.entries[0].durationMs = 300001; }), changed(v => { v.logcat.extra = 0; }),
  changed(v => { v.events[0].exceptionClass = 'CustomException: secret'; }), changed(v => { v.events[0].reason = null; }),
  changed(v => { v.events[0].durationMs = -1; }), changed(v => { v.events[1].durationMs = 120001; }),
  changed(v => { v.events[1].httpStatus = 600; }), changed(v => { v.events[1].operation = 'delete'; }),
  changed(v => { v.events[2].retryable = 'true'; }), changed(v => { v.events[2].phase = 'unknown'; }),
  changed(v => { v.events.push({ type: 'journal.raw', atMs: 1, text: 'secret' }); }),
  changed(v => { v.counters.captureDropped = 9007199254740992; }), changed(v => { v.counters.extra = 0; }),
  changed(v => { v.createdAtMs = 1.5; }), changed(v => { v.batchId = id.toUpperCase(); }),
  changed(v => { v.environment.model = { latitude: 1 }; }), changed(v => { v.events = null; }),
  changed(v => { delete v.events[2].reason; }), changed(v => { v.app.installIdHash = 'A'.repeat(64); }),
  changed(v => { v.app.version = ''; }), changed(v => { v.app.version = '1'.repeat(33); }),
  changed(v => { v.app.buildType = 'staging'; }), changed(v => { v.environment.apiLevel = 101; }),
  changed(v => { v.environment.extra = 1; }), changed(v => { v.logcat.entries = [null]; }),
  changed(v => { v.events[0].atMs = -1; }), changed(v => { v.events[0].stage = 'raw'; }),
  changed(v => { v.events[1].backend = 'https://secret'; }), changed(v => { v.events[1].outcome = 'other'; }),
  changed(v => { v.events[1].httpStatus = 99; }), changed(v => { v.events[2].exceptionClass = 'Error'; }),
  changed(v => { v.logcat.droppedUnrecognisedLines = -1; }), changed(v => { v.logcat.truncatedLogEvents = 1.1; }),
  changed(v => { v.counters.queueDropped = '0'; }), changed(v => { delete v.environment.capabilities.overlay; }),
  changed(v => { v.events[0].type = '__proto__'; }), changed(v => { v.batchId += '\n'; }),
  changed(v => { v.app.installIdHash += '\n'; }), changed(v => { v.app.version += '\n'; })
];
export const rejectedImportJson = [ '{}', JSON.stringify({ ...JSON.parse(acceptedImportJson), extra: 1 }),
  JSON.stringify({ ...JSON.parse(acceptedImportJson), endpoint: 'https://evil.test:9443' }),
  JSON.stringify({ ...JSON.parse(acceptedImportJson), bearerToken: 'bad' }),
  JSON.stringify({ ...JSON.parse(acceptedImportJson), schemaVersion: 2 }),
  JSON.stringify({ ...JSON.parse(acceptedImportJson), bearerToken: token + '\n' }),
  JSON.stringify({ ...JSON.parse(acceptedImportJson), bearerToken: null }),
  JSON.stringify({ ...JSON.parse(acceptedImportJson), endpoint: ENDPOINT + '/' }) ];

const occurrence = index => `00000000-0000-4000-8000-${String(index).padStart(12, '0')}`;
const requestId = occurrence(20);
const command = { type: 'voice.command', atMs: 4, occurrenceId: occurrence(1), requestId,
  route: 'local', outcome: 'success', durationMs: 300000, action: 'heating' };
const refused = { type: 'voice.command', atMs: 5, occurrenceId: occurrence(2), requestId: occurrence(21),
  route: 'refused', outcome: 'refused', durationMs: 0, refusalReason: 'command_negated' };
const action = { type: 'app.action', atMs: 9, occurrenceId: occurrence(7), action: 'settings_change',
  target: 'voice', outcome: 'success' };
const sampling = { type: 'hybrid.summary', atMs: 13, stage: 'sampling', outcome: 'available',
  category: 'fresh_rpm', count: 65535 };
const lifecycle = { type: 'app.lifecycle', atMs: 13, stage: 'dependency', outcome: 'unavailable', category: 'vehicle_api' };
const trip = { type: 'hybrid.summary', atMs: 14, stage: 'tracking', outcome: 'success', category: 'drive_open' };
const reconciliation = { type: 'hybrid.summary', atMs: 15, stage: 'reconciliation', outcome: 'rejected',
  category: 'conflicting_live_frames', count: 1 };
const vpnRequest = { type: 'tailscale.request', atMs: 16, origin: 'start', outcome: 'sent' };
const vpnSkipped = { type: 'tailscale.request', atMs: 17, origin: 'wake', outcome: 'skipped', skipReason: 'unpaired' };
const vpnState = { type: 'vpn.state', atMs: 18, state: 'up', change: 'changed', previousStateMs: 7000 };
const acceptedExpandedBatchJson = changed(v => {
  v.logcat.entries.push({ ...v.logcat.entries[0], requestId });
  v.events.push({ ...v.events[0], requestId }, command, refused,
    { type: 'voice.command', atMs: 6, occurrenceId: occurrence(3), requestId: occurrence(22),
      route: 'assistant', outcome: 'handed_off', durationMs: 800 },
    { type: 'voice.command', atMs: 7, occurrenceId: occurrence(4), requestId: occurrence(23),
      route: 'unrecognized', outcome: 'no_match', durationMs: 80 },
    { ...command, atMs: 8, occurrenceId: occurrence(5), requestId: occurrence(24), outcome: 'cancelled', action: 'other' },
    action, { ...action, occurrenceId: occurrence(8) },
    { ...action, atMs: 10, occurrenceId: occurrence(9), action: 'dispatch', target: 'param', outcome: 'failure' },
    { ...action, atMs: 11, occurrenceId: occurrence(10), action: 'trip_reset_manual', target: 'trip_1' },
    { ...action, atMs: 12, occurrenceId: occurrence(11), action: 'trip_reset_automatic', target: 'trip_2' },
    { ...action, atMs: 13, occurrenceId: occurrence(12), action: 'restore', target: 'configuration', outcome: 'failure' },
    { ...action, atMs: 13, occurrenceId: occurrence(13), action: 'navigate', target: 'dashboard' },
    { ...action, atMs: 13, occurrenceId: occurrence(14), action: 'backup', target: 'configuration' },
    { ...action, atMs: 13, occurrenceId: occurrence(15), action: 'tracking_start', target: 'tracking_service', outcome: 'started' },
    { ...action, atMs: 14, occurrenceId: occurrence(15), action: 'tracking_start', target: 'tracking_service' },
    lifecycle, { ...lifecycle, stage: 'process_start', category: 'application', outcome: 'success' },
    { ...lifecycle, stage: 'service_stop', category: 'tracking_service', outcome: 'success' },
    ...['fresh_rpm', 'fresh_fuel', 'fresh_soc', 'fresh_hev'].map(category => ({ ...sampling, category })),
    { ...sampling, outcome: 'gap', category: 'sampling_gap', count: 1 },
    { ...sampling, outcome: 'rejected', category: 'gap', count: 1 },
    { ...sampling, outcome: 'rejected', category: 'counter_jump', count: 1 },
    reconciliation, trip, { ...trip, stage: 'reset', category: 'cut_unavailable', outcome: 'skipped' },
    vpnRequest, vpnSkipped, vpnState,
    ...['receiver_missing', 'send_failed', 'error'].map(outcome => ({ ...vpnRequest, outcome })),
    ...['timer', 'status', 'network'].map(origin => ({ ...vpnRequest, origin })),
    ...['disabled', 'invalid_endpoint', 'awaiting_approval', 'revoked', 'identity_changed']
      .map(skipReason => ({ ...vpnSkipped, skipReason })),
    { ...vpnState, state: 'down', change: 'initial', previousStateMs: 0 });
});
const withEvent = event => changed(v => { v.events.push(event); });
const rejectedExpandedBatchJson = Object.entries({
  transcript: { ...command, transcript: 'synthetic speech' },
  coordinates: { ...action, latitude: 0, longitude: 0 },
  enumInjection: { ...command, action: 'heating\nsynthetic text' },
  unknownTarget: { ...action, target: 'synthetic package' },
  unrelatedTarget: { ...action, target: 'trip_1' },
  unsafeException: { ...lifecycle, exceptionClass: 'IOException: synthetic secret' },
  legacyException: { type: 'voice.failure', atMs: 1, stage: 'failed', reason: 'unknown',
    exceptionClass: 'IOException: synthetic secret', requestId },
  oversizedCount: { ...sampling, count: 65536 },
  negativeCount: { ...sampling, count: -1 },
  fractionalCount: { ...sampling, count: 1.5 },
  stringCount: { ...sampling, count: '1' },
  nestedCounts: { ...sampling, count: { signal: 1 } },
  wrongSamplingCategory: { ...sampling, category: 'gap' },
  wrongReconciliationCategory: { ...reconciliation, category: 'fresh_soc' },
  missingCount: { ...trip, stage: 'sampling', outcome: 'available', category: 'fresh_rpm' },
  nullCount: { ...trip, count: null },
  wrongLifecycleCategory: { ...lifecycle, category: 'application' },
  missingRefusal: { ...command, route: 'refused', outcome: 'refused' },
  nullRefusal: { ...refused, refusalReason: null },
  wrongRouteOutcome: { ...refused, outcome: 'handed_off' },
  nullAction: { ...command, action: null },
  actionOnAssistant: { ...command, route: 'assistant' },
  longVoiceDuration: { ...command, durationMs: 300001 },
  badOccurrence: { ...action, occurrenceId: 'synthetic id' },
  badRequest: { ...command, requestId: requestId + '\n' },
  nullRequest: { type: 'voice.lifecycle', atMs: 1, state: 'done', durationMs: 0, requestId: null },
  requestOnConnection: { type: 'connection.request', atMs: 1, backend: 'local_asr',
    operation: 'recognize', durationMs: 0, outcome: 'success', requestId },
  unknownVpnOrigin: { ...vpnRequest, origin: 'stale' },
  unknownVpnOutcome: { ...vpnRequest, outcome: 'success' },
  skipReasonOnSent: { ...vpnRequest, skipReason: 'unpaired' },
  missingSkipReason: { ...vpnSkipped, skipReason: undefined },
  unknownSkipReason: { ...vpnSkipped, skipReason: 'synthetic reason' },
  extraVpnRequestKey: { ...vpnRequest, host: 'synthetic.example' },
  unknownVpnState: { ...vpnState, state: 'connected' },
  unknownVpnChange: { ...vpnState, change: 'replayed' },
  initialWithDuration: { ...vpnState, change: 'initial', previousStateMs: 5 },
  negativeVpnDuration: { ...vpnState, previousStateMs: -1 },
  fractionalVpnDuration: { ...vpnState, previousStateMs: 1.5 },
  missingVpnDuration: { ...vpnState, previousStateMs: undefined },
  extraVpnStateKey: { ...vpnState, network: 'tun0' },
}).map(([name, value]) => ({ name, batchJson: withEvent(value) }));

function requestTo(server, body = acceptedBatchJson, headers = {}) {
    return new Promise((resolve, reject) => {
      const req = http.request({ host: '127.0.0.1', port: server.address().port, method: 'POST', path: '/v1/diagnostic-batches', headers: {
        host: HOST, authorization: `Bearer ${token}`, 'content-type': 'application/json',
        'x-bydmate-batch': id, 'x-bydmate-digest': `sha256=${hash(body)}`, ...headers
      } }, res => { let text = ''; res.on('data', b => { text += b; }); res.on('end', () => resolve({ status: res.statusCode, body: JSON.parse(text) })); });
      req.on('error', reject); req.end(body);
    });
  }

async function fixture(t, options = {}) {
  const root = await mkdtemp(path.join(os.tmpdir(), 'bydmate-test-'));
  const dataDir = path.join(root, 'data');
  const tokensFile = path.join(root, 'tokens.json');
  await writeFile(tokensFile, JSON.stringify([tokenHash]));
  const logs = [];
  const server = await createReceiver({ dataDir, tokensFile, host: HOST, logger: row => logs.push(row), ...options });
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  t.after(async () => { await new Promise(resolve => server.close(resolve)); await rm(root, { recursive: true, force: true }); });
  const send = (body, headers) => requestTo(server, body, headers);
  return { root, dataDir, tokensFile, logs, send, server };
}
async function records(dir) { return (await readdir(dir, { recursive: true })).filter(n => n.endsWith('.batch.json')); }

if (process.argv.includes('--fixtures')) {
  process.stdout.write(JSON.stringify({ acceptedBatchJson, acceptedImportJson, rejectedBatchJson, rejectedImportJson }, null, 2) + '\n');
} else if (process.argv.includes('--expanded-fixtures')) {
  process.stdout.write(JSON.stringify({ acceptedExpandedBatchJson, rejectedExpandedBatchJson }) + '\n');
} else {
test('navigate event with target stats is accepted', () => {
  const batch = JSON.parse(withEvent({ ...action, action: 'navigate', target: 'stats' }));
  assert.equal(validateBatch(batch), true);
});
test('wire fixtures: accepted and rejected batches and imports', () => {
  assert.equal(validateBatch(JSON.parse(acceptedBatchJson)), true);
  assert.equal(validateImport(JSON.parse(acceptedImportJson)), true);
  for (const json of rejectedBatchJson) assert.throws(() => validateBatch(JSON.parse(json)), undefined, json);
  for (const json of rejectedImportJson) assert.throws(() => validateImport(JSON.parse(json)), undefined, json);
});
test('valid acknowledgement, exact body storage and identical retry', async t => {
  const f = await fixture(t); const first = await f.send();
  assert.deepEqual(first, { status: 200, body: { batchId: id, digest: `sha256=${hash(acceptedBatchJson)}` } });
  assert.deepEqual(await f.send(), first);
  const files = await records(f.dataDir); assert.equal(files.length, 1);
  const record = JSON.parse(await readFile(path.join(f.dataDir, files[0]), 'utf8'));
  assert.equal(Buffer.from(record.body, 'base64').toString(), acceptedBatchJson);
  assert.equal((await stat(path.join(f.dataDir, files[0]))).mode & 0o777, 0o600);
});
test('expanded v1 batch keeps repeated occurrences and receives the same receipt after restart', async t => {
  assert.equal(validateBatch(JSON.parse(acceptedExpandedBatchJson)), true);
  const f = await fixture(t);
  const expected = { status: 200, body: { batchId: id, digest: `sha256=${hash(acceptedExpandedBatchJson)}` } };
  assert.deepEqual(await f.send(acceptedExpandedBatchJson), expected);
  await new Promise(resolve => f.server.close(resolve));
  const restarted = await createReceiver({ dataDir: f.dataDir, tokensFile: f.tokensFile, host: HOST, logger: () => {} });
  await new Promise(resolve => restarted.listen(0, '127.0.0.1', resolve));
  t.after(() => new Promise(resolve => restarted.close(resolve)));
  assert.deepEqual(await requestTo(restarted, acceptedExpandedBatchJson), expected);
  const files = await records(f.dataDir);
  assert.equal(files.length, 1);
  const record = JSON.parse(await readFile(path.join(f.dataDir, files[0]), 'utf8'));
  const body = Buffer.from(record.body, 'base64').toString();
  assert.equal(body, acceptedExpandedBatchJson);
  const repeats = JSON.parse(body).events.filter(event => event.action === 'settings_change');
  assert.deepEqual(repeats, [action, { ...action, occurrenceId: occurrence(8) }]);
});
test('expanded v1 schema rejects unsafe values before persistence', async t => {
  const f = await fixture(t);
  for (const { name, batchJson } of rejectedExpandedBatchJson) {
    assert.throws(() => validateBatch(JSON.parse(batchJson)), /invalid_schema/, name);
    assert.equal((await f.send(batchJson)).status, 400, name);
  }
  assert.deepEqual(await records(f.dataDir), []);
});
test('repeated ID with changed bytes conflicts, including concurrent retries', async t => {
  const f = await fixture(t);
  const initial = await Promise.all([f.send(), f.send()]);
  assert.deepEqual(initial.map(r => r.status), [200, 200]); assert.deepEqual(initial[0], initial[1]);
  assert.equal((await records(f.dataDir)).length, 1);
  assert.equal((await f.send(changed(v => { v.createdAtMs = 2; }))).status, 409);
  const replies = await Promise.all([f.send(), f.send()]); assert.deepEqual(replies.map(r => r.status), [200, 200]);
});
test('all invalid schema/typed fixtures rejected before persistence', async t => {
  const f = await fixture(t);
  for (const body of rejectedBatchJson) assert.equal((await f.send(body)).status, 400, body);
  assert.equal((await f.send('{')).status, 400); assert.deepEqual(await records(f.dataDir), []);
});
test('duplicate JSON keys are rejected before persistence', async t => {
  const cases = {
    'batch object': acceptedBatchJson.replace('"schemaVersion":1', '"schemaVersion":2,"schemaVersion":1'),
    'nested object': acceptedBatchJson.replace('"microphone":true', '"microphone":false,"microphone":true'),
    'escaped batch key': acceptedBatchJson.replace('"schemaVersion":1', '"schemaVersion":2,"schema\\u0056ersion" : 1'),
    'escaped key in an array element': acceptedBatchJson.replace('"backend":"local_asr"',
      '"back\\u0065nd":"openclaw","backend":"local_asr"')
  };
  for (const [name, body] of Object.entries(cases)) {
    await t.test(name, async t => {
      const f = await fixture(t);
      assert.deepEqual(JSON.parse(body), JSON.parse(acceptedBatchJson));
      assert.deepEqual(await f.send(body), { status: 400, body: {} });
      assert.equal(f.logs.at(-1).reason, 'schema');
      assert.deepEqual(await readdir(f.dataDir), []);
    });
  }
});
test('separate JSON objects can reuse keys with escaped spellings and values', async t => {
  const f = await fixture(t);
  // Both events have a backend field. Escape one spelling and its value on the wire.
  const body = acceptedBatchJson.replace('"backend":"local_asr"', '"back\\u0065nd" : "local\\u005fasr"');
  assert.deepEqual(JSON.parse(body), JSON.parse(acceptedBatchJson));
  const expected = { status: 200, body: { batchId: id, digest: 'sha256=' + hash(body) } };
  assert.deepEqual(await f.send(body), expected);
  assert.deepEqual(await f.send(body), expected);
  const files = await records(f.dataDir);
  assert.equal(files.length, 1);
  const record = JSON.parse(await readFile(path.join(f.dataDir, files[0]), 'utf8'));
  assert.equal(Buffer.from(record.body, 'base64').toString(), body);
});
test('digest, UUID header mismatch and 64 KiB limit rejected before persistence', async t => {
  const f = await fixture(t);
  for (const digest of ['sha256=' + '0'.repeat(64), hash(acceptedBatchJson), 'sha256=' + 'A'.repeat(64)])
    assert.equal((await f.send(acceptedBatchJson, { 'x-bydmate-digest': digest })).status, 400);
  assert.equal((await f.send(acceptedBatchJson, { 'x-bydmate-batch': '22345678-1234-4234-8234-123456789abc' })).status, 400);
  assert.equal((await f.send(' '.repeat(65537))).status, 413);
  assert.deepEqual(await records(f.dataDir), []);
});
test('exact 64 KiB batch accepted, one extra byte rejected', async t => {
  const f = await fixture(t); const body = acceptedBatchJson.padEnd(65536, ' ');
  assert.equal((await f.send(body)).status, 200); assert.equal((await f.send(body + ' ')).status, 413);
});
test('missing, invalid and revoked bearer rejected', async t => {
  const f = await fixture(t);
  for (const authorization of ['', 'Bearer bad', `Bearer ${'b'.repeat(43)}`]) assert.equal((await f.send(acceptedBatchJson, { authorization })).status, 401);
  await writeFile(f.tokensFile, '[]'); assert.equal((await f.send()).status, 401);
  assert.deepEqual(await records(f.dataDir), []);
});
test('wrong configured host is rejected at construction', async t => {
  const root = await mkdtemp(path.join(os.tmpdir(), 'bydmate-host-')); t.after(() => rm(root, { recursive: true, force: true }));
  await assert.rejects(createReceiver({ dataDir: root, host: 'localhost:9443', tokensFile: path.join(root, 'tokens.json') }), /host/);
});
test('Host must be exact; forwarded headers provide no trust', async t => {
  const f = await fixture(t);
  assert.equal((await f.send(acceptedBatchJson, { host: 'localhost:9443', 'x-forwarded-host': HOST, forwarded: `host=${HOST}` })).status, 421);
  assert.equal((await f.send(acceptedBatchJson, { 'x-forwarded-host': 'evil.test', forwarded: 'host=evil.test' })).status, 200);
});
test('interrupted temporary write leaves no acknowledgement and startup removes temporary file', async t => {
  const f = await fixture(t, { beforeRename: () => { throw new Error('simulated interruption'); } });
  assert.equal((await f.send()).status, 503); assert.deepEqual(await records(f.dataDir), []);
  assert.equal((await readdir(f.dataDir)).some(n => n.endsWith('.tmp')), true);
  await new Promise(resolve => f.server.close(resolve));
  const recovery = await createReceiver({ dataDir: f.dataDir, tokensFile: f.tokensFile, host: HOST, logger: () => {} });
  await new Promise(resolve => recovery.listen(0, '127.0.0.1', resolve));
  t.after(() => new Promise(resolve => recovery.close(resolve)));
  assert.equal((await readdir(f.dataDir, { recursive: true })).some(n => n.endsWith('.tmp')), false);
  assert.equal((await requestTo(recovery)).status, 200);
  assert.equal((await records(f.dataDir)).length, 1);
});
test('logs contain only allowlisted metadata and never token or body data', async t => {
  const f = await fixture(t); await f.send(); await f.send(acceptedBatchJson, { authorization: 'Bearer bad' });
  assert.equal(f.logs.length, 2);
  for (const row of f.logs) assert.deepEqual(Object.keys(row).sort(), ['batchId', 'bytes', 'outcome', 'reason', 'tokenHashPrefix']);
  const text = JSON.stringify(f.logs); assert.equal(text.includes(token), false); assert.equal(text.includes('installIdHash'), false);
});
test('retention evicts by receiver time and actual disk bytes, including index overhead', async t => {
  let now = 1000;
  const f = await fixture(t, { now: () => now, maxBytes: 3000 });
  assert.equal((await f.send()).status, 200);
  now += 1;
  const second = changed(v => { v.batchId = '22345678-1234-4234-8234-123456789abc'; });
  assert.equal((await f.send(second, { 'x-bydmate-batch': JSON.parse(second).batchId })).status, 200);
  assert.equal((await records(f.dataDir)).length, 1);
  now += 14 * 24 * 60 * 60 * 1000;
  assert.equal((await f.send(acceptedBatchJson, { authorization: '' })).status, 401);
  assert.deepEqual(await records(f.dataDir), []);
});

// Exact syntax includes rejection of trailing whitespace.
test('UUIDs, hashes, versions and tokens reject trailing newlines', async t => {
  for (const mutate of [v => { v.batchId += '\n'; }, v => { v.app.installIdHash += '\n'; }, v => { v.app.version += '\n'; }])
    assert.throws(() => validateBatch(JSON.parse(changed(mutate))));
  assert.throws(() => validateImport({ ...JSON.parse(acceptedImportJson), bearerToken: token + '\n' }));
});

test('provisioning generates one private import and persists only its hash', async t => {
  const root = await mkdtemp(path.join(os.tmpdir(), 'bydmate-provision-test-'));
  t.after(() => rm(root, { recursive: true, force: true }));
  const registry = path.join(root, 'tokens.json');
  const file = await provisionInstall(registry);
  assert.notEqual(file, registry);
  t.after(() => rm(path.dirname(file), { recursive: true, force: true }));
  const document = JSON.parse(await readFile(file, 'utf8'));
  assert.equal(validateImport(document), true);
  assert.equal(Buffer.from(document.bearerToken, 'base64url').length, 32);
  assert.deepEqual(JSON.parse(await readFile(registry, 'utf8')), [hash(document.bearerToken)]);
  assert.equal((await stat(registry)).mode & 0o777, 0o600);
  assert.equal((await stat(file)).mode & 0o777, 0o600);
  assert.equal((await stat(path.dirname(file))).mode & 0o777, 0o700);
  const second = await provisionInstall(registry);
  t.after(() => rm(path.dirname(second), { recursive: true, force: true }));
  const secondDocument = JSON.parse(await readFile(second, 'utf8'));
  assert.notEqual(secondDocument.bearerToken, document.bearerToken);
  assert.deepEqual(JSON.parse(await readFile(registry, 'utf8')), [hash(document.bearerToken), hash(secondDocument.bearerToken)]);
});
test('listener rejects wildcard or absent bind addresses', async t => {
  const f = await fixture(t);
  assert.throws(() => f.server.listen(0, '0.0.0.0'), /loopback_required/);
  assert.throws(() => f.server.listen(0), /loopback_required/);
});
test('duplicate keys are scoped to token hash, not just batch ID', async t => {
  const f = await fixture(t); assert.equal((await f.send()).status, 200);
  const other = 'b'.repeat(43);
  await writeFile(f.tokensFile, JSON.stringify([tokenHash, hash(other)]));
  assert.equal((await f.send(changed(v => { v.createdAtMs = 2; }), { authorization: `Bearer ${other}` })).status, 200);
  assert.equal((await records(f.dataDir)).length, 2);
});
}
