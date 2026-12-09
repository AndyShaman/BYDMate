export const ENDPOINT = 'https://bobs-mac-mini-openclaw.tail3549c7.ts.net:9443';
export const HOST = new URL(ENDPOINT).host;
export const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;
export const HASH = /^[0-9a-f]{64}$/;
export const TOKEN = /^[A-Za-z0-9_-]{43}$/;
export const DIGEST = /^sha256=[0-9a-f]{64}$/;
const states = ['preparing', 'listening', 'processing', 'running_command', 'waiting_assistant', 'speaking', 'done', 'refused', 'failed', 'stopped'];
const reasons = ['none', 'cancelled', 'timeout', 'not_ready', 'permission', 'unavailable', 'transport', 'http', 'protocol', 'storage', 'rejected', 'unknown'];
const backends = ['local_asr', 'local_tts', 'openrouter', 'openclaw'];
const exceptions = ['none', 'IOException', 'SocketTimeoutException', 'SSLException', 'IllegalStateException', 'CancellationException', 'Other'];
const actionOutcomes = ['success', 'failure', 'cancelled'];
const voiceRoutes = {
  local: actionOutcomes,
  assistant: [...actionOutcomes, 'handed_off'],
  refused: ['refused'],
  unrecognized: ['no_match', 'cancelled', 'failure']
};
const voiceActions = ['heating', 'climate', 'vehicle_control', 'vehicle_query', 'volume', 'media', 'navigation',
  'call', 'automation', 'alias', 'compound', 'other'];
const refusalReasons = ['command_negated', 'command_quoted', 'command_ambiguous', 'command_partial',
  'command_unsupported', 'command_nav_incomplete', 'command_call_incomplete', 'speed_unknown', 'park_required',
  'ac_temp_unknown', 'value_unknown', 'alias_blocked', 'confirm_declined', 'confirm_timed_out', 'confirm_unavailable',
  'contacts_permission', 'contacts_unreadable', 'contact_not_found', 'ai_disabled', 'echo', 'rule_not_found', 'other'];
