/**
 * background.js — MV3 service worker: the auto-sync engine.
 *
 * Responsibilities
 *  - watch e-hentai/exhentai cookie changes (chrome.cookies.onChanged) plus a
 *    ~15 min periodic alarm as a backstop;
 *  - push cookie text to the configured AnotherViewer server
 *    (POST /api/v1/auth/eh-cookies) only when identity/igneous VALUES changed
 *    and ≥10 min passed since the last successful push;
 *  - authenticate the same way the WebUI frontend does
 *    (Authorization: Bearer <token from POST /api/v1/auth/login>; on 401
 *    re-login once and retry; tokenless when the server has auth disabled,
 *    discovered via GET /api/v1/auth/status → authRequired);
 *  - keep human-readable status in chrome.storage.local for the popup.
 *
 * SECURITY HYGIENE
 *  - Never log or store cookie VALUES (change detection uses a SHA-256
 *    fingerprint from lib/core.js) and never log passwords. Only names,
 *    counts, status codes and server messages are logged/stored.
 *  - No telemetry. Network traffic goes only to the user-configured server;
 *    all other activity is local cookie reads.
 *  - The WebUI password IS stored in chrome.storage.local (plaintext) because
 *    the server token TTL defaults to 24 h with no refresh endpoint — unattended
 *    re-login after expiry requires it. Documented in README + report.
 */

import {
  API_EH_COOKIES,
  API_LOGIN,
  API_STATUS,
  MAX_COOKIE_TEXT,
  MIN_PUSH_INTERVAL_MS,
  PERIODIC_ALARM_MIN,
  buildCookieText,
  fingerprintCookies,
  hasIdentityCookies,
  interpretLoginResponse,
  interpretSyncResponse,
  isEhCookieDomain,
  networkVerdict,
  normalizeServerUrl,
  prepareCookies,
  serverPermissionPattern,
  shouldAutoPush,
} from './lib/core.js';

const ALARM_PERIODIC = 'eh-sync-periodic';
const FETCH_TIMEOUT_MS = 15000;
/** How long auto-sync holds off after a failed login (wrong credentials). */
const LOGIN_BACKOFF_MS = 30 * 60 * 1000;
/** How long auto-sync holds off after a server 429 (max lockout is 480 s). */
const RATE_LIMIT_BACKOFF_MS = 10 * 60 * 1000;

/** In-memory guard so concurrent triggers never run two pushes at once. */
let syncInFlight = null;

// ---------------------------------------------------------------------------
// storage helpers
// ---------------------------------------------------------------------------

async function getState() {
  return chrome.storage.local.get(null);
}

async function setState(patch) {
  await chrome.storage.local.set(patch);
}

// ---------------------------------------------------------------------------
// cookie collection
// ---------------------------------------------------------------------------

/**
 * Read all cookies for both EH domains (including subdomains such as
 * forums.e-hentai.org). Returns RAW chrome cookie objects.
 */
async function collectRawEhCookies() {
  const [a, b] = await Promise.all([
    chrome.cookies.getAll({ domain: 'e-hentai.org' }),
    chrome.cookies.getAll({ domain: 'exhentai.org' }),
  ]);
  return [...a, ...b];
}

// ---------------------------------------------------------------------------
// server I/O (fetch with timeout; never logs bodies/values)
// ---------------------------------------------------------------------------

/**
 * @returns {Promise<{ok: boolean, status: number, data: any, network?: boolean, message?: string}>}
 */
async function fetchJson(url, { method = 'GET', headers = {}, body = null } = {}) {
  const ctrl = new AbortController();
  const timer = setTimeout(() => ctrl.abort(), FETCH_TIMEOUT_MS);
  try {
    const resp = await fetch(url, { method, headers, body, signal: ctrl.signal });
    let data = null;
    try {
      data = await resp.json();
    } catch {
      data = null; // non-JSON body (proxy error page, etc.)
    }
    return { ok: resp.ok, status: resp.status, data };
  } catch (err) {
    const message =
      err && err.name === 'AbortError' ? '请求超时' : (err && err.message) || '网络错误';
    return { ok: false, status: 0, data: null, network: true, message };
  } finally {
    clearTimeout(timer);
  }
}

