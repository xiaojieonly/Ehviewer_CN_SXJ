// api.js — AnotherViewer Cockpit 管理插件：应用 HTTP API 客户端
//
// 设计要点：
// 1. 所有请求经宿主机 curl 以 cockpit.spawn 发起（argv 传参、无 shell、无注入面）。
// 2. 服务器地址与认证令牌均为运行时配置，绝不写入模块代码：
//    - 默认地址 http://127.0.0.1:<port>，端口来自 systemd ExecStart --server.port
//      或环境变量 SERVER_PORT（见 app.js 的 setPort）。
//    - 用户可在「应用设置」卡片中覆盖为完整地址（保存在浏览器 localStorage）。
//    - 令牌保存在浏览器 localStorage（键 av-admin-token），不落盘到仓库。
// 3. 令牌经 curl argv 传递，本机 ps 可见（仅本机用户可观察）；自托管场景可接受。
//    页面上展示的命令一律打码为 Bearer ***。

const DEFAULT_PORT = 8080;
const MARKER = "\n__AV_HTTP_STATUS_";
const LS_TOKEN = "av-admin-token";
const LS_SERVER = "av-admin-server";

let appPort = DEFAULT_PORT;
let portSource = "default";
let serverOverride = null; // 完整地址覆盖，如 http://192.168.1.10:8081

// ---- 端口（由 app.js 从 systemd 单元解析后注入） ----

export function setPort(port, source) {
  const p = parseInt(port, 10);
  if (!Number.isFinite(p) || p < 1 || p > 65535) return false;
  appPort = p;
  portSource = source || "default";
  return true;
}

export function getPort() {
  return { port: appPort, source: portSource };
}

// ---- 服务器地址（运行时可覆盖） ----

export function getServerBase() {
  if (serverOverride) return serverOverride.replace(/\/+$/, "");
  return "http://127.0.0.1:" + appPort;
}

