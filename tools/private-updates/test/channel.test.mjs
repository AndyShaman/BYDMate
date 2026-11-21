import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { createHash, generateKeyPairSync, sign } from 'node:crypto';
import { once } from 'node:events';
import { mkdir, mkdtemp, readFile, readdir, rm, stat, symlink, writeFile } from 'node:fs/promises';
import http from 'node:http';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';

import { createChannelServer } from '../server.mjs';
import { applyRelease, stageRelease, verifyEnvelope } from '../publish.mjs';

const fixture = JSON.parse(await readFile(new URL(
  '../../../app/src/test/resources/private-updates/v1-fixture.json', import.meta.url,
)));
const now = () => fixture.nowMs;
const keyPair = generateKeyPairSync('ec', { namedCurve: 'prime256v1' });
const pin = keyPair.publicKey.export({ type: 'spki', format: 'der' });
const apk = Buffer.from('test APK bytes');
const sha256 = (bytes) => createHash('sha256').update(bytes).digest('hex');
const signer = sha256('test APK signer');
const authority = 'bobs-mac-mini-openclaw.tail3549c7.ts.net:9444';

async function workspace(t) {
  const root = await mkdtemp(join(tmpdir(), 'bydmate-channel-'));
  t.after(() => rm(root, { recursive: true, force: true }));
  return root;
}

function payload(versionCode = 602, bytes = apk) {
  const digest = sha256(bytes);
  return {
    schemaVersion: 1, channel: 'bydmate-mini', packageName: 'com.bydmate.app',
    versionCode, versionName: '6.2', apkBytes: bytes.length, sha256: digest,
    apkPath: `/apk/${digest}.apk`, minSdk: 29, abis: ['arm64-v8a'],
    expiresAtMs: now() + 3600_000, releaseNotes: 'Zażółć\n🚗\tBYDMate',
  };
}

function envelope(bytes) {
  return JSON.stringify({
    payload: bytes.toString('base64url'),
    signature: sign('sha256', bytes, keyPair.privateKey).toString('base64url'),
  });
}

async function staged(root, name, fields = payload(), bytes = apk) {
  const dir = join(root, name);
  await mkdir(join(dir, 'apk'), { recursive: true });
  await writeFile(join(dir, fields.apkPath), bytes);
  await writeFile(join(dir, 'manifest.json'), envelope(Buffer.from(JSON.stringify(fields))));
  return dir;
}

async function listen(t, root) {
  const server = await createChannelServer(root);
  server.listen(0, '127.0.0.1');
  await once(server, 'listening');
  t.after(() => new Promise((resolve) => server.close(resolve)));
  return server.address().port;
}

function request(port, path, method = 'GET', host = authority) {
  return new Promise((resolve, reject) => {
    const req = http.request({
      hostname: '127.0.0.1', port, path, method,
      headers: (Array.isArray(host) ? host : [host]).flatMap((value) => ['Host', value]),
    }, (res) => {
      const chunks = [];
      res.on('data', (chunk) => chunks.push(chunk));
      res.on('error', reject);
      res.on('end', () => resolve({ status: res.statusCode, headers: res.headers, body: Buffer.concat(chunks) }));
    });
    req.on('error', reject);
    req.end();
  });
}

test('serves only manifest and digest APK via GET and HEAD on the expected Host', async (t) => {
  const root = await workspace(t);
  const release = await staged(root, 'release');
  const port = await listen(t, release);
  for (const path of ['/manifest.json', payload().apkPath]) {
    const expected = await readFile(join(release, path));
    const get = await request(port, path);
    assert.equal(get.status, 200);
    assert.deepEqual(get.body, expected);
    assert.equal(get.headers['cache-control'], path === '/manifest.json'
      ? 'no-store' : 'private, max-age=31536000, immutable');
    const head = await request(port, path, 'HEAD', `127.0.0.1:${port}`);
    assert.equal(head.status, 200);
    assert.equal(head.body.length, 0);
    assert.equal(Number(head.headers['content-length']), expected.length);
  }
  for (const path of ['/', '/apk/', '/diagnostics', '/registry', '/manifest.json?x=1',
    '/apk/../manifest.json', '/apk/%2e%2e/manifest.json', '//manifest.json',
    'http://127.0.0.1/manifest.json', '/apk/not-a-digest.apk']) {
    assert.equal((await request(port, path)).status, 404, path);
  }
  assert.equal((await request(port, '/manifest.json', 'POST')).status, 405);
  assert.equal((await request(port, '/manifest.json', 'GET', 'unexpected.example')).status, 421);
  assert.equal((await request(port, '/manifest.json', 'GET', [authority, authority])).status, 421);
});