const tripTargets = ['trip_1', 'trip_2'];
const actionTargets = {
  navigate: ['welcome', 'dashboard', 'stats', 'trips', 'charges', 'automation', 'settings', 'trip_temperature',
    'tech_panel', 'tariff_periods', 'agent_chat', 'voice_journal', 'voice_user_phrases', 'other'],
  settings_change: ['appearance', 'units', 'currency', 'range', 'tariff', 'vehicle', 'voice', 'assistant',
    'integrations', 'notifications', 'map', 'tracking', 'updates', 'backup', 'other'],
  dispatch: ['param', 'notification', 'notification_silent', 'notification_sound', 'app_launch', 'app_close',
    'call', 'navigate', 'url', 'yandex_music', 'youtube', 'go_home', 'delay', 'media_volume', 'media_key',
    'sentry', 'hotspot', 'screen', 'cluster_projection', 'toggle', 'speak', 'agent_query', 'split_screen',
    'split_screen_close', 'split_screen_toggle', 'telegram_report', 'other'],
  tracking_start: ['tracking_service'],
  tracking_stop: ['tracking_service'],
  trip_reset_manual: tripTargets,
  trip_reset_automatic: tripTargets,
  backup: ['configuration'],
  restore: ['configuration']
};
const lifecycleCategories = {
  process_start: ['application'],
  service_start: ['tracking_service'],
  service_stop: ['tracking_service'],
  dependency: ['vehicle_api', 'helper', 'database', 'settings', 'usage_tracking', 'permissions', 'backup']
};
const samplingCategories = {
  available: ['fresh_rpm', 'fresh_fuel', 'fresh_soc', 'fresh_hev'],
  gap: ['sampling_gap'],
  rejected: ['pre_run', 'stale', 'non_increasing', 'gap', 'wall_discontinuity', 'expired', 'time_rollback',
    'missing', 'out_of_bounds', 'counter_rollback', 'counter_jump', 'charging', 'ignition_boundary',
    'engine_evidence', 'window_limit']
};
const reconciliationCategories = {
  rejected: ['ambiguous_partition', 'ambiguous_authoritative_overlap', 'ambiguous_native_overlap',
    'missing_or_partial_metric', 'conflicting_live_frames', 'unproven_live_frame'],
  success: ['live_frame_admitted'],
  failure: ['read_failed']
};
const hybridLifecycleCategories = {
  tracking: ['run_start', 'run_stop', 'disconnect', 'drive_open', 'drive_resume', 'drive_close', 'source_changed',
    'drive_abandon', 'passive_close', 'flush', 'cold_start_reconcile'],
  reset: ['cut_pinned', 'cut_unavailable', 'whole_session', 'reset_failed']
};
function requireValid(ok) { if (!ok) throw new Error('invalid_schema'); }
function object(value, required, optional = []) {
  requireValid(value !== null && typeof value === 'object' && !Array.isArray(value));
  requireValid(required.every(k => Object.hasOwn(value, k)) && Object.keys(value).every(k => required.includes(k) || optional.includes(k)));
}
function integer(value, min = 0, max = Number.MAX_SAFE_INTEGER) { requireValid(Number.isSafeInteger(value) && value >= min && value <= max); }
function enumeration(value, values) { requireValid(values.includes(value)); }
function matches(value, pattern) { requireValid(typeof value === 'string' && pattern.test(value)); }
function boolean(value) { requireValid(typeof value === 'boolean'); }
function lookup(table, key) {
  requireValid(typeof key === 'string' && Object.hasOwn(table, key));
  return table[key];
}
function voiceCommand(value) {
  const outcomes = lookup(voiceRoutes, value.route);
  const required = ['type', 'atMs', 'occurrenceId', 'requestId', 'route', 'outcome', 'durationMs'];
  if (value.route === 'local') required.push('action');
  if (value.route === 'refused') required.push('refusalReason');
  object(value, required);
  enumeration(value.outcome, outcomes);
  if (value.route === 'local') enumeration(value.action, voiceActions);
  if (value.route === 'refused') enumeration(value.refusalReason, refusalReasons);
  matches(value.occurrenceId, UUID);
  matches(value.requestId, UUID);
  integer(value.durationMs, 0, 300000);
}
function appAction(value) {
  object(value, ['type', 'atMs', 'occurrenceId', 'action', 'target', 'outcome']);
  matches(value.occurrenceId, UUID);
  enumeration(value.target, lookup(actionTargets, value.action));
  enumeration(value.outcome, [...actionOutcomes, 'started', 'skipped', 'refused']);
}
function appLifecycle(value) {
  object(value, ['type', 'atMs', 'stage', 'outcome', 'category']);
  enumeration(value.category, lookup(lifecycleCategories, value.stage));
  enumeration(value.outcome, value.stage === 'dependency' ? ['failure', 'unavailable'] : actionOutcomes);
}
function hybridSummary(value) {
  const counted = value.stage === 'sampling' || value.stage === 'reconciliation';
  const required = ['type', 'atMs', 'stage', 'outcome', 'category'];
  if (counted) required.push('count');
  object(value, required);
  if (counted) {
    const categories = value.stage === 'sampling' ? samplingCategories : reconciliationCategories;
    enumeration(value.category, lookup(categories, value.outcome));
    integer(value.count, 0, 65535);
  } else {
    enumeration(value.category, lookup(hybridLifecycleCategories, value.stage));
    enumeration(value.outcome, [...actionOutcomes, 'skipped']);
  }
}
const tailscaleOrigins = ['start', 'wake', 'network', 'timer', 'status'];
const tailscaleOutcomes = ['sent', 'receiver_missing', 'send_failed', 'error', 'skipped'];
const tailscaleSkipReasons = ['disabled', 'invalid_endpoint', 'unpaired', 'awaiting_approval', 'revoked', 'identity_changed'];
function tailscaleRequest(value) {
  const skipped = value.outcome === 'skipped';
  object(value, ['type', 'atMs', 'origin', 'outcome', ...(skipped ? ['skipReason'] : [])]);
  enumeration(value.origin, tailscaleOrigins);
  enumeration(value.outcome, tailscaleOutcomes);
  if (skipped) enumeration(value.skipReason, tailscaleSkipReasons);
}
function vpnState(value) {
  object(value, ['type', 'atMs', 'state', 'change', 'previousStateMs']);
  enumeration(value.state, ['up', 'down']);
  enumeration(value.change, ['initial', 'changed']);
  integer(value.previousStateMs);
  if (value.change === 'initial') requireValid(value.previousStateMs === 0);
}
const expandedEvents = {
  'voice.command': voiceCommand,
  'app.action': appAction,
  'app.lifecycle': appLifecycle,
  'hybrid.summary': hybridSummary,
  'tailscale.request': tailscaleRequest,
  'vpn.state': vpnState
};
function event(value) {
  requireValid(value !== null && typeof value === 'object');
  requireValid(typeof value.type === 'string');
  integer(value.atMs);
  if (Object.hasOwn(expandedEvents, value.type)) {
    expandedEvents[value.type](value);
    return;
  }
  const templates = {
    'voice.lifecycle': [['state', 'durationMs'], ['reason', 'requestId']],
    'voice.failure': [['stage', 'reason', 'exceptionClass'], ['durationMs', 'requestId']],
    'connection.request': [['backend', 'operation', 'durationMs', 'outcome'], ['httpStatus']],
    'connection.failure': [['backend', 'phase', 'reason', 'exceptionClass', 'retryable'], ['httpStatus']]
  };
  requireValid(Object.hasOwn(templates, value.type));
  const [required, optional] = templates[value.type];
  object(value, ['type', 'atMs', ...required], optional);
  for (const [key, values] of Object.entries({ state: states, stage: states, reason: reasons, exceptionClass: exceptions,
    backend: backends, operation: ['load', 'recognize', 'synthesize', 'chat', 'prewarm'],
    outcome: actionOutcomes, phase: ['connect', 'request', 'response', 'decode'] })) {
    if (Object.hasOwn(value, key)) enumeration(value[key], values);
  }
  if (Object.hasOwn(value, 'durationMs')) integer(value.durationMs, 0, value.type.startsWith('voice.') ? 300000 : 120000);
  if (Object.hasOwn(value, 'httpStatus')) integer(value.httpStatus, 100, 599);
  if (Object.hasOwn(value, 'retryable')) boolean(value.retryable);
  if (Object.hasOwn(value, 'requestId')) matches(value.requestId, UUID);
}
function events(value) { requireValid(Array.isArray(value)); value.forEach(event); }

