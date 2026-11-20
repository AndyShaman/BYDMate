import { constants } from 'node:fs';
import { open, opendir } from 'node:fs/promises';
import path from 'node:path';
import { DIGEST, HASH, UUID, parseBatchJson } from './protocol.mjs';
import { MAX_AGE_MS, MAX_BODY_BYTES, sha256 } from './server.mjs';

const filenamePattern = /^([0-9a-f]{64})\.([0-9a-f-]{36})\.batch\.json$/;
const recordKeys = ['tokenHash', 'batchId', 'digest', 'receivedAtMs', 'body'];
const maxBase64Bytes = Math.ceil(MAX_BODY_BYTES / 3) * 4;
const maxRecordBytes = maxBase64Bytes + 512;
const decoder = new TextDecoder('utf-8', { fatal: true });

function parseArguments(args) {
  const allowed = ['--data-dir', '--install-hash', '--from-ms', '--to-ms', '--request-id', '--limit'];
  const options = new Map();
  for (let i = 0; i < args.length; i += 2) {
    const [key, value] = [args[i], args[i + 1]];
    if (!allowed.includes(key) || options.has(key) || !value || value.startsWith('--')) return null;
    options.set(key, value);
  }
  const dataDir = options.get('--data-dir');
  const installHash = options.get('--install-hash');
  const fromMs = unsigned(options.get('--from-ms'));
  const toMs = unsigned(options.get('--to-ms'));
  const requestId = options.get('--request-id');
  const limit = unsigned(options.get('--limit') ?? '200');
  if (!dataDir || installHash?.length !== 64 || !HASH.test(installHash) ||
      fromMs === null || toMs === null || fromMs > toMs ||
      (requestId !== undefined && (requestId.length !== 36 || !UUID.test(requestId))) ||
      limit === null || limit < 1 || limit > 1000) return null;
  return { dataDir, installHash, fromMs, toMs, requestId, limit };
}

function unsigned(text) {
  if (text === undefined || /[^0-9]/.test(text)) return null;
  const number = Number(text);
  return Number.isSafeInteger(number) ? number : null;
}

async function readRecord(file) {
  const handle = await open(file, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK);
  try {
    if (!(await handle.stat()).isFile()) throw new Error('not_regular_file');
    const bytes = Buffer.alloc(maxRecordBytes + 1);
    let length = 0;
    while (length < bytes.length) {
      const { bytesRead } = await handle.read(bytes, length, bytes.length - length, length);
      if (bytesRead === 0) break;
      length += bytesRead;
    }
    return bytes.subarray(0, length);
  } finally {
    await handle.close();
  }
}

function decodeRecord(bytes, tokenHash, batchId) {
  if (bytes.length > maxRecordBytes) throw new Error('record_size');
  const json = decoder.decode(bytes);
  const record = JSON.parse(json);
  // Every envelope member is scalar. Count the keys before JSON.parse can hide a duplicate.
  const tokens = json.match(/"(?:[^"\\]|\\.)*"|:/gs) ?? [];
  if (record === null || typeof record !== 'object' || Array.isArray(record) ||
      Object.keys(record).length !== recordKeys.length || !recordKeys.every(key => Object.hasOwn(record, key)) ||
      tokens.filter(token => token === ':').length !== recordKeys.length ||
      record.tokenHash !== tokenHash || record.batchId !== batchId ||
      typeof record.digest !== 'string' || record.digest.length !== 71 || !DIGEST.test(record.digest) ||
      !Number.isSafeInteger(record.receivedAtMs) || record.receivedAtMs < 0 ||
      typeof record.body !== 'string' || record.body.length > maxBase64Bytes) throw new Error('record_schema');
  const body = Buffer.from(record.body, 'base64');
  if (body.length > MAX_BODY_BYTES || body.toString('base64') !== record.body ||
      `sha256=${sha256(body)}` !== record.digest) throw new Error('record_body');
  const batch = parseBatchJson(decoder.decode(body));
  if (batch.batchId !== batchId) throw new Error('batch_id');
  return { batch, receivedAtMs: record.receivedAtMs };
}

function compare(a, b) {
  return a.event.atMs - b.event.atMs || a.batchId.localeCompare(b.batchId) ||
    a.source.localeCompare(b.source) || a.index - b.index || a.filename.localeCompare(b.filename);
}

async function lookup({ dataDir, installHash, fromMs, toMs, requestId, limit }) {
  const skipped = { expired: 0, invalid: 0, unreadable: 0 };
  const expiresAt = Date.now() - MAX_AGE_MS;
  let matching = 0;
  const results = [];
  const directory = await opendir(dataDir);
  for await (const entry of directory) {
    const filename = entry.name;
    const name = filename.match(filenamePattern);
    if (!name || name[0] !== filename || !UUID.test(name[2])) continue;
    const [, tokenHash, batchId] = name;
    let bytes;
    try {
      bytes = await readRecord(path.join(dataDir, filename));
    } catch {
      skipped.unreadable++;
      continue;
    }
    let stored;
    try {
      stored = decodeRecord(bytes, tokenHash, batchId);
    } catch {
      skipped.invalid++;
      continue;
    }
    if (stored.receivedAtMs <= expiresAt) {
      skipped.expired++;
      continue;
    }
    if (stored.batch.app.installIdHash !== installHash) continue;

    for (const [source, events] of [['events', stored.batch.events], ['logcat', stored.batch.logcat.entries]]) {
      for (const [index, event] of events.entries()) {
        if (event.atMs < fromMs || event.atMs > toMs ||
            (requestId !== undefined && event.requestId !== requestId)) continue;
        matching++;
        results.push({ batchId, source, event, index, filename });
      }
    }
    results.sort(compare);
    if (results.length > limit) results.splice(0, results.length - limit);
  }
  return {
    events: results.map(({ batchId, source, event }) => ({ batchId, source, event })),
    skipped,
    omittedByLimit: matching - results.length,
  };
}

const options = parseArguments(process.argv.slice(2));
if (!options) {
  console.error('invalid_arguments');
  process.exitCode = 1;
} else {
  try {
    console.log(JSON.stringify(await lookup(options)));
  } catch {
    console.error('store_unavailable');
    process.exitCode = 1;
  }
}