test('refuses symlinked manifest, APK, APK directory and release root', async (t) => {
  const root = await workspace(t);
  const release = await staged(root, 'release');
  const elsewhere = await staged(root, 'elsewhere');
  const port = await listen(t, release);
  for (const path of ['/manifest.json', payload().apkPath]) {
    await rm(join(release, path));
    await symlink(join(elsewhere, path), join(release, path));
    assert.equal((await request(port, path)).status, 404);
  }
  await rm(join(release, 'apk'), { recursive: true });
  await symlink(join(elsewhere, 'apk'), join(release, 'apk'));
  assert.equal((await request(port, payload().apkPath)).status, 404);
  await symlink(release, join(root, 'alias'));
  await assert.rejects(createChannelServer(join(root, 'alias')), /directory/);
});

test('verifies the shared Android fixture and rejects malformed signed wire data', () => {
  const androidPin = Buffer.from(fixture.publicKeySpki, 'base64url');
  assert.equal(verifyEnvelope(Buffer.from(JSON.stringify(fixture.envelope)), androidPin, now()).versionCode, 602);
  const text = JSON.stringify(payload());
  const invalid = [
    text.replace('"versionCode":602', '"versionCode":602,"version\\u0043ode":602'),
    text.replace('"versionCode":602', '"versionCode":6.02e2'),
    text.replace('"versionCode":602', '"versionCode":602.0'),
    text.replace('"versionCode":602', '"versionCode":"602"'),
    text.replace('"channel":"bydmate-mini"', '"channel":"other"'),
    text.replace('"channel":"bydmate-mini"', '"unknown":"bydmate-mini"'),
    text.replace('"arm64-v8a"', '"arm64-v8a","x86"'),
    text.replace('BYDMate', '\\u0085'),
    text.replace('BYDMate', '\\ud800'),
    JSON.stringify({ ...payload(), apkPath: 'https://example.com/a.apk' }),
    JSON.stringify({ ...payload(), expiresAtMs: now() }),
    JSON.stringify({ ...payload(), expiresAtMs: now() + 14 * 24 * 3600_000 + 1 }),
    JSON.stringify({ ...payload(), releaseNotes: '🚗'.repeat(1025) }),
  ];
  for (const body of [...invalid.map((value) => Buffer.from(value)), Buffer.from([0xc3, 0x28])]) {
    assert.throws(() => verifyEnvelope(Buffer.from(envelope(body)), pin, now()), body.toString());
  }
  const valid = envelope(Buffer.from(text));
  assert.throws(() => verifyEnvelope(Buffer.from(valid), androidPin, now()), /signature/i);
  const tampered = { ...JSON.parse(valid), payload: Buffer.from(text.replace('6.2', '6.3')).toString('base64url') };
  assert.throws(() => verifyEnvelope(Buffer.from(JSON.stringify(tampered)), pin, now()), /signature/i);
  assert.throws(() => verifyEnvelope(Buffer.from(valid.replace('","signature', '=","signature')), pin, now()));
  const signed = JSON.parse(valid);
  signed.signature = Buffer.concat([Buffer.from(signed.signature, 'base64url'), Buffer.from([0])]).toString('base64url');
  assert.throws(() => verifyEnvelope(Buffer.from(JSON.stringify(signed)), pin, now()));
  assert.throws(() => verifyEnvelope(Buffer.alloc(16 * 1024 + 1), pin, now()));
});

