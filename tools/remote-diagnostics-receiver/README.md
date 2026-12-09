# BYDMate private diagnostics receiver

This Node 22+ receiver validates protocol v1 before writing a batch. It has no npm dependencies. This revision provides local code and tests only; it does not configure Tailscale, launch a persistent receiver, or change the Mini.

## Local commands

From the repository root:

```sh
node --test tools/remote-diagnostics-receiver/test/receiver.test.mjs
```

The test module publishes the original v1 compatibility vectors. Export them without running tests.

```sh
node tools/remote-diagnostics-receiver/test/receiver.test.mjs --fixtures
```

The expanded vectors are shared by the receiver and Android parser suites. The Android test runs this export from the checkout and needs Node on `PATH`.

```sh
node tools/remote-diagnostics-receiver/test/receiver.test.mjs --expanded-fixtures
```

For a later Mini installation, run provisioning once per app install. Supply an absolute token-registry path in a private directory, outside the batch data directory:

```sh
node tools/remote-diagnostics-receiver/src/provision-install.mjs /private/receiver/tokens.json
```

The command generates one random 256-bit bearer token, adds only its SHA-256 hash to the registry, and prints the path of a temporary `import.json`. The temporary directory has mode `0700`; the import and registry have mode `0600`. Transfer the import privately and delete the temporary directory after importing it. The import contains the only plaintext token saved by provisioning. It has no automatic expiration. Do not commit it or include it in logs. Revocation means removing its hash from the registry with an atomic file replacement; each request reloads the registry. Provisioning refuses concurrent registry updates using a temporary lock directory. After a killed provisioning process, inspect and remove its stale `<registry>.lock` before retrying.

For a later launch (not performed by this step):

```sh
node tools/remote-diagnostics-receiver/src/server.mjs /private/receiver/batches /private/receiver/tokens.json 8787
```

The listener binds only `127.0.0.1`. The library also permits explicit `::1`, and rejects wildcard or implicit addresses. Run exactly one receiver process per data directory. The directory is dedicated to batch records and temporary writes. Do not place the registry, unrelated files, or symlinks there. The owner of this private directory is trusted.

The trusted Tailscale Serve route is the ingress boundary. Configure that route separately for the exact external endpoint `https://bobs-mac-mini-openclaw.tail3549c7.ts.net:9443`. Requests reaching loopback must preserve the exact Host value `bobs-mac-mini-openclaw.tail3549c7.ts.net:9443`. There is no localhost Host exception: local clients and tests must set this value explicitly. A different configured host is rejected at receiver construction. `Forwarded` and `X-Forwarded-*` never affect host validation, authentication, or routing. This code does not verify or configure the Serve route; keep the listener loopback-only.

## HTTP contract

`POST /v1/diagnostic-batches` requires exactly one each of:

- `Host: bobs-mac-mini-openclaw.tail3549c7.ts.net:9443`
- `Authorization: Bearer <43-character base64url token>`
- `Content-Type: application/json` (no content encoding)
- `X-BYDMate-Batch: <batchId>`
- `X-BYDMate-Digest: sha256=<64 lowercase hexadecimal SHA-256 digits>`

The digest covers the exact body bytes, including whitespace. The body must be valid UTF-8 JSON and at most 65,536 bytes (64 KiB). `batchId` must equal `X-BYDMate-Batch`. All validation completes before a body is persisted.

The HTTP handler passes the parsed object to the receiver schema validator. The app parser rejects duplicate JSON member names before parsing. The receiver needs a raw-body check to enforce the same rule.

Success is exactly `200 {"batchId":"<batchId>","digest":"sha256=<hash>"}`. A repeat of the same bytes for the same token hash and batch ID returns the same acknowledgement. Reuse of that ID with a different digest returns `409`. Different tokens have separate ID namespaces. After retention evicts a record, that ID no longer has a stored duplicate check.

Errors have an empty JSON object body: `400` invalid schema/headers/digest, `401` missing/invalid/revoked bearer, `404` wrong method/path, `413` too large, `421` wrong Host, or `503` storage/registry/capacity failure. HTTP parser errors and connection timeouts may close the connection or use Node's HTTP parser response. Clients must retry uncertain writes using identical bytes and ID.

## Shared wire contract — protocol version 1

Reject additional keys at **every** object level. Reject missing required fields, null optional fields, invalid typed data, arbitrary text, messages, URLs, token-like values, coordinates, invalid enums, and out-of-range values. The only strings accepted are the exact constrained fields below. Integer timestamps and counters are in `0..9007199254740991`. UUIDs use lowercase canonical `8-4-4-4-12` hexadecimal syntax. Hashes use exactly 64 lowercase hexadecimal characters.