async function probeStatus(serverUrl) {
  return fetchJson(serverUrl + API_STATUS);
}

async function doLogin(serverUrl, username, password) {
  const r = await fetchJson(serverUrl + API_LOGIN, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ username, password }),
  });
  if (r.network) {
    return { ok: false, rateLimited: false, message: `无法连接服务器：${r.message}` };
  }
  return interpretLoginResponse(r.status, r.data);
}

async function postEhCookies(serverUrl, token, cookieText) {
  const headers = { 'Content-Type': 'application/json' };
  if (token) headers.Authorization = `Bearer ${token}`;
  const r = await fetchJson(serverUrl + API_EH_COOKIES, {
    method: 'POST',
    headers,
    body: JSON.stringify({ cookies: cookieText }),
  });
  if (r.network) return networkVerdict(r.message);
  return interpretSyncResponse(r.status, r.data);
}

// ---------------------------------------------------------------------------
// session management (token / tokenless depending on server auth mode)
// ---------------------------------------------------------------------------

/**
 * Resolve a usable auth state for POSTing.
 * @returns {Promise<{token?: string|null, error?: string, loginFailed?: boolean}>}
 */
async function ensureSession(state, { allowLogin = true } = {}) {
  if (state.authRequired === false) return { token: null }; // server auth off
  if (typeof state.token === 'string' && state.token) return { token: state.token };

  if (!allowLogin || !state.username || !state.password) {
    // No credentials on hand — probe the public status endpoint.
    const probe = await probeStatus(state.serverUrl);
    if (!probe.ok && probe.network) {
      return { error: `无法连接服务器（${probe.message}），请确认地址可达。` };
    }
    if (probe.ok && probe.data && probe.data.authRequired === false) {
      await setState({ authRequired: false });
      return { token: null };
    }
    return {
      error: '服务器已开启登录，但尚未保存 WebUI 凭据。请在弹窗中填写用户名和密码后保存。',
    };
  }

  const login = await doLogin(state.serverUrl, state.username, state.password);
  if (!login.ok) {
    return { error: `登录失败：${login.message}`, loginFailed: true, rateLimited: !!login.rateLimited };
  }
  await setState({ token: login.token, authRequired: true });
  return { token: login.token };
}

// ---------------------------------------------------------------------------
// badge / title
// ---------------------------------------------------------------------------

async function refreshBadge() {
  try {
    const st = await chrome.storage.local.get(['lastError', 'lastSyncAt', 'lastImported']);
    const hasErr = !!st.lastError;
    await chrome.action.setBadgeText({ text: hasErr ? '!' : '' });
    await chrome.action.setBadgeBackgroundColor({ color: '#d93025' });
    let title = 'EH Cookie 同步';
    if (st.lastSyncAt) {
      const when = new Date(st.lastSyncAt).toLocaleString('zh-CN');
      title += ` · 上次同步 ${when}（导入 ${st.lastImported || 0} 条）`;
    }
    if (hasErr) title += ` · ${st.lastError}`;
    await chrome.action.setTitle({ title });
  } catch {
    // badge is cosmetic; never fail a sync over it
  }
}

// ---------------------------------------------------------------------------
// the sync engine
// ---------------------------------------------------------------------------

/**
 * @param {'cookie-change'|'periodic'|'manual'} trigger
 * @param {{force?: boolean}} opts force = manual sync (bypasses debounce gates)
 * @returns {Promise<{ok?: boolean, skipped?: string, message?: string, imported?: number}>}
 */
