/**
 * lib/core.js — pure, side-effect-free helpers shared by the MV3 service
 * worker, the popup page and the node self-test (test/selftest.mjs).
 *
 * Runs in three environments:
 *   - Chrome MV3 service worker / popup (ESM imports)
 *   - node (ESM; package.json sets "type": "module")
 *
 * RULE: no chrome.* APIs, no DOM, no network, no logging of secret values
 * here. Keep it pure so every branch is unit-testable in node.
 */

/** Server-side cap: EhCookieImportRequest.cookies is @NotBlank @Size(max = 16384). */
export const MAX_COOKIE_TEXT = 16384;

/** Auto-sync debounce: never push more often than this. */
export const MIN_PUSH_INTERVAL_MS = 10 * 60 * 1000;

/** Periodic backstop alarm cadence (minutes). */
export const PERIODIC_ALARM_MIN = 15;

/** IPB identity cookies — the actual login credentials. */
export const IDENTITY_COOKIE_NAMES = ['ipb_member_id', 'ipb_pass_hash'];

/**
 * The exhentai session cookie. When stale, the origin soft-blocks the
 * server (HTTP 200 + empty body); syncing a fresh one is the cure.
 */
export const SESSION_COOKIE_NAME = 'igneous';

/** Priority order (earliest = most valuable when truncating under the cap). */
export const PRIORITY_COOKIE_NAMES = ['ipb_member_id', 'ipb_pass_hash', 'igneous'];

/**
 * Cookies we never send. cf_clearance is bound to the originating UA+IP and
 * the server drops it anyway (EhImportService.importPastedCookies), so
 * collecting it is pointless noise.
 */
export const SKIP_COOKIE_NAMES = ['cf_clearance'];

/**
 * Lowercased cookie names that mirror Set-Cookie attribute tokens and are
 * skipped by the server-side parser (EhImportService.COOKIE_ATTRIBUTE_NAMES).
 * Real browser cookies won't carry these names, but filtering mirrors the
 * server so we never waste the char budget on tokens it would ignore.
 */
export const EH_COOKIE_ATTRIBUTE_NAMES = [
  'expires',
  'max-age',
  'path',
  'domain',
  'secure',
  'httponly',
  'samesite',
  'partitioned',
];

/** The domains whose cookies we read (chrome.cookies.getAll is scoped to these). */
export const EH_DOMAINS = ['e-hentai.org', 'exhentai.org'];

/** Server API paths (relative to the configured origin). */
export const API_LOGIN = '/api/v1/auth/login';
export const API_STATUS = '/api/v1/auth/status';
export const API_EH_COOKIES = '/api/v1/auth/eh-cookies';

/**
 * True when `domain` is exactly an EH domain or a proper subdomain of one.
 * Dot-boundary safe: "notexhentai.org" and "exhentai.org.evil.com" are false.
 */
export function isEhCookieDomain(domain) {
  if (typeof domain !== 'string') return false;
  const d = domain.trim().toLowerCase().replace(/^\./, '');
  if (!d) return false;
  for (const base of EH_DOMAINS) {
    if (d === base || d.endsWith('.' + base)) return true;
  }
  return false;
}

/** Priority rank of a cookie name; lower = more important. */
function priorityRank(name) {
  const i = PRIORITY_COOKIE_NAMES.indexOf(String(name).toLowerCase());
  return i === -1 ? PRIORITY_COOKIE_NAMES.length : i;
}

/**
 * Filter + normalize a raw chrome.cookies.Cookie[] list into the pairs we
 * send: EH domains only, cf_clearance / attribute-like / empty entries out,
 * duplicate names deduped (first wins), sorted by priority then name.
 * Deterministic output for identical input sets regardless of input order.
 */
export function prepareCookies(cookies) {
  const seen = new Set();
  const out = [];
  for (const c of cookies || []) {
    if (!c || typeof c.name !== 'string' || typeof c.value !== 'string') continue;
    const name = c.name.trim();
    const value = c.value.trim();
    if (!name || !value) continue;
    // Defensive: getAll() is already domain-scoped, but never trust it blindly.
    if (c.domain && !isEhCookieDomain(c.domain)) continue;
    const lower = name.toLowerCase();
    if (SKIP_COOKIE_NAMES.includes(lower)) continue;
    if (EH_COOKIE_ATTRIBUTE_NAMES.includes(lower)) continue;
    if (seen.has(lower)) continue; // first occurrence wins
    seen.add(lower);
    out.push({ name, value, domain: typeof c.domain === 'string' ? c.domain : '' });
  }
  out.sort(
    (a, b) =>
      priorityRank(a.name) - priorityRank(b.name) || a.name.localeCompare(b.name),
  );
  return out;
}