The batch has exactly these required keys:

- `schemaVersion`: integer `1`.
- `batchId`: UUID; equals `X-BYDMate-Batch`.
- `createdAtMs`: integer timestamp.
- `app`: exact fields below.
- `environment`: exact fields below.
- `logcat`: exact fields below.
- `events`: array of typed event objects below.
- `counters`: exact fields below.

`app` has exactly:

- `version`: 1–32 ASCII characters, digits, dots, and hyphens only.
- `versionCode`: positive integer, at most `9007199254740991`.
- `buildType`: `debug` or `release`.
- `installIdHash`: SHA-256 hex.

`environment` has exactly:

- `apiLevel`: integer `29..100`.
- `manufacturer`: `byd`, `google`, or `other`.
- `model`: `head_unit`, `emulator`, or `other`.
- `capabilities`: exactly the boolean keys `microphone`, `overlay`, `notificationListener`.

Manufacturer and model are mapped categories, never raw Android Build strings.

`logcat` has exactly:

- `entries`: ordered array of typed event objects below.
- `droppedUnrecognisedLines`: bounded integer counter.
- `truncatedLogEvents`: bounded integer counter.

`events` contains the same typed event objects. The app uses typed producers and explicit mappings for recognized journal entries. It drops unknown journal entries. The receiver validates each parsed event against its schema.

`counters` has exactly the bounded integer keys `captureDropped`, `queueDropped`, and `storageFailures`.

Every event has required `type` and `atMs` (bounded integer timestamp). Its remaining exact fields depend on its type. Optional fields may be absent, never null:

| Type | Required fields in addition to type/atMs | Optional fields |
| --- | --- | --- |
| `voice.lifecycle` | `state`, `durationMs` | `reason`, `requestId` |
| `voice.failure` | `stage`, `reason`, `exceptionClass` | `durationMs`, `requestId` |
| `connection.request` | `backend`, `operation`, `durationMs`, `outcome` | `httpStatus` |
| `connection.failure` | `backend`, `phase`, `reason`, `exceptionClass`, `retryable` | `httpStatus` |
| `voice.command` | `occurrenceId`, `requestId`, `route`, `outcome`, `durationMs`, plus any field required by the route | |
| `app.action` | `occurrenceId`, `action`, `target`, `outcome` | |
| `app.lifecycle` | `stage`, `outcome`, `category` | |
| `hybrid.summary` | `stage`, `outcome`, `category`, plus `count` for sampling and reconciliation | |
| `tailscale.request` | `origin`, `outcome`, plus `skipReason` when `outcome` is `skipped` | |
| `vpn.state` | `state`, `change`, `previousStateMs` | |

- Voice `durationMs`: integer `0..300000`.
- Connection request `durationMs`: integer `0..120000`.
- `httpStatus`: integer `100..599`.
- `retryable`: boolean.
- Voice `state`/`stage`: `preparing`, `listening`, `processing`, `running_command`, `waiting_assistant`, `speaking`, `done`, `refused`, `failed`, `stopped`.
- `reason`: `none`, `cancelled`, `timeout`, `not_ready`, `permission`, `unavailable`, `transport`, `http`, `protocol`, `storage`, `rejected`, `unknown`.
- `backend`: `local_asr`, `local_tts`, `openrouter`, `openclaw`.
- `operation`: `load`, `recognize`, `synthesize`, `chat`, `prewarm`.
- Connection request `outcome` is `success`, `failure`, or `cancelled`.
- `phase`: `connect`, `request`, `response`, `decode`.
- `exceptionClass`: `none`, `IOException`, `SocketTimeoutException`, `SSLException`, `IllegalStateException`, `CancellationException`, `Other`. The app must map every unrecognized exception class to `Other`; never send an exception message. The receiver rejects unrecognized class strings.

### Tailscale and VPN events

Both types are sent under basic and expanded consent. They carry no endpoint, network name, address, or identity.

- `tailscale.request` records one decision about asking Tailscale to connect.
  - `origin`: `start`, `wake`, `network`, `timer`, `status`. It names the service event or retry that wanted the request.
  - `outcome`: `sent`, `receiver_missing`, `send_failed`, `error`, `skipped`. `sent` means the broadcast went out. It does not confirm that Tailscale connected.
  - `skipReason`: `disabled`, `invalid_endpoint`, `unpaired`, `awaiting_approval`, `revoked`, `identity_changed`. It is required for `skipped` and forbidden otherwise. A skipped record means the app wanted to ask Tailscale but OpenClaw did not admit the attempt, so it did not ask.