async function runSyncCheck(trigger, { force = false } = {}) {
  if (syncInFlight) {
    return force
      ? { ok: false, message: '正在同步中，请稍候…' }
      : { skipped: 'in-flight' };
  }
  const run = (async () => {
    const now = Date.now();
    const st = await getState();
    const serverUrl = typeof st.serverUrl === 'string' ? st.serverUrl : '';

    if (!serverUrl) {
      return force
        ? { ok: false, message: '请先在弹窗中保存服务器地址。' }
        : { skipped: 'no-server' };
    }

    // --- collect + gate ---------------------------------------------------
    const cookies = prepareCookies(await collectRawEhCookies());
    const hasIdentity = hasIdentityCookies(cookies);

    if (!hasIdentity) {
      if (force) {
        return {
          ok: false,
          message: '浏览器中未检测到 EH 身份 Cookie（ipb_member_id / ipb_pass_hash）。请先在浏览器中登录 e-hentai.org 或 exhentai.org。',
        };
      }
      return { skipped: 'no-identity' };
    }

    const fingerprint = await fingerprintCookies(cookies);

    if (!force) {
      const decision = shouldAutoPush({
        now,
        enabled: st.autoSyncEnabled !== false,
        hasServer: true,
        hasIdentity: true,
        fingerprint,
        lastFingerprint: st.lastPushFingerprint || null,
        lastPushAt: st.lastPushAt || 0,
        minIntervalMs: MIN_PUSH_INTERVAL_MS,
        backoffUntil: st.backoffUntil || 0,
      });
      if (!decision.push) return { skipped: decision.reason };
    } else if (
      st.backoffReason === 'rate-limit' &&
      (st.backoffUntil || 0) > now
    ) {
      const mins = Math.max(1, Math.ceil(((st.backoffUntil || 0) - now) / 60000));
      return {
        ok: false,
        message: `服务器正在限流，请约 ${mins} 分钟后再试。`,
      };
    }

    // --- build text ---------------------------------------------------------
    const built = buildCookieText(cookies, MAX_COOKIE_TEXT);
    if (!built.text) {
      await setState({ lastError: 'Cookie 文本为空，未发送。' });
      await refreshBadge();
      return { ok: false, message: '没有可发送的 Cookie。' };
    }
    const note = built.hardTruncated
      ? 'Cookie 文本因长度超限被截断，服务器可能只导入了部分 Cookie。'
      : built.dropped.length > 0
        ? `Cookie 文本超长，已按优先级丢弃 ${built.dropped.length} 项：${built.dropped.join(', ')}`
        : '';

    // --- permission precheck -------------------------------------------------
    const pattern = serverPermissionPattern(serverUrl);
    if (!pattern) {
      await setState({ lastError: '服务器地址无效，请在弹窗中重新保存。' });
      await refreshBadge();
      return { ok: false, message: '服务器地址无效，请重新保存。' };
    }
    let hasPerm = false;
    try {
      hasPerm = await chrome.permissions.contains({ origins: [pattern] });
    } catch {
      hasPerm = false;
    }
    if (!hasPerm) {
      const msg = '缺少服务器访问权限，请在弹窗中重新保存服务器地址并允许权限。';
      await setState({ lastError: msg });
      await refreshBadge();
      return { ok: false, message: msg };
    }

    // --- ensure auth ---------------------------------------------------------
    const auth = await ensureSession(st, { allowLogin: true });
    if (auth.error) {
      const patch = { lastError: auth.error };
      if (auth.loginFailed) {
        patch.backoffUntil = now + LOGIN_BACKOFF_MS;
        patch.backoffReason = 'login-failed';
      }
      await setState(patch);
      await refreshBadge();
      return { ok: false, message: auth.error };
    }

    // --- push (with a single 401 → re-login → retry) --------------------------
    let verdict = await postEhCookies(serverUrl, auth.token, built.text);
    if (verdict.kind === 'unauthorized') {
      // Token expired/revoked (or server auth mode changed): drop cached auth,
      // re-login once with stored credentials and retry exactly once.
      await setState({ token: null, authRequired: null });
      const auth2 = await ensureSession(
        { ...st, token: null, authRequired: null },
        { allowLogin: true },
      );
      if (auth2.error) {
        const patch = { lastError: auth2.error };
        if (auth2.loginFailed) {
          patch.backoffUntil = Date.now() + LOGIN_BACKOFF_MS;
          patch.backoffReason = 'login-failed';
        }
        await setState(patch);
        await refreshBadge();
        return { ok: false, message: auth2.error };
      }
      verdict = await postEhCookies(serverUrl, auth2.token, built.text);
    }

    // --- interpret + persist ---------------------------------------------------
    if (verdict.kind === 'success') {
      await setState({
        lastSyncAt: now,
        lastImported: verdict.imported,
        lastError: null,
        lastNote: note,
        lastPushAt: now,
        lastPushFingerprint: fingerprint,
        backoffUntil: 0,
        backoffReason: '',
      });
      await refreshBadge();
      return {
        ok: true,
        imported: verdict.imported,
        message: `同步成功：导入 ${verdict.imported} 条 Cookie${note ? '（' + note + '）' : ''}`,
      };
    }

    if (verdict.kind === 'rate-limited') {
      const msg = `服务器限流（429）：${verdict.message || '请求过于频繁'}。已暂停自动同步 10 分钟。`;
      await setState({
        lastError: msg,
        backoffUntil: now + RATE_LIMIT_BACKOFF_MS,
        backoffReason: 'rate-limit',
      });
      await refreshBadge();
      return { ok: false, message: msg };
    }

    if (verdict.kind === 'bad-request') {
      const msg = `服务器拒绝了本次 Cookie（400）：${verdict.message || '无可导入的 Cookie'}`;
      await setState({ lastError: msg });
      await refreshBadge();
      return { ok: false, message: msg };
    }

    // network / server-error / unexpected
    const msg =
      verdict.kind === 'network'
        ? `无法连接服务器（${serverUrl}）：${verdict.message}。请确认服务器运行中且从本机可达。`
        : `同步失败：${verdict.message || '未知错误'}`;
    await setState({ lastError: msg });
    await refreshBadge();
    return { ok: false, message: msg };
  })();

  syncInFlight = run;
  try {
    return await run;
  } finally {
    syncInFlight = null;
  }
}