export function setServerBase(url) {
  const s = String(url || "").trim();
  if (!s) {
    serverOverride = null;
    try { localStorage.removeItem(LS_SERVER); } catch (e) { /* 隐私模式等 */ }
    return true;
  }
  if (!/^https?:\/\/[^\s"'<>]+$/i.test(s)) return false;
  serverOverride = s;
  try { localStorage.setItem(LS_SERVER, s); } catch (e) { /* 忽略 */ }
  return true;
}

export function restoreServerBase() {
  try {
    const s = localStorage.getItem(LS_SERVER);
    if (s) serverOverride = s;
  } catch (e) { /* 忽略 */ }
}

// ---- 令牌持久化（仅浏览器 localStorage） ----

export function getToken() {
  try { return localStorage.getItem(LS_TOKEN) || ""; } catch (e) { return ""; }
}

export function setToken(t) {
  try {
    if (t) localStorage.setItem(LS_TOKEN, t);
    else localStorage.removeItem(LS_TOKEN);
  } catch (e) { /* 忽略 */ }
}

export function clearToken() { setToken(""); }

// ---- 底层：curl 请求 ----

async function run(args) {
  if (!window.cockpit || typeof window.cockpit.spawn !== "function") {
    throw new Error("cockpit.spawn 不可用：请通过 Cockpit 管理界面访问本页面。");
  }
  const job = window.cockpit.spawn(args, { err: "message" });
  return await job;
}

function describeNetError(r) {
  if (r.reason === "nocurl") return "宿主机缺少 curl，无法发起请求。";
  if (r.reason === "down") return "应用无响应（连接被拒绝或超时）。";
  if (r.reason === "parse") return "接口响应不是有效 JSON。";
  return r.error || "请求失败（" + (r.reason || "未知错误") + "）。";
}

/**
 * httpJson(path, timeoutSec, opts)
 * opts: { method, token, body } — body 为字符串或对象（对象时 JSON.stringify）。
 * 返回：
 *   { ok:true, status, data }                     — 2xx 且 JSON 可解析
 *   { ok:false, reason:"auth", status, body }     — 401/403
 *   { ok:false, reason:"http", status, body }     — 其他非 2xx
 *   { ok:false, reason:"parse"|"down"|"nocurl"|"error", ... }
 */
async function httpJson(path, timeoutSec = 5, opts = {}) {
  const method = opts.method || "GET";
  const url = getServerBase() + path;
  const t = Math.max(1, Number(timeoutSec) || 5);
  const args = ["curl", "-s", "--max-time", String(t), "-X", method];
  if (opts.token) args.push("-H", "Authorization: Bearer " + opts.token);
  if (opts.body !== undefined && opts.body !== null) {
    args.push("-H", "Content-Type: application/json",
      "--data-binary", typeof opts.body === "string" ? opts.body : JSON.stringify(opts.body));
  }
  args.push("-w", MARKER + "%{http_code}", "--", url);

  let out;
  try {
    out = await run(args);
  } catch (e) {
    const msg = (e && e.message) || String(e);
    let reason = "error";
    if (/Failed to execute|not found|ENOENT/i.test(msg)) reason = "nocurl";
    else if (/refused|connect|timed?\s?out|Connection/i.test(msg)) reason = "down";
    return { ok: false, reason, error: msg };
  }

  const idx = out.lastIndexOf(MARKER);
  const body = idx >= 0 ? out.slice(0, idx) : out;
  const codeStr = idx >= 0 ? out.slice(idx + MARKER.length).trim() : "";
  const status = parseInt(codeStr, 10) || 0;
  if (status < 200 || status >= 300) {
    return {
      ok: false,
      reason: (status === 401 || status === 403) ? "auth" : "http",
      status,
      body: body.slice(0, 300),
    };
  }
  try {
    const trimmed = body.trim();
    return { ok: true, status, data: trimmed === "" ? null : JSON.parse(trimmed) };
  } catch (e) {
    return { ok: false, reason: "parse", status, body: body.slice(0, 300) };
  }
}

// ---- 只读探测（无需令牌；启用认证时按规格 §4 优雅降级） ----

export async function getHealth() {
  const r = await httpJson("/api/v1/health", 5);
  if (!r.ok) return { unavailable: true, reason: r.reason, error: r.error, status: r.status };
  const d = r.data || {};
  return {
    unavailable: false,
    status: String(d.status || "").toUpperCase(),
    version: d.version,
    uptimeMs: d.uptimeMs,
    components: d.components,
  };
}

export function healthDbPath(h) {
  try {
    const db = (h && h.components && h.components.database) || null;
    if (!db) return null;
    return (db.details && db.details.path) || db.path || null;
  } catch (e) { return null; }
}

export async function getDashboard() {
  const r = await httpJson("/api/v1/metrics/dashboard", 5);
  if (!r.ok) return { unavailable: true, reason: r.reason, error: r.error, status: r.status };
  return { unavailable: false, data: r.data };
}

export async function getMetrics() {
  const r = await httpJson("/api/v1/metrics", 5);
  if (!r.ok) return { unavailable: true, reason: r.reason, error: r.error, status: r.status };
  return { unavailable: false, data: r.data };
}

// ---- 认证登录（POST /api/v1/auth/login） ----
// 成功：200 {success:true, token, username}；凭据错误：400 {success:false,message}；
// 触发限流锁定：429（message 为锁定提示）。

export async function login(username, password) {
  const body = { username: String(username || ""), password: String(password || "") };
  const r = await httpJson("/api/v1/auth/login", 8, { method: "POST", body });
  if (r.ok) {
    const d = r.data || {};
    if (d.success && d.token) {
      return { ok: true, token: d.token, username: d.username || username };
    }
    return { ok: false, reason: "auth", message: d.message || "登录失败：响应中未包含令牌。" };
  }
  if (r.reason === "http") {
    let msg = "";
    try { msg = (JSON.parse(r.body) || {}).message || ""; } catch (e) { /* 忽略 */ }
    return {
      ok: false,
      reason: r.status === 429 ? "locked" : "auth",
      status: r.status,
      message: msg || "登录请求失败（HTTP " + r.status + "）。",
    };
  }
  return { ok: false, reason: r.reason, message: describeNetError(r) };
}

// ---- 应用设置（GET/PUT /api/v1/settings，Bearer 令牌） ----

export async function getSettings(token) {
  const r = await httpJson("/api/v1/settings", 6, { token });
  if (!r.ok) {
    return { ok: false, reason: r.reason, status: r.status, message: describeNetError(r) };
  }
  return { ok: true, data: r.data || {} };
}

/**
 * putSettings(token, body) — body 为「仅包含变更项」的嵌套对象，
 * 服务端按部分更新语义合并（规格 §9 覆盖项：应用内配置管理）。
 */
export async function putSettings(token, body) {
  const r = await httpJson("/api/v1/settings", 8, {
    method: "PUT",
    token,
    body: JSON.stringify(body),
  });
  if (r.ok) return { ok: true, data: r.data };
  if (r.reason === "http" && (r.status === 400 || r.status === 422)) {
    let msg = "";
    try { msg = (JSON.parse(r.body) || {}).message || ""; } catch (e) { /* 忽略 */ }
    return { ok: false, reason: "rejected", status: r.status, message: msg || "服务端拒绝了本次设置（HTTP " + r.status + "）。" };
  }
  if (r.reason === "auth") {
    return { ok: false, reason: "auth", status: r.status, message: "令牌已失效或无权限（HTTP " + r.status + "），请重新登录。" };
  }
  return { ok: false, reason: r.reason, message: describeNetError(r) };
}

// ---- 展示辅助 ----

export function settingsUrl() {
  return getServerBase() + "/api/v1/settings";
}

/** 展示用 PUT 命令（令牌打码；真实令牌经 argv 传递，不回显）。 */
export function displayPutCommand(body) {
  const json = JSON.stringify(body);
  return "curl -s -X PUT -H 'Content-Type: application/json' " +
    "-H 'Authorization: Bearer ***' --data-binary '" + json + "' '" + settingsUrl() + "'";
}