export function parseBatchJson(json) {
  const batch = JSON.parse(json);
  // With syntax already checked, a string followed by a colon is an object key.
  // Scan the original text because JSON.parse discards earlier duplicate members.
  const objectKeys = [];
  for (let index = 0; index < json.length; index++) {
    const char = json[index];
    if (char === '{') {
      objectKeys.push(new Set());
    } else if (char === '}') {
      objectKeys.pop();
    } else if (char === '"') {
      const start = index++;
      while (json[index] !== '"') {
        if (json[index] === '\\') index++;
        index++;
      }
      let next = index + 1;
      while (/[ \t\r\n]/.test(json[next])) next++;
      if (json[next] === ':') {
        const key = JSON.parse(json.slice(start, index + 1));
        const keys = objectKeys.at(-1);
        requireValid(!keys.has(key));
        keys.add(key);
      }
    }
  }
  validateBatch(batch);
  return batch;
}

export function validateBatch(value) {
  object(value, ['schemaVersion', 'batchId', 'createdAtMs', 'app', 'environment', 'logcat', 'events', 'counters']);
  requireValid(value.schemaVersion === 1); matches(value.batchId, UUID); integer(value.createdAtMs);
  object(value.app, ['version', 'versionCode', 'buildType', 'installIdHash']);
  matches(value.app.version, /^[0-9.\-]{1,32}$/); integer(value.app.versionCode, 1);
  enumeration(value.app.buildType, ['debug', 'release']); matches(value.app.installIdHash, HASH);
  object(value.environment, ['apiLevel', 'manufacturer', 'model', 'capabilities']); integer(value.environment.apiLevel, 29, 100);
  enumeration(value.environment.manufacturer, ['byd', 'google', 'other']); enumeration(value.environment.model, ['head_unit', 'emulator', 'other']);
  object(value.environment.capabilities, ['microphone', 'overlay', 'notificationListener']);
  Object.values(value.environment.capabilities).forEach(boolean);
  object(value.logcat, ['entries', 'droppedUnrecognisedLines', 'truncatedLogEvents']); events(value.logcat.entries);
  integer(value.logcat.droppedUnrecognisedLines); integer(value.logcat.truncatedLogEvents); events(value.events);
  object(value.counters, ['captureDropped', 'queueDropped', 'storageFailures']); Object.values(value.counters).forEach(v => integer(v));
  return true;
}
export function validateImport(value) {
  object(value, ['schemaVersion', 'endpoint', 'bearerToken']);
  requireValid(value.schemaVersion === 1 && value.endpoint === ENDPOINT); matches(value.bearerToken, TOKEN);
  return true;
}
