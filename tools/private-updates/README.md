# Private update channel (archived from the old Mac mini, 2026-12-04)

Plain-text copy of `~/Library/Application Support/BYDMateUpdates/channel/` from the old
Mac mini. It serves the signed `manifest.json` and APK files on `127.0.0.1:8788`
(`server.mjs`, run under `sandbox-exec` with `server.sb`). `publish.mjs` signs and
publishes a release.

- `source-ref.txt`: commit `c179c4df…` the files were built from. It is not on GitHub.
- `production-public.der.hex`: the update-signing public key (DER, hex). The binary
  `production-public.der` was not copied; rebuild it with `xxd -r -p`.
- Not archived: `releases/` (APK and manifest, copied as data in a later step) and `logs/`.
- Hard-coded ingress host in `server.mjs`: `bobs-mac-mini-openclaw.tail3549c7.ts.net:9444`.

Review the files before use. The old host was compromised from 2026-02 to 2026-11.