// ---------------------------------------------------------------------------
// popup message handlers
// ---------------------------------------------------------------------------

async function handleGetState() {
  const st = await getState();
  const cookies = prepareCookies(await collectRawEhCookies());
  const names = new Set(cookies.map((c) => c.name.toLowerCase()));
  return {
    config: {
      serverUrl: typeof st.serverUrl === 'string' ? st.serverUrl : '',
      username: typeof st.username === 'string' ? st.username : '',
      hasPassword: !!st.password,
    },
    autoSyncEnabled: st.autoSyncEnabled !== false,
    status: {
      lastSyncAt: st.lastSyncAt || 0,
      lastImported: st.lastImported || 0,
      lastError: st.lastError || '',
      lastNote: st.lastNote || '',
    },
    eh: {
      hasIdentity: names.has('ipb_member_id') && names.has('ipb_pass_hash'),
      hasIgneous: names.has('igneous'),
      cookieNames: [...names].sort(),
    },
    backoffUntil: st.backoffUntil || 0,
  };
}

async function handleSaveConfig(payload) {
  const norm = normalizeServerUrl(payload && payload.serverUrl);
  if (!norm.ok) return { ok: false, message: norm.error };

  const prev = await getState();
  const prevUrl = typeof prev.serverUrl === 'string' ? prev.serverUrl : '';
  const urlChanged = prevUrl !== '' && prevUrl !== norm.url;
  const newUsername =
    typeof payload.username === 'string' ? payload.username.trim() : '';
  const newPassword =
    typeof payload.password === 'string' && payload.password ? payload.password : null;

  const patch = {
    serverUrl: norm.url,
    username: newUsername || (urlChanged ? '' : prev.username || ''),
  };
  if (urlChanged) {
    // Fresh server: token/fingerprint/backoff from the old one are meaningless.
    patch.token = null;
    patch.authRequired = null;
    patch.lastPushAt = 0;
    patch.lastPushFingerprint = null;
    patch.backoffUntil = 0;
    patch.backoffReason = '';
    patch.lastError = null;
    patch.lastNote = '';
  }
  if (newPassword) {
    patch.password = newPassword;
    patch.token = null; // force a fresh login with the new credentials
  }
  await setState(patch);

  const effective = { ...prev, ...patch };

  // --- connectivity / credential test --------------------------------------
  const probe = await probeStatus(norm.url);
  if (!probe.ok && (probe.network || probe.status === 0)) {
    await setState({ lastError: `已保存，但无法连接服务器：${probe.message || '网络错误'}` });
    await refreshBadge();
    return {
      ok: true,
      testFailed: true,
      message: `配置已保存，但无法连接服务器（${norm.url}）：${probe.message || '网络错误'}。请确认服务器运行中且从本机可达。`,
    };
  }
  if (!probe.ok) {
    await setState({ lastError: `已保存，但服务器状态探测异常（HTTP ${probe.status}）` });
    await refreshBadge();
    return { ok: true, testFailed: true, message: `配置已保存，但服务器响应异常（HTTP ${probe.status}）。` };
  }

  if (probe.data && probe.data.authRequired === false) {
    await setState({ authRequired: false, lastError: null });
    await refreshBadge();
    return { ok: true, message: '连接成功。服务器未开启登录，无需凭据即可同步。' };
  }

  // Server requires auth → credentials are mandatory.
  const user = effective.username;
  const pass = newPassword || effective.password || '';
  if (!user || !pass) {
    await setState({ authRequired: true, lastError: '服务器已开启登录，缺少 WebUI 用户名或密码。' });
    await refreshBadge();
    return {
      ok: true,
      testFailed: true,
      message: '配置已保存。服务器已开启登录，请填写 WebUI 用户名和密码后再次保存。',
    };
  }

  const login = await doLogin(norm.url, user, pass);
  if (!login.ok) {
    const backoffPatch = login.rateLimited
      ? { backoffUntil: Date.now() + RATE_LIMIT_BACKOFF_MS, backoffReason: 'rate-limit' }
      : { backoffUntil: Date.now() + LOGIN_BACKOFF_MS, backoffReason: 'login-failed' };
    await setState({ lastError: `登录失败：${login.message}`, ...backoffPatch });
    await refreshBadge();
    return {
      ok: true,
      testFailed: true,
      message: `配置已保存，但登录失败：${login.message}${login.rateLimited ? '（服务器正在限流，请稍后再试）' : '（请检查用户名和密码）'}`,
    };
  }

  await setState({
    token: login.token,
    authRequired: true,
    lastError: null,
    backoffUntil: 0,
    backoffReason: '',
  });
  await refreshBadge();
  return { ok: true, message: '连接并登录成功，Token 已保存。' };
}