- `vpn.state` records what Android reports about VPN networks.
  - `state`: `up` or `down`.
  - `change`: `initial` once per service start, then `changed` on each transition.
  - `previousStateMs`: integer `0..9007199254740991`, the time spent in the previous state. It is `0` for `initial`.
  - `up` means Android reports a VPN network, which is Tailscale's on the head unit. It does not prove that the tailnet login or MagicDNS works. BYDMate sees the network only if Tailscale routes BYDMate through it.

Deploy the expanded receiver before delivering an APK that can send these events. The prior receiver rejects expanded batches. Original v1 batches remain valid. A voice `requestId` links the terminal command to any correlated legacy voice events. `occurrenceId` identifies one occurrence and differs between repeated actions with equal payloads. An app action's `started` and terminal records may share an occurrence ID.

### Voice command routes

| Route | Outcomes | Additional required field |
| --- | --- | --- |
| `local` | `success`, `failure`, `cancelled` | `action` |
| `assistant` | `success`, `failure`, `cancelled`, `handed_off` | |
| `refused` | `refused` | `refusalReason` |
| `unrecognized` | `no_match`, `cancelled`, `failure` | |

Use `handed_off` when the request ends at transfer. Use the assistant result when the controller owns that result. For a request that ends before routing, use `unrecognized` with `cancelled` or `failure`.

- Local `action` values are `heating`, `climate`, `vehicle_control`, `vehicle_query`, `volume`, `media`, `navigation`, `call`, `automation`, `alias`, `compound`, and `other`. Map a resolved action to its category. Map unknown IDs to `other` before serialization.
- `refusalReason` values are `command_negated`, `command_quoted`, `command_ambiguous`, `command_partial`, `command_unsupported`, `command_nav_incomplete`, `command_call_incomplete`, `speed_unknown`, `park_required`, `ac_temp_unknown`, `value_unknown`, `alias_blocked`, `confirm_declined`, `confirm_timed_out`, `confirm_unavailable`, `contacts_permission`, `contacts_unreadable`, `contact_not_found`, `ai_disabled`, `echo`, `rule_not_found`, and `other`.
- Both UUIDs are required. Measure duration from the request start to its terminal outcome in milliseconds. Cap it at 300,000.

### App actions

Outcomes are `started`, `success`, `failure`, `cancelled`, `skipped`, and `refused`. Use `started` for a durable intent when a callback cannot await outcome recording. A `started` record on its own means the terminal result is unknown.

| Action | Targets |
| --- | --- |
| `navigate` | `welcome`, `dashboard`, `stats`, `trips`, `charges`, `automation`, `settings`, `trip_temperature`, `tech_panel`, `tariff_periods`, `agent_chat`, `voice_journal`, `voice_user_phrases`, `other` |
| `settings_change` | `appearance`, `units`, `currency`, `range`, `tariff`, `vehicle`, `voice`, `assistant`, `integrations`, `notifications`, `map`, `tracking`, `updates`, `backup`, `other` |
| `dispatch` | `param`, `notification`, `notification_silent`, `notification_sound`, `app_launch`, `app_close`, `call`, `navigate`, `url`, `yandex_music`, `youtube`, `go_home`, `delay`, `media_volume`, `media_key`, `sentry`, `hotspot`, `screen`, `cluster_projection`, `toggle`, `speak`, `agent_query`, `split_screen`, `split_screen_close`, `split_screen_toggle`, `telegram_report`, `other` |
| `tracking_start`, `tracking_stop` | `tracking_service` |
| `trip_reset_manual`, `trip_reset_automatic` | `trip_1`, `trip_2` |
| `backup`, `restore` | `configuration` |

Dispatch uses the action kind and maps unknown kinds to `other`. Navigation uses the fixed route category. Settings use the group of the changed setting. These events carry no payloads or values.

### App lifecycle

| Stage | Outcomes | Categories |
| --- | --- | --- |
| `process_start` | `success`, `failure`, `cancelled` | `application` |
| `service_start`, `service_stop` | `success`, `failure`, `cancelled` | `tracking_service` |
| `dependency` | `failure`, `unavailable` | `vehicle_api`, `helper`, `database`, `settings`, `usage_tracking`, `permissions`, `backup` |

Use `dependency` when a prerequisite fails or is unavailable. Keep upload status in the existing counters and local status to avoid triggering uploads from their own results.

### Hybrid summaries

