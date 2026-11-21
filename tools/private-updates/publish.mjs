import { execFile } from 'node:child_process';
import { createHash, createPrivateKey, createPublicKey, randomUUID, sign, verify } from 'node:crypto';
import { link, mkdir, open, readFile, realpath, rename, rm, writeFile } from 'node:fs/promises';
import { hostname } from 'node:os';
import { join, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import { parseArgs, promisify } from 'node:util';
import { MAX_APK_BYTES, MAX_ENVELOPE_BYTES, SHA256, openRegularFile, requireDirectory } from './server.mjs';

const MAX_PAYLOAD_BYTES = 8 * 1024;
const MAX_VERSION = 2_147_483_647;
const MAX_VALIDITY_MS = 14 * 24 * 60 * 60 * 1000;
const CHANNEL = 'bydmate-mini';
const PACKAGE_NAME = 'com.bydmate.app';
const ABI = 'arm64-v8a';
const ENVELOPE_FIELDS = ['payload', 'signature'];
const PAYLOAD_FIELDS = [
  'schemaVersion', 'channel', 'packageName', 'versionCode', 'versionName', 'apkBytes',
  'sha256', 'apkPath', 'minSdk', 'abis', 'expiresAtMs', 'releaseNotes',
];
const decoder = new TextDecoder('utf-8', { fatal: true, ignoreBOM: true });
const exec = promisify(execFile);

function requireValue(condition, message) {
  if (!condition) throw new Error(message);
}

// The v1 JSON subset permits flat objects, integer tokens and arrays of strings.
// Check keys after decoding escapes, before storing each value.
function parseWireObject(bytes, fields) {
  const source = decoder.decode(bytes);
  const tokens = /[ \t\r\n]*("(?:[^"\\\x00-\x1f]|\\(?:["\\/bfnrt]|u[0-9a-fA-F]{4}))*"|-?(?:0|[1-9][0-9]*)|[{}\[\],:]|$)/yu;
  let token = tokens.exec(source)?.[1];
  function next() {
    const current = token;
    requireValue(current, 'Invalid update JSON token');
    token = tokens.exec(source)?.[1];
    return current;
  }
  function expect(expected) {
    requireValue(next() === expected, 'Invalid update JSON structure');
  }
  function string() {
    const current = next();
    requireValue(current.startsWith('"'), 'Expected an update JSON string');
    const value = JSON.parse(current);
    requireValue(value.isWellFormed(), 'Invalid Unicode in update JSON string');
    return value;
  }
  function value() {
    if (token?.startsWith('"')) return string();
    if (token === '[') {
      expect('[');
      const items = [];
      while (token !== ']') {
        if (items.length > 0) expect(',');
        items.push(string());
      }
      expect(']');
      return items;
    }
    const integer = next();
    requireValue(/^-?[0-9]+$/u.test(integer), 'Expected an update JSON integer');
    return Number(integer);
  }

  const result = Object.create(null);
  expect('{');
  for (let index = 0; index < fields.length; index++) {
    if (index > 0) expect(',');
    const field = string();
    requireValue(fields.includes(field) && !Object.hasOwn(result, field), 'Unknown or duplicate update JSON field');
    expect(':');
    result[field] = value();
  }
  expect('}');
  requireValue(token === '', 'Trailing update JSON data');
  return { ...result };
}

function decodeBase64Url(text, maxBytes) {
  requireValue(typeof text === 'string' && /^[A-Za-z0-9_-]+$/u.test(text), 'Invalid update base64url field');
  const bytes = Buffer.from(text, 'base64url');
  requireValue(bytes.length <= maxBytes && bytes.toString('base64url') === text, 'Noncanonical or oversized update base64url field');
  return bytes;
}

function p256(key) {
  requireValue(key.asymmetricKeyType === 'ec' && key.asymmetricKeyDetails.namedCurve === 'prime256v1', 'Expected a P-256 key');
  return key;
}

function loadPin(spki) {
  const key = p256(createPublicKey({ key: spki, type: 'spki', format: 'der' }));
  requireValue(key.export({ type: 'spki', format: 'der' }).equals(spki), 'Expected canonical DER SPKI');
  return key;
}

function inRange(value, min, max) {
  return Number.isSafeInteger(value) && value >= min && value <= max;
}

function requireFresh(payload, nowMs) {
  requireValue(
    inRange(nowMs, 0, Number.MAX_SAFE_INTEGER) && inRange(payload.expiresAtMs - nowMs, 1, MAX_VALIDITY_MS),
    'Update expiry is outside the allowed window',
  );
}

function validatePayload(payload) {
  requireValue(payload.schemaVersion === 1 && payload.channel === CHANNEL && payload.packageName === PACKAGE_NAME,
    'Wrong update schema, channel or package');
  requireValue(inRange(payload.versionCode, 1, MAX_VERSION), 'Invalid APK version code');
  requireValue(typeof payload.versionName === 'string' && /^[A-Za-z0-9.-]{1,32}$/u.test(payload.versionName),
    'Invalid APK version name');
  requireValue(inRange(payload.apkBytes, 1, MAX_APK_BYTES), 'Invalid APK byte length');
  requireValue(typeof payload.sha256 === 'string' && SHA256.test(payload.sha256) &&
    payload.apkPath === `/apk/${payload.sha256}.apk`, 'Invalid APK digest or path');
  requireValue(inRange(payload.minSdk, 29, 100), 'Invalid APK minimum SDK');
  requireValue(Array.isArray(payload.abis) && payload.abis.length === 1 && payload.abis[0] === ABI, 'Wrong APK ABI');
  requireValue(inRange(payload.expiresAtMs, 1, Number.MAX_SAFE_INTEGER), 'Invalid update expiry');
  requireValue(typeof payload.releaseNotes === 'string' && payload.releaseNotes.isWellFormed() &&
    Buffer.byteLength(payload.releaseNotes) <= 4096 && !/[\x00-\x08\x0b\x0c\x0e-\x1f\x7f-\x9f]/u.test(payload.releaseNotes),
  'Invalid release notes');
}

function readSignedEnvelope(envelope, key) {
  requireValue(envelope.length <= MAX_ENVELOPE_BYTES, 'Update envelope exceeds its byte limit');
  const fields = parseWireObject(envelope, ENVELOPE_FIELDS);
  const bytes = decodeBase64Url(fields.payload, MAX_PAYLOAD_BYTES);
  const signature = decodeBase64Url(fields.signature, 72);
  // OpenSSL verifies DER ECDSA with two canonical, in-range integers.
  requireValue(verify('sha256', bytes, key, signature), 'Update signature does not match the pinned key');
  const payload = parseWireObject(bytes, PAYLOAD_FIELDS);
  validatePayload(payload);
  return payload;
}

export function verifyEnvelope(envelope, pin, nowMs) {
  const payload = readSignedEnvelope(envelope, loadPin(pin));
  requireFresh(payload, nowMs);
  return payload;
}

async function readManifest(dir, optional = false) {
  let source;
  try {
    source = await openRegularFile(join(dir, 'manifest.json'), MAX_ENVELOPE_BYTES);
  } catch (error) {
    if (optional && error.code === 'ENOENT') return null;
    throw error;
  }
  try {
    const buffer = Buffer.alloc(MAX_ENVELOPE_BYTES + 1);
    let size = 0;
    while (size < buffer.length) {
      const { bytesRead } = await source.file.read(buffer, size, buffer.length - size, size);
      if (bytesRead === 0) break;
      size += bytesRead;
    }
    return buffer.subarray(0, size);
  } finally {
    await source.file.close();
  }
}

async function syncDirectory(path) {
  const directory = await open(path, 'r');
  try {
    await directory.sync();
  } finally {
    await directory.close();
  }
}

async function hashApk(path, { expected, output, sync = false } = {}) {
  const { file, size } = await openRegularFile(path, MAX_APK_BYTES);
  try {
    requireValue(!expected || size === expected.apkBytes, 'APK byte length differs from the signed manifest');
    let apkBytes = 0;
    const hash = createHash('sha256');
    for await (const chunk of file.createReadStream({ autoClose: false, end: size - 1 })) {
      apkBytes += chunk.length;
      hash.update(chunk);
      if (output) await output.writeFile(chunk);
    }
    requireValue(apkBytes === size && (await file.stat()).size === size, 'APK size changed while reading');
    const sha256 = hash.digest('hex');
    requireValue(!expected || sha256 === expected.sha256, 'APK digest differs from the signed manifest');
    if (sync) await file.sync();
    return { apkBytes, sha256 };
  } finally {
    await file.close();
  }
}

function singleMatch(text, pattern, field) {
  const matches = [...text.matchAll(pattern)];
  requireValue(matches.length === 1, `Expected one ${field} in Android SDK output`);
  return matches[0].slice(1);
}

async function inspectApk(buildTools, path, expectedSigner) {
  const sdk = resolve(buildTools);
  const aapt = join(sdk, 'aapt');
  const { stdout: badging } = await exec(aapt, ['dump', 'badging', path], { timeout: 60_000 });
  const [packageName, code] = singleMatch(badging,
    /^package: name='([^'\r\n]*)' versionCode='([0-9]+)' /gu, 'package and version code');
  const [sdkVersion] = singleMatch(badging, /^sdkVersion:'([0-9]+)'\r?$/gmu, 'minimum SDK');
  const [abi] = singleMatch(badging, /^native-code: '([^'\r\n]+)'[ \t]*\r?$/gmu, 'native ABI');
  const { stdout: xml } = await exec(aapt, ['dump', 'xmltree', path, 'AndroidManifest.xml'], { timeout: 60_000 });
  // Badging reports only the low 32 bits. Android compares the full version code.
  const major = xml.match(/^[ \t]+A: [^\s(]+\(0x01010576\)=.*$/gmu) ?? [];
  requireValue(major.length === 0 || (major.length === 1 && major[0].endsWith('=(type 0x10)0x0')),
    'APK versionCodeMajor must be zero for the v1 channel');
  const [versionName] = singleMatch(xml,
    /^[ \t]+A: [^\s(]+\(0x0101021c\)="([A-Za-z0-9.-]{1,32})"(?: \(Raw: "\1"\))?\r?$/gmu, 'version name');

  // Verify across all supported SDKs, then check the minimum SDK's active signer
  // as well. Platform-dependent rotation can report a different cert there.
  for (const sdkArgs of [[], ['--max-sdk-version', sdkVersion]]) {
    const { stdout: certificates } = await exec(
      join(sdk, 'apksigner'), ['verify', '--print-certs', ...sdkArgs, path], { timeout: 60_000 },
    );
    const [signer] = singleMatch(certificates,
      /^Signer #[0-9]+ certificate SHA-256 digest: ([0-9a-f]{64})\r?$/gmu, 'APK signer');
    requireValue(signer === expectedSigner, 'APK signer differs from the installed signer');
  }
  return { packageName, versionCode: Number(code), versionName, minSdk: Number(sdkVersion), abis: [abi] };
}

export async function stageRelease({
  apkFile, buildTools, stagedDir, privateKey, installedVersion, apkSignerSha256, expiresAtMs, releaseNotes, now = Date.now,
}) {
  requireValue(privateKey.type === 'private', 'Expected an off-Mini private signing key');
  const key = p256(privateKey);
  requireValue(inRange(installedVersion, 1, MAX_VERSION), 'Invalid installed version code');
  requireValue(typeof apkSignerSha256 === 'string' && SHA256.test(apkSignerSha256), 'Invalid installed signer fingerprint');
  const stage = resolve(stagedDir);
  await mkdir(stage, { mode: 0o700 });
  try {
    const apkDir = join(stage, 'apk');
    await mkdir(apkDir);
    const incoming = join(stage, '.candidate.apk');
    const file = await open(incoming, 'wx', 0o600);
    let artifact;
    try {
      artifact = await hashApk(apkFile, { output: file });
      await file.sync();
    } finally {
      await file.close();
    }
    const apkPath = `/apk/${artifact.sha256}.apk`;
    const apk = join(stage, apkPath);
    await rename(incoming, apk);
    const metadata = await inspectApk(buildTools, apk, apkSignerSha256);
    requireValue(metadata.versionCode > installedVersion, 'Candidate APK must advance the installed version code');
    const payload = {
      schemaVersion: 1, channel: CHANNEL, ...metadata, ...artifact, apkPath, expiresAtMs, releaseNotes,
    };
    validatePayload(payload);
    requireFresh(payload, now());
    const bytes = Buffer.from(JSON.stringify(payload));
    requireValue(bytes.length <= MAX_PAYLOAD_BYTES, 'Update payload exceeds its byte limit');
    const envelope = {
      payload: bytes.toString('base64url'),
      signature: sign('sha256', bytes, key).toString('base64url'),
    };
    await writeFile(join(stage, 'manifest.json'), JSON.stringify(envelope), { flag: 'wx', mode: 0o600, flush: true });
    await syncDirectory(apkDir);
    await syncDirectory(stage);
    return payload;
  } catch (error) {
    await rm(stage, { recursive: true });
    throw error;
  }
}

function checkAdvancement(candidate, current) {
  if (!current) return true;
  requireValue(candidate.versionCode >= current.versionCode, 'Cannot apply an older release');
  if (candidate.versionCode > current.versionCode) return true;
  requireValue(PAYLOAD_FIELDS.every((field) => field === 'expiresAtMs' ||
    JSON.stringify(candidate[field]) === JSON.stringify(current[field])), 'Conflicting same-version release');
  requireValue(candidate.expiresAtMs >= current.expiresAtMs, 'Cannot shorten the same release expiry');
  return candidate.expiresAtMs !== current.expiresAtMs;
}

async function installApk(source, apkDir, manifest) {
  const dest = join(apkDir, `${manifest.sha256}.apk`);
  const scratch = join(apkDir, `.asset-${randomUUID()}.tmp`);
  const file = await open(scratch, 'wx', 0o644);
  try {
    try {
      await hashApk(source, { expected: manifest, output: file });
      await file.sync();
    } finally {
      await file.close();
    }
    try {
      // An exclusive hard link makes the complete file visible in one step.
      await link(scratch, dest);
    } catch (error) {
      if (error.code !== 'EEXIST') throw error;
      await hashApk(dest, { expected: manifest, sync: true });
    }
  } finally {
    await rm(scratch);
  }
  await syncDirectory(apkDir);
}

async function promoteManifest(root, envelope) {
  const scratch = join(root, `.manifest-${randomUUID()}.tmp`);
  const file = await open(scratch, 'wx', 0o644);
  try {
    try {
      await file.writeFile(envelope);
      await file.sync();
    } finally {
      await file.close();
    }
    await rename(scratch, join(root, 'manifest.json'));
    await syncDirectory(root);
  } finally {
    await rm(scratch, { force: true });
  }
}

export async function applyRelease({ stagedDir, releaseDir, pin, now = Date.now }) {
  const key = loadPin(pin);
  await requireDirectory(resolve(stagedDir));
  await requireDirectory(resolve(releaseDir));
  const stage = await realpath(stagedDir);
  const root = await realpath(releaseDir);
  requireValue(stage !== root, 'Use separate staging and destination directories');
  const lock = join(root, '.publish.lock');
  try {
    await mkdir(lock, { mode: 0o700 });
  } catch (error) {
    if (error.code === 'EEXIST') throw new Error(`Publisher lock exists: ${lock}`);
    throw error;
  }
  try {
    await writeFile(join(lock, 'owner.json'), JSON.stringify({ host: hostname(), pid: process.pid }), { flag: 'wx' });
    const envelope = await readManifest(stage);
    const candidate = readSignedEnvelope(envelope, key);
    requireFresh(candidate, now());
    const current = await readManifest(root, true);
    // Expiry limits what clients can install. Even an expired signed manifest sets the version floor.
    const changed = checkAdvancement(candidate, current && readSignedEnvelope(current, key));
    await requireDirectory(join(stage, 'apk'));
    const apkDir = join(root, 'apk');
    try {
      await mkdir(apkDir);
      await syncDirectory(root);
    } catch (error) {
      if (error.code !== 'EEXIST') throw error;
    }
    await requireDirectory(apkDir);
    await installApk(join(stage, candidate.apkPath), apkDir, candidate);
    requireFresh(candidate, now());
    if (changed) await promoteManifest(root, envelope);
    return changed ? 'applied' : 'unchanged';
  } finally {
    await rm(lock, { recursive: true });
  }
}

const cliOptions = {
  stage: ['apk', 'build-tools', 'staged-dir', 'private-key', 'installed-version', 'apk-signer-sha256', 'expires-at-ms', 'notes'],
  apply: ['staged-dir', 'release-dir', 'public-key'],
};

async function main([command, ...args]) {
  requireValue(Object.hasOwn(cliOptions, command), 'Usage: node publish.mjs stage|apply (see README.md)');
  const names = cliOptions[command];
  const { values } = parseArgs({ args, options: Object.fromEntries(names.map((name) => [name, { type: 'string' }])) });
  requireValue(names.every((name) => values[name]), `Required arguments: ${names.map((name) => `--${name}`).join(' ')}`);
  if (command === 'apply') {
    console.log(await applyRelease({
      stagedDir: values['staged-dir'], releaseDir: values['release-dir'], pin: await readFile(values['public-key']),
    }));
  } else {
    requireValue(/^[0-9]+$/u.test(values['installed-version']) && /^[0-9]+$/u.test(values['expires-at-ms']),
      'Use decimal integers for the installed version and expiry');
    const key = await readFile(values['private-key']);
    try {
      const payload = await stageRelease({
        apkFile: values.apk, buildTools: values['build-tools'], stagedDir: values['staged-dir'],
        privateKey: createPrivateKey(key), installedVersion: Number(values['installed-version']),
        apkSignerSha256: values['apk-signer-sha256'], expiresAtMs: Number(values['expires-at-ms']),
        releaseNotes: decoder.decode(await readFile(values.notes)),
      });
      console.log(`Staged version ${payload.versionCode} (${payload.sha256})`);
    } finally {
      key.fill(0);
    }
  }
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  try {
    await main(process.argv.slice(2));
  } catch (error) {
    console.error(error.message);
    process.exitCode = 1;
  }
}