async function handleSetAuto(enabled) {
  await setState({ autoSyncEnabled: !!enabled });
  return { ok: true };
}

// ---------------------------------------------------------------------------
// wiring (synchronous top-level registration is REQUIRED in MV3)
// ---------------------------------------------------------------------------

chrome.runtime.onInstalled.addListener(async (details) => {
  const st = await chrome.storage.local.get('autoSyncEnabled');
  if (st.autoSyncEnabled === undefined) {
    await setState({ autoSyncEnabled: true });
  }
  await ensurePeriodicAlarm();
  await refreshBadge();
  if (details.reason === 'install') {
    console.info('[eh-cookie-sync] installed; open the popup to configure the server.');
  }
});

chrome.runtime.onStartup.addListener(async () => {
  await ensurePeriodicAlarm();
});

async function ensurePeriodicAlarm() {
  const existing = await chrome.alarms.get(ALARM_PERIODIC);
  if (!existing) {
    chrome.alarms.create(ALARM_PERIODIC, { periodInMinutes: PERIODIC_ALARM_MIN });
  }
}

chrome.alarms.onAlarm.addListener((alarm) => {
  if (alarm && alarm.name === ALARM_PERIODIC) {
    void runSyncCheck('periodic');
  }
});

chrome.cookies.onChanged.addListener((info) => {
  const domain = info && info.cookie ? info.cookie.domain : '';
  if (!isEhCookieDomain(domain)) return;
  // Cheap local gate inside shouldAutoPush prevents push storms; network
  // work only happens when a real value change is due.
  void runSyncCheck('cookie-change');
});

chrome.runtime.onMessage.addListener((msg, _sender, sendResponse) => {
  if (!msg || typeof msg.type !== 'string') return false;
  switch (msg.type) {
    case 'get-state':
      handleGetState().then(sendResponse);
      return true;
    case 'save-config':
      handleSaveConfig(msg.payload).then(sendResponse);
      return true;
    case 'sync-now':
      runSyncCheck('manual', { force: true }).then(sendResponse);
      return true;
    case 'set-auto':
      handleSetAuto(msg.enabled).then(sendResponse);
      return true;
    default:
      return false;
  }
});