| Stage | Outcome | Categories |
| --- | --- | --- |
| `sampling` | `available` | `fresh_rpm`, `fresh_fuel`, `fresh_soc`, `fresh_hev` |
| `sampling` | `gap` | `sampling_gap` |
| `sampling` | `rejected` | `pre_run`, `stale`, `non_increasing`, `gap`, `wall_discontinuity`, `expired`, `time_rollback`, `missing`, `out_of_bounds`, `counter_rollback`, `counter_jump`, `charging`, `ignition_boundary`, `engine_evidence`, `window_limit` |
| `reconciliation` | `rejected` | `ambiguous_partition`, `ambiguous_authoritative_overlap`, `ambiguous_native_overlap`, `missing_or_partial_metric`, `conflicting_live_frames`, `unproven_live_frame` |
| `reconciliation` | `success` | `live_frame_admitted` |
| `reconciliation` | `failure` | `read_failed` |
| `tracking` | `success`, `failure`, `cancelled`, `skipped` | `run_start`, `run_stop`, `disconnect`, `drive_open`, `drive_resume`, `drive_close`, `source_changed`, `drive_abandon`, `passive_close`, `flush`, `cold_start_reconcile` |
| `reset` | `success`, `failure`, `cancelled`, `skipped` | `cut_pinned`, `cut_unavailable`, `whole_session`, `reset_failed` |

`count` is required for `sampling` and `reconciliation`. Each event reports one category's delta for a non-overlapping reporting interval. `atMs` marks the interval end. Counts are integers from 0 to 65,535 per event. Split larger deltas into multiple records for the same interval. Counted records must survive batching even when equal to each other.

| Counts | What one count represents | Reset and interval rule |
| --- | --- | --- |
| `fresh_rpm`, `fresh_fuel`, `fresh_soc`, `fresh_hev` | One accepted sample with the corresponding field present | Subtract the prior reported `fresh*Count` from the collector total. Rebase on a new collector or capture session. |
| `sampling_gap` | One gap increment from `samplingGapCount` | Use the same collector baseline rule. The same gap can also appear under rejection category `gap`. |
| Sampling rejection | One increment of the corresponding `rejectionCounts` entry, including accumulator rejections | Track a separate baseline per key. Rebase with the collector or capture session. One sample can contribute to multiple categories. |
| Reconciliation rejection and admission | One newly observed issue or admitted frame per category | Count each distinct observation once within the tracking run. Keep deduplication when an interval rolls over. Clear it on run or capture reset. |
| `read_failed` | One failed repository read attempt | Report the delta since the prior interval. Rebase on capture reset. |

At capture start, seed baselines from the current totals to exclude earlier activity. For a collector created during capture, start at zero. Advance baselines once a delta is accepted for capture. Sum intervals per category. A sampling gap and the matching rejection are two views of the same observation. Availability counts give field presence only. Tracking and reset records describe individual outcomes without a `count` field.

### Producer inventory for instrumentation

| Producer | Source decisions and wire mapping |
| --- | --- |
| `VoiceController` | The continuous session starts, fails and stops. The accepted request selects a built-in command, alias, automation, vehicle answer, refusal, no-match, or assistant path. Record the terminal route and correlate request-owned lifecycle and failure records. Use fixed refusals for grammar verdicts and guards such as speed, park, confirmation, or contacts. Use the action category for recognized requests. Keep cancellation tied to the owning request. |
| `SettingsViewModel` | Save methods span appearance, units, range, tariffs, integrations, voice and assistant settings, among other groups. Record the group after the save outcome. Map backup and restore results at their shared operations. Dependency examples include the vehicle API, database, settings and helper. The local diagnostic report includes raw information and stays local. Remote diagnostics controls feed the existing status. |
| `ActionDispatcher` | `dispatch` covers the listed kinds and returns a success flag or throws cancellation. Its reasons, parameters and action payloads may contain private text. Record the kind and outcome. |
| `TripCounterResets` | `reset`, `resetWholeSession` and `applyAfterCharge` share the reset lock and persistence. Use manual or automatic plus the eligible counter ID. Report hybrid cut availability or whole-session reset as a hybrid outcome. Ignore charge and checkpoint IDs. |
| `UsageObservationCollector` | `accept` and `clock` update fresh-field totals, sampling gaps and rejection totals. Use deltas of these counters, including all `WindowRejection` reasons. A reading's values and identifiers stay in the collector. |
| `HybridUsageRepository` | `read` resolves duplicate live candidates and frame lineage, with `conflicting_live_frames` and `unproven_live_frame` as explicit issues. Reconciliation also reports partition, overlap and metric reasons. `withResetCut` can pin a baseline or return an absent cut. Report fixed outcomes at these decision points. |
| Supporting boundaries | `AppNavigation` supplies fixed screen IDs. The application and tracking service supply process and service transitions. `UsageTrackingServiceBinding` and `UsageTrackingCoordinator` own usage start, stop, disconnect, drive boundaries, flush, and related dependency failures. |