/** True when both identity cookies are present (i.e. a real EH login). */
export function hasIdentityCookies(cookies) {
  const names = new Set((cookies || []).map((c) => String(c?.name || '').toLowerCase()));
  return IDENTITY_COOKIE_NAMES.every((n) => names.has(n));
}

/**
 * SHA-256 hex fingerprint over ONLY the priority cookies (identity + igneous),
 * order-independent and deduped by name. Used to detect value changes without
 * ever storing or logging raw cookie values. Returns null when there is
 * nothing to fingerprint.
 */
export async function fingerprintCookies(cookies) {
  const byName = new Map();
  for (const c of cookies || []) {
    if (!c || typeof c.name !== 'string' || typeof c.value !== 'string') continue;
    const lower = c.name.trim().toLowerCase();
    if (!PRIORITY_COOKIE_NAMES.includes(lower)) continue;
    if (!byName.has(lower)) byName.set(lower, { name: c.name.trim(), value: c.value.trim() });
  }
  if (byName.size === 0) return null;
  const joined = [...byName.entries()]
    .sort(([a], [b]) => (a < b ? -1 : a > b ? 1 : 0))
    .map(([, v]) => `${v.name}=${v.value}`)
    .join('\n');
  const subtle = globalThis.crypto && globalThis.crypto.subtle;
  if (!subtle) throw new Error('crypto.subtle is not available in this environment');
  const digest = await subtle.digest('SHA-256', new TextEncoder().encode(joined));
  return Array.from(new Uint8Array(digest), (b) => b.toString(16).padStart(2, '0')).join('');
}

/**
 * Build the `name=value; name2=value2` text sent to the server, honouring the
 * 16384-char cap. Greedy fit in priority order: pairs that don't fit are
 * dropped (lowest priority last) and their NAMES reported for the status note.
 * If even the single highest-priority pair exceeds the cap (essentially
 * impossible for real EH cookies) it is hard-truncated and flagged.
 *
 * @returns {{text: string, dropped: string[], truncated: boolean, hardTruncated: boolean}}
 */
export function buildCookieText(cookies, maxLen = MAX_COOKIE_TEXT) {
  const prepared = prepareCookies(cookies);
  const parts = [];
  const dropped = [];
  let hardTruncated = false;
  let prefixLen = 0; // length of parts joined so far (without trailing '; ')
  for (const c of prepared) {
    const pair = `${c.name}=${c.value}`;
    const candidateLen = parts.length === 0 ? pair.length : prefixLen + 2 + pair.length;
    if (candidateLen <= maxLen) {
      if (parts.length > 0) prefixLen += 2;
      parts.push(pair);
      prefixLen += pair.length;
    } else {
      dropped.push(c.name);
    }
  }
  let text = parts.join('; ');
  if (parts.length === 0 && prepared.length > 0) {
    // Even the top-priority pair is oversized: hard-truncate, flag it loudly.
    text = `${prepared[0].name}=${prepared[0].value}`.slice(0, maxLen);
    hardTruncated = true;
  }
  return { text, dropped, truncated: dropped.length > 0 || hardTruncated, hardTruncated };
}

/**
 * Auto-sync gate. Pure decision table; the caller decides what to do with
 * `reason`. Manual ("force") syncs bypass this entirely in background.js.
 *
 * @returns {{push: boolean, reason: string}}
 */
export function shouldAutoPush(input) {
  const {
    now,
    enabled = true,
    hasServer = false,
    hasIdentity = false,
    fingerprint = null,
    lastFingerprint = null,
    lastPushAt = 0,
    minIntervalMs = MIN_PUSH_INTERVAL_MS,
    backoffUntil = 0,
  } = input || {};
  if (!hasServer) return { push: false, reason: 'no-server' };
  if (!enabled) return { push: false, reason: 'auto-disabled' };
  if (!hasIdentity) return { push: false, reason: 'no-identity' };
  if (backoffUntil > now) return { push: false, reason: 'backoff' };
  if (!fingerprint || fingerprint === lastFingerprint) {
    return { push: false, reason: 'unchanged' };
  }
  if (lastPushAt > 0 && now - lastPushAt < minIntervalMs) {
    return { push: false, reason: 'interval' };
  }
  return { push: true, reason: 'changed' };
}

