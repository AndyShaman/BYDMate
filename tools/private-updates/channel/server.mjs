import { constants } from 'node:fs';
import { lstat, open, realpath } from 'node:fs/promises';
import { createServer } from 'node:http';
import { join, resolve } from 'node:path';
import { pipeline } from 'node:stream/promises';
import { pathToFileURL } from 'node:url';

const LOOPBACK = '127.0.0.1';
const PORT = 8788;
const INGRESS_HOST = 'bobs-mac-mini-openclaw.tail3549c7.ts.net:9444';

export const MAX_ENVELOPE_BYTES = 16 * 1024;
export const MAX_APK_BYTES = 512 * 1024 * 1024;
export const SHA256 = /^[0-9a-f]{64}$/u;
const APK_ROUTE = /^\/apk\/[0-9a-f]{64}\.apk$/u;

export async function requireDirectory(path) {
  if (!(await lstat(path)).isDirectory()) throw new Error(`Expected a real directory: ${path}`);
}

export async function openRegularFile(path, maxBytes) {
  const file = await open(path, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK);
  try {
    const stat = await file.stat();
    if (!stat.isFile() || stat.size < 1 || stat.size > maxBytes) {
      throw new Error(`Expected a bounded regular file: ${path}`);
    }
    return { file, size: stat.size };
  } catch (error) {
    await file.close();
    throw error;
  }
}

export async function createChannelServer(releaseDir) {
  await requireDirectory(resolve(releaseDir));
  const root = await realpath(releaseDir);
  return createServer({ requestTimeout: 15_000, headersTimeout: 10_000 }, async (req, res) => {
    const hosts = req.headersDistinct.host;
    const loopbackHost = `${LOOPBACK}:${req.socket.localPort}`;
    if (hosts?.length !== 1 || ![INGRESS_HOST, loopbackHost].includes(hosts[0])) {
      res.writeHead(421).end();
      return;
    }
    if (req.method !== 'GET' && req.method !== 'HEAD') {
      res.writeHead(405, { allow: 'GET, HEAD' }).end();
      return;
    }

    const manifest = req.url === '/manifest.json';
    if (!manifest && !APK_ROUTE.test(req.url)) {
      res.writeHead(404).end();
      return;
    }

    let file;
    try {
      await requireDirectory(root);
      if (!manifest) await requireDirectory(join(root, 'apk'));
      const asset = await openRegularFile(join(root, req.url), manifest ? MAX_ENVELOPE_BYTES : MAX_APK_BYTES);
      file = asset.file;
      res.writeHead(200, {
        'content-length': asset.size,
        'content-type': manifest ? 'application/json' : 'application/vnd.android.package-archive',
        'cache-control': manifest ? 'no-store' : 'private, max-age=31536000, immutable',
        'x-content-type-options': 'nosniff',
      });
      if (req.method === 'HEAD') res.end();
      else await pipeline(file.createReadStream({ end: asset.size - 1, autoClose: false }), res);
    } catch {
      if (!res.headersSent) res.writeHead(404).end();
      else res.destroy();
    } finally {
      await file?.close();
    }
  });
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  if (process.argv.length !== 3) throw new Error('Usage: node server.mjs RELEASE_DIR');
  const server = await createChannelServer(process.argv[2]);
  server.listen(PORT, LOOPBACK, () => console.log(`Private update channel listening on ${LOOPBACK}:${PORT}`));
}