The app records explicit tab, screen, and in-app Back callbacks in `AppNavigation`. Android system Back, initial navigation, and back-stack restoration have no action occurrence. Settings coverage follows the save methods in `SettingsViewModel`. The direct widget, HUD, and cluster preference callbacks in `SettingsScreen` sit outside that boundary. Local diagnostic tools, draft edits, and remote diagnostics controls are outside settings-action capture.

The tracking start occurrence covers a WorkManager start request. Direct fallback, Activity, welcome, and accessibility starts use the service lifecycle record when Android creates the service. The stop occurrence covers the restore shutdown request. The lifecycle record covers Android's stop callback independently of the request. Backup and restore outcomes cover the local archive operation. A successful restore is recorded before the restart callback.

Hybrid sampling uses the existing run totals in `AdaptiveUsageRepository`. It reports intervals of about one minute and closes the final interval on normal run stop. Samples filtered before the observation collector do not increment its counters. Reconciliation groups decisions for about one minute and counts each frame lineage revision, conflicting frame group, or affected record or pair once per category within the run and capture session. Local identities used to deduplicate those decisions stay in memory.

### Import

The import document has exactly these required fields:

```json
{
  "schemaVersion": 1,
  "endpoint": "https://bobs-mac-mini-openclaw.tail3549c7.ts.net:9443",
  "bearerToken": "<43-character base64url token>"
}
```

The placeholder is explanatory; provisioning supplies the real token. Reject any missing, unknown, or invalid field. The endpoint must match literally, with no trailing slash, alternate port, path, query, or other host.

## Persistence and retention

Each `(token hash, batch ID)` maps to a private `0600` `.batch.json` record. Its lookup metadata (hash, ID, digest, receiver timestamp) and base64-encoded exact body bytes are written together to a temporary file, synced, atomically renamed, and followed by directory sync before acknowledgement. Per-process writes are serialized. If a write fails, the receiver returns `503`; a committed rename can still be recovered by retry. Startup and maintenance discard interrupted `.tmp` files. Tests inject failure just before rename; they do not simulate a physical power loss.

Retention uses receiver acceptance time, not the caller's timestamp. The receiver evicts the oldest records to stay within 100 MiB of record bytes, including the base64 and index overhead, and removes records at age 14 days. Retention runs at startup, before requests/writes, after writes, and on a timer (at most 60 seconds between maintenance runs, scheduled earlier for the next expiry). Space is reserved by eviction before a temporary write. Filesystem block overhead and the separate small token registry are outside this record-byte limit. The clock must be correct; retention cannot run while the process or filesystem is unavailable, and startup performs overdue cleanup before listening.

Request logs contain only `tokenHashPrefix`, `batchId`, `bytes`, `outcome`, and fixed `reason` codes. Malformed IDs and bearer tokens are never logged. Bodies, exception messages, raw tokens, and forwarded headers are never logged. CLI failures emit only fixed error codes. Library test seams (`now`, a smaller `maxBytes`, `beforeRename`, and `logger`) do not change the production CLI limits.

## Read stored events on the Mini

Run the lookup locally through the existing private access to the receiver batch
directory. Use the service's existing owner or authorized reader account. Supply
the app installation hash (`app.installIdHash`) and an inclusive UTC event time
range in Unix milliseconds. The command needs read access to batch files.

```sh
node tools/remote-diagnostics-receiver/src/read-events.mjs \
  --data-dir /private/receiver/batches \
  --install-hash aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa \
  --from-ms 1795136400000 --to-ms 1795137000000 --limit 200
```

Add `--request-id <uuid>` to follow a voice request across batches. Run the same
time range without that flag to see nearby events such as hybrid sampling gaps.
The command checks the stored envelope, body digest and protocol v1 schema. It
prints JSON with the event, batch ID and source (`events` or `logcat`) for each
match, ordered by event time. The default limit is 200 and the maximum is 1,000.
If more events match, the command keeps the newest ones and reports
`omittedByLimit`. A narrower time range can recover the earlier matches.

The `skipped` counts cover expired, invalid and unreadable batch records across
the directory. Expiry uses receiver acceptance time. Files outside the batch
naming scheme are ignored. The command reads the live store, so retention can
remove a file before it is read. The lookup opens no listener, uses no token
registry, and leaves the batch store untouched. Output excludes authorization
hashes, credentials and raw body bytes.