/** Verdict for a fetch that never reached the server (network/timeout). */
export function networkVerdict(message) {
  return { kind: 'network', ok: false, imported: 0, message: message || '网络错误' };
}

/**
 * Interpret POST /api/v1/auth/eh-cookies.
 * Server contract: 200 {success:true, message:"Imported N cookie(s)", imported:N}
 *                  400 {success:false, message:"No usable site cookies found in the pasted text", imported:0}
 *                  429 {success:false, message:"Too many login attempts. Try again later.", imported:0}
 *
 * @param {number} status HTTP status (0 = network failure, handled by caller via networkVerdict)
 * @param {object|null} body parsed JSON body or null
 */
export function interpretSyncResponse(status, body) {
  const message = body && typeof body.message === 'string' ? body.message : '';
  const imported = body && Number.isFinite(Number(body.imported)) ? Number(body.imported) : 0;
  if (status === 200) {
    if (body && body.success === true && imported > 0) {
      return { kind: 'success', ok: true, imported, message };
    }
    return { kind: 'unexpected', ok: false, imported: 0, message: message || `意外响应 (HTTP ${status})` };
  }
  if (status === 401) return { kind: 'unauthorized', ok: false, imported: 0, message };
  if (status === 429) return { kind: 'rate-limited', ok: false, imported: 0, message };
  if (status === 400) return { kind: 'bad-request', ok: false, imported: 0, message };
  return {
    kind: 'server-error',
    ok: false,
    imported: 0,
    message: message || `服务器错误 (HTTP ${status})`,
  };
}

/**
 * Interpret POST /api/v1/auth/login.
 * Success: 200 {success:true, message:"登录成功", token:"<43-char>", username}
 */
export function interpretLoginResponse(status, body) {
  const message = body && typeof body.message === 'string' ? body.message : '';
  if (status === 200 && body && body.success === true && typeof body.token === 'string' && body.token) {
    return { ok: true, token: body.token, message };
  }
  if (status === 429) {
    return { ok: false, rateLimited: true, message: message || '服务器登录频率受限，请稍后再试' };
  }
  return { ok: false, rateLimited: false, message: message || `登录失败 (HTTP ${status})` };
}

/**
 * Hostname format: a DNS name (labels of letters/digits/hyphens, not
 * starting/ending with a hyphen) or a bracketed IPv6 literal. The WHATWG URL
 * parser accepts many hosts no real server could have (e.g. "nope!!" — "!"
 * is not a forbidden host code point), so we validate explicitly to catch
 * typos at save time instead of at fetch time.
 */
const HOSTNAME_RE =
  /^(?:[a-zA-Z0-9](?:[a-zA-Z0-9-]*[a-zA-Z0-9])?(?:\.[a-zA-Z0-9](?:[a-zA-Z0-9-]*[a-zA-Z0-9])?)*|\[[0-9a-fA-F:.]+\])$/;

/**
 * Normalize user-typed server URL input into a fetchable origin + the
 * chrome.permissions match pattern for it. Accepts "192.168.1.5:8081"
 * (scheme-less → http://), trims whitespace/paths, rejects non-http(s)
 * and malformed hostnames.
 *
 * @returns {{ok: true, url: string, origin: string, pattern: string} | {ok: false, error: string}}
 */
export function normalizeServerUrl(input) {
  if (typeof input !== 'string') return { ok: false, error: '地址无效' };
  const trimmed = input.trim();
  if (!trimmed) return { ok: false, error: '请填写服务器地址' };
  let candidate = trimmed;
  if (!/^[a-zA-Z][a-zA-Z0-9+.-]*:\/\//.test(candidate)) {
    candidate = 'http://' + candidate;
  }
  let u;
  try {
    u = new URL(candidate);
  } catch {
    return { ok: false, error: '服务器地址格式不正确' };
  }
  if (u.protocol !== 'http:' && u.protocol !== 'https:') {
    return { ok: false, error: '仅支持 HTTP/HTTPS 协议' };
  }
  if (!u.hostname) return { ok: false, error: '服务器地址缺少主机名' };
  if (!HOSTNAME_RE.test(u.hostname)) {
    return { ok: false, error: '服务器地址的主机名无效（仅支持域名或 IP）' };
  }
  const origin = u.origin; // scheme://host[:port], no trailing slash/path
  return { ok: true, url: origin, origin, pattern: origin + '/*' };
}

/** Match pattern for an already-normalized server URL (or null). */
export function serverPermissionPattern(url) {
  const n = normalizeServerUrl(url);
  return n.ok ? n.pattern : null;
}