test('applies only verified releases and retries without replacing the same file', async (t) => {
  const root = await workspace(t);
  const release = join(root, 'release');
  await mkdir(release);
  const current = await staged(root, 'current');
  const asset = join(release, payload().apkPath);
  await applyRelease({ stagedDir: current, releaseDir: release, pin, now });
  const manifest = await readFile(join(release, 'manifest.json'));
  const inode = (await stat(asset)).ino;
  assert.equal(await applyRelease({ stagedDir: current, releaseDir: release, pin, now }), 'unchanged');
  assert.equal((await stat(asset)).ino, inode);

  const old = await staged(root, 'old', payload(601));
  const bad = await staged(root, 'bad', payload(603), Buffer.from('bad'));
  const other = Buffer.from('different bytes');
  const sameVersion = await staged(root, 'same-version', payload(602, other), other);
  for (const candidate of [old, bad, sameVersion]) {
    await assert.rejects(applyRelease({ stagedDir: candidate, releaseDir: release, pin, now }));
    assert.deepEqual(await readFile(join(release, 'manifest.json')), manifest);
  }

  const refresh = await staged(root, 'refresh', { ...payload(), expiresAtMs: now() + 7200_000 });
  await applyRelease({ stagedDir: refresh, releaseDir: release, pin, now: () => now() + 5400_000 });
  assert.equal((await stat(asset)).ino, inode);
  assert.deepEqual(await readdir(release), ['apk', 'manifest.json']);
  assert.deepEqual(await readdir(join(release, 'apk')), [`${sha256(apk)}.apk`]);
});

test('preserves conflicting digest-path bytes and previous manifest', async (t) => {
  const root = await workspace(t);
  const release = join(root, 'release');
  await mkdir(release);
  await applyRelease({ stagedDir: await staged(root, 'old'), releaseDir: release, pin, now });
  const prior = await readFile(join(release, 'manifest.json'));
  const bytes = Buffer.from('successor APK');
  const next = payload(603, bytes);
  const candidate = await staged(root, 'next', next, bytes);
  const poison = Buffer.alloc(bytes.length, 0x78);
  await writeFile(join(release, next.apkPath), poison);
  await assert.rejects(applyRelease({ stagedDir: candidate, releaseDir: release, pin, now }), /digest/i);
  assert.deepEqual(await readFile(join(release, next.apkPath)), poison);
  assert.deepEqual(await readFile(join(release, 'manifest.json')), prior);
});

test('two publishers on one destination cannot race or move the channel backward', { timeout: 5000 }, async (t) => {
  const root = await workspace(t);
  const release = join(root, 'release');
  await mkdir(release);
  const prior = await staged(root, 'prior', payload(601));
  await applyRelease({ stagedDir: prior, releaseDir: release, pin, now });
  const lower = await staged(root, 'lower');
  const newBytes = Buffer.from('higher release');
  const higher = await staged(root, 'higher', payload(603, newBytes), newBytes);
  const publisher = new URL('../publish.mjs', import.meta.url).href;
  const worker = spawn(process.execPath, ['--input-type=module', '-e', `
    import { readSync, writeSync } from 'node:fs';
    import { applyRelease } from ${JSON.stringify(publisher)};
    let firstCheck = true;
    await applyRelease({
      stagedDir: process.argv[1], releaseDir: process.argv[2],
      pin: Buffer.from(process.argv[3], 'base64url'),
      now: () => {
        if (firstCheck) {
          firstCheck = false;
          writeSync(1, 'locked');
          readSync(0, Buffer.alloc(1));
        }
        return Number(process.argv[4]);
      },
    });
  `, higher, release, pin.toString('base64url'), String(now())], { stdio: ['pipe', 'pipe', 'inherit'] });
  t.after(() => worker.kill());
  const exit = once(worker, 'close');
  const event = await Promise.race([once(worker.stdout, 'data'), exit]);
  assert.equal(String(event[0]), 'locked');
  const lowApply = () => applyRelease({ stagedDir: lower, releaseDir: release, pin, now });
  await assert.rejects(lowApply(), /lock/i);
  worker.stdin.end('x');
  assert.deepEqual(await exit, [0, null]);
  await assert.rejects(lowApply(), /older/i);
  const manifest = verifyEnvelope(await readFile(join(release, 'manifest.json')), pin, now());
  assert.equal(manifest.versionCode, 603);
  assert.deepEqual(await readFile(join(release, manifest.apkPath)), newBytes);
  assert.deepEqual(await readFile(join(release, payload(601).apkPath)), apk);
});

test('stages a Node envelope after independent SDK inspection and exports an Android fixture', async (t) => {
  const root = await workspace(t);
  const buildTools = join(root, 'build-tools');
  await mkdir(buildTools);
  await writeFile(join(buildTools, 'aapt'), `#!/bin/sh
set -eu
[ "$1" = dump ]
if [ "$2" = xmltree ]; then
  [ "$4" = AndroidManifest.xml ]
  echo '  E: manifest (line=1)'
  if [ -f "$(dirname "$0")/version-name" ]; then
    echo '    A: android:versionName(0x0101021c)="6.2 invalid" (Raw: "6.2 invalid")'
  else
    echo '    A: android:versionName(0x0101021c)="6.2" (Raw: "6.2")'
  fi
  if [ -f "$(dirname "$0")/major" ]; then
    echo '    A: android:versionCodeMajor(0x01010576)=(type 0x10)0x1'
  fi
  exit 0
fi
[ "$2" = badging ]
cat <<'BADGING'
package: name='com.bydmate.app' versionCode='602' versionName='6.2'
sdkVersion:'29'
native-code: 'arm64-v8a'
BADGING
`, { mode: 0o700 });
  await writeFile(join(buildTools, 'apksigner'), `#!/bin/sh
set -eu
[ "$1" = verify ] && [ "$2" = --print-certs ]
shift 2
if [ "$1" = --max-sdk-version ]; then
  [ "$2" = 29 ]
  shift 2
  if [ -f "$(dirname "$0")/rotate" ]; then
    echo 'Signer #1 certificate SHA-256 digest: ${'0'.repeat(64)}'
    exit 0
  fi
fi
[ -f "$1" ]
echo 'Signer #1 certificate SHA-256 digest: ${signer}'
`, { mode: 0o700 });
  const apkFile = join(root, 'candidate.apk');
  await writeFile(apkFile, apk);
  const options = {
    apkFile, buildTools, stagedDir: join(root, 'stage'), privateKey: keyPair.privateKey,
    installedVersion: 601, apkSignerSha256: signer, expiresAtMs: payload().expiresAtMs,
    releaseNotes: payload().releaseNotes, now,
  };
  await assert.rejects(stageRelease({ ...options, installedVersion: 602 }), /advance/i);
  await assert.rejects(stageRelease({ ...options, apkSignerSha256: '0'.repeat(64) }), /signer/i);
  await writeFile(join(buildTools, 'major'), '');
  await assert.rejects(stageRelease(options), /versionCodeMajor/i);
  await rm(join(buildTools, 'major'));
  await writeFile(join(buildTools, 'version-name'), '');
  await assert.rejects(stageRelease(options), /version name/i);
  await rm(join(buildTools, 'version-name'));
  await writeFile(join(buildTools, 'rotate'), '');
  await assert.rejects(stageRelease(options), /signer/i);
  await rm(join(buildTools, 'rotate'));
  assert.deepEqual(await stageRelease(options), payload());
  assert.deepEqual(await readdir(options.stagedDir), ['apk', 'manifest.json']);
  const signed = await readFile(join(options.stagedDir, 'manifest.json'));
  assert.deepEqual(verifyEnvelope(signed, pin, now()), payload());
  if (process.env.BYDMATE_WRITE_NODE_FIXTURE) {
    await writeFile(process.env.BYDMATE_WRITE_NODE_FIXTURE, JSON.stringify({
      publicKeySpki: pin.toString('base64url'), nowMs: now(), envelope: JSON.parse(signed),
    }), { flag: 'wx' });
  }
});
