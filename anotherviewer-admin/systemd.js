// anotherviewer-admin / systemd.js
// systemd、journald 与宿主探测的封装。纯浏览器端 ES 模块，无外部依赖。
// 所有命令经 window.cockpit.spawn 执行；写/特权操作一律加 sudo -n 前缀（目标机 bob 为 wheel + NOPASSWD，已验证）。
// 读操作（systemctl show/cat/is-active、journalctl、/proc/*）无需 sudo。

export const UNIT = "anotherviewer-web";
export const DROPIN_DIR = "/etc/systemd/system/anotherviewer-web.service.d";
// 本模块生成的 drop-in（90-/91-/92- 前缀保证排序在既有 10-proxy.conf 之后，且不触碰 JAVA_TOOL_OPTIONS）
export const DROPIN_JVM = DROPIN_DIR + "/90-jvm.conf";
export const DROPIN_DATA = DROPIN_DIR + "/91-data-dir.conf";
export const DROPIN_USER = DROPIN_DIR + "/92-user.conf";
export const SHOW_CACHE_MS = 4500; // 规格 §7.5：systemctl 查询结果缓存 ≤5s

// ---------------------------------------------------------------- 基础

export function cockpitReady() {
    return !!(window.cockpit && typeof window.cockpit.spawn === "function");
}

export function errMsg(e) {
    if (e && e.message) return String(e.message);
    return String(e);
}

export function normalizeError(err) {
    if (err instanceof Error) return err;
    let msg;
    if (err && typeof err === "object") {
        msg = err.message || err.problem || JSON.stringify(err);
    } else {
        msg = String(err);
    }
    const e = new Error(msg);
    if (err && typeof err === "object" && err.detail !== undefined) e.detail = err.detail;
    return e;
}

// cockpit.spawn 包装：err:"message" 抑制错误弹窗（预期失败自行处理），promise 以字符串 stdout 兑现。
export function run(argv, opts) {
    if (!cockpitReady()) {
        return Promise.reject(new Error("cockpit.spawn 不可用：请通过 Cockpit 页面访问本模块"));
    }
    const options = Object.assign({ err: "message" }, opts || {});
    return new Promise((resolve, reject) => {
        let p;
        try {
            p = window.cockpit.spawn(argv, options);
        } catch (e) {
            reject(normalizeError(e));
            return;
        }
        if (!p || typeof p.then !== "function") {
            reject(new Error("cockpit.spawn 返回异常"));
            return;
        }
        p.then(
            (out) => resolve(out == null ? "" : String(out)),
            (err) => reject(normalizeError(err))
        );
    });
}

export function runPrivileged(argv) {
    return run(["sudo", "-n"].concat(argv));
}

// 命令的可读展示（用于确认框/操作记录）
export function cmdDisplay(argv) {
    return argv
        .map((t) => (/[\s'"\\]/.test(t) ? "'" + t.split("'").join("'\\''") + "'" : t))
        .join(" ");
}

// 单引号安全转义（仅用于必须走 sh -c 的场景）
function shellQuote(s) {
    return String(s).split("'").join("'\\''");
}

// ---------------------------------------------------------------- 命令行解析

// shell 风格分词（支持单/双引号与反斜杠转义），用于解析 ExecStart。
export function tokenizeCmdline(str) {
    const toks = [];
    let cur = "";
    let started = false;
    let q = null;
    const s = String(str == null ? "" : str);
    for (let i = 0; i < s.length; i++) {
        const c = s.charAt(i);
        if (q) {
            if (c === q) {
                q = null;
            } else if (q === '"' && c === "\\" && i + 1 < s.length && '"\\$`'.indexOf(s.charAt(i + 1)) >= 0) {
                cur += s.charAt(++i);
            } else {
                cur += c;
            }
            started = true;
            continue;
        }
        if (c === '"' || c === "'") {
            q = c;
            started = true;
            continue;
        }
        if (c === "\\" && i + 1 < s.length) {
            cur += s.charAt(++i);
            started = true;
            continue;
        }
        if (c === " " || c === "\t") {
            if (started) {
                toks.push(cur);
                cur = "";
                started = false;
            }
            continue;
        }
        cur += c;
        started = true;
    }
    if (started) toks.push(cur);
    return toks;
}

// 重新序列化 argv（仅对含特殊字符的 token 加引号）
export function quoteArg(t) {
    if (t === "") return "''";
    if (/^[A-Za-z0-9_@%+=:,./-]+$/.test(t)) return t;
    return '"' + t.replace(/["\\$`]/g, "\\$&") + '"';
}

// ---------------------------------------------------------------- 尺寸解析

const SIZE_MULT = {
    "": 1, b: 1, B: 1,
    k: 1024, K: 1024,
    m: 1024 * 1024, M: 1024 * 1024,
    g: 1024 * 1024 * 1024, G: 1024 * 1024 * 1024
};
const U64_MAX = 9223372036854775807;

// "512m"/"4g"/"1024"/"infinity" → 字节数；无法识别返回 null。
export function parseSizeToBytes(s) {
    if (s === null || s === undefined) return null;
    const str = String(s).trim();
    if (/^infinity$/i.test(str)) return Infinity;
    const m = str.match(/^(\d+(?:\.\d+)?)\s*([a-zA-Z]*)$/);
    if (!m) return null;
    const mult = SIZE_MULT[m[2]];
    if (mult === undefined) return null;
    const v = Math.round(parseFloat(m[1]) * mult);
    if (v >= U64_MAX) return Infinity; // systemd 的“无限”有时以 u64 最大值呈现
    return v;
}

// 紧凑显示："4g"/"512m"/"无限制"（用于写入 unit 的值与简要展示）
export function formatSizeShort(bytes) {
    if (bytes === null || bytes === undefined) return "—";
    if (bytes === Infinity) return "无限制";
    const g = 1024 * 1024 * 1024;
    const m = 1024 * 1024;
    if (bytes >= g && bytes % g === 0) return String(bytes / g) + "g";
    if (bytes >= m && bytes % m === 0) return String(bytes / m) + "m";
    if (bytes >= 1024 && bytes % 1024 === 0) return String(bytes / 1024) + "k";
    return String(bytes);
}

// 人类可读显示："3.0 GB"
export function humanBytes(bytes) {
    if (bytes === null || bytes === undefined) return "—";
    if (bytes === Infinity) return "无限制";
    const units = ["B", "KB", "MB", "GB", "TB"];
    let v = bytes;
    let i = 0;
    while (v >= 1024 && i < units.length - 1) {
        v /= 1024;
        i++;
    }
    let s;
    if (i === 0) s = String(Math.round(v));
    else if (v >= 100 || Number.isInteger(v)) s = String(Math.round(v));
    else s = v.toFixed(1);
    return s + " " + units[i];
}

// ---------------------------------------------------------------- systemctl 查询

const SHOW_PROPS = [
    "LoadState", "User", "Group", "MainPID", "ActiveState", "SubState",
    "ExecMainStatus", "ExecMainStartTimestamp", "ExecMainStartTimestampMonotonic",
    "MemoryCurrent", "MemoryHigh", "MemoryMax", "Environment",
    "WorkingDirectory", "FragmentPath"
];

let showCache = { at: 0, data: null, inflight: null };

// systemctl show（带 ≤5s 缓存与并发去重；opts.fresh 强制刷新）
export function showUnit(opts) {
    const o = opts || {};
    const now = Date.now();
    if (!o.fresh && showCache.data && now - showCache.at < SHOW_CACHE_MS) {
        return Promise.resolve(showCache.data);
    }
    if (!o.fresh && showCache.inflight) return showCache.inflight;
    const args = ["systemctl", "show", UNIT];
    for (const p of SHOW_PROPS) args.push("-p", p);
    const p = run(args).then(
        (text) => {
            const data = parseShowOutput(text);
            showCache = { at: Date.now(), data: data, inflight: null };
            return data;
        },
        (err) => {
            showCache.inflight = null;
            throw err;
        }
    );
    if (!o.fresh) showCache.inflight = p;
    return p;
}

export function parseShowOutput(text) {
    const out = {};
    for (const line of String(text == null ? "" : text).split("\n")) {
        const idx = line.indexOf("=");
        if (idx <= 0) continue;
        out[line.slice(0, idx)] = line.slice(idx + 1);
    }
    return out;
}

// 解析 `systemctl show -p Environment` 的值（带引号感知的分词）→ {KEY: VALUE}
export function parseEnvironment(raw) {
    const map = {};
    const toks = tokenizeCmdline(String(raw == null ? "" : raw));
    for (const t of toks) {
        const idx = t.indexOf("=");
        if (idx <= 0) continue;
        map[t.slice(0, idx)] = t.slice(idx + 1);
    }
    return map;
}

let catCache = { at: 0, data: null, inflight: null };

// systemctl cat（带缓存；失败不抛出——单元不存在时由调用方按 LoadState 处理）
export function catUnit(opts) {
    const o = opts || {};
    const now = Date.now();
    if (!o.fresh && catCache.data && now - catCache.at < SHOW_CACHE_MS) {
        return Promise.resolve(catCache.data);
    }
    if (!o.fresh && catCache.inflight) return catCache.inflight;
    const p = run(["systemctl", "cat", UNIT]).then(
        (text) => {
            const data = parseUnitCat(text);
            catCache = { at: Date.now(), data: data, inflight: null };
            return data;
        },
        (err) => {
            const data = { ok: false, error: errMsg(err), execStart: null, tokens: [], files: [] };
            catCache = { at: Date.now(), data: data, inflight: null };
            return data;
        }
    );
    if (!o.fresh) catCache.inflight = p;
    return p;
}

// 解析 `systemctl cat` 输出：合并反斜杠续行，按“最后赋值生效、空值重置”语义提取有效 ExecStart。
export function parseUnitCat(text) {
    const rawLines = String(text == null ? "" : text).split(/\r?\n/);
    const joined = [];
    for (let i = 0; i < rawLines.length; i++) {
        let cur = rawLines[i];
        while (cur.endsWith("\\")) {
            cur = cur.slice(0, -1);
            if (i + 1 < rawLines.length) {
                i++;
                cur += rawLines[i].replace(/^\s+/, "");
            } else {
                break;
            }
        }
        joined.push(cur);
    }
    let execStart = null;
    const files = [];
    for (const line of joined) {
        const t = line.trim();
        if (!t || t.startsWith("#") || t.startsWith(";")) continue;
        if (/^#\s+\//.test(line)) { /* 注释行不会到这里，保留占位 */ }
        if (t.startsWith("[")) continue; // 段头
        const m = t.match(/^ExecStart=(.*)$/);
        if (m) {
            const v = m[1].trim();
            if (v === "") {
                execStart = null; // 空 ExecStart= 重置列表（systemd 语义）
            } else if (execStart === null) {
                execStart = v;
            } else {
                execStart = execStart + " " + v; // 多次非空赋值按列表追加处理
            }
        }
    }
    for (const line of joined) {
        const fm = line.trim().match(/^#\s+(\/\S+\.service(?:\.d\/\S+)?)\s*$/);
        if (fm && files.indexOf(fm[1]) < 0) files.push(fm[1]);
    }
    return {
        ok: true,
        execStart: execStart,
        tokens: execStart ? tokenizeCmdline(execStart) : [],
        files: files
    };
}

// 从 ExecStart token 列表提取 JVM/端口/数据目录/jar 信息
export function extractExecInfo(tokens) {
    const info = { xms: null, xmx: null, port: null, dataDir: null, jar: null };
    const toks = tokens || [];
    for (let i = 0; i < toks.length; i++) {
        const t = toks[i];
        let m;
        if ((m = t.match(/^-Xms(.+)$/))) info.xms = m[1];
        else if (t === "-Xms" && i + 1 < toks.length) info.xms = toks[++i];
        else if ((m = t.match(/^-Xmx(.+)$/))) info.xmx = m[1];
        else if (t === "-Xmx" && i + 1 < toks.length) info.xmx = toks[++i];
        else if ((m = t.match(/^--server\.port=(.+)$/))) info.port = m[1];
        else if ((m = t.match(/^--data-dir=(.+)$/))) info.dataDir = m[1];
        else if ((m = t.match(/^--anotherviewer\.data-dir=(.+)$/))) info.dataDir = m[1];
        if (t === "-jar" && i + 1 < toks.length && !info.jar) info.jar = toks[i + 1];
    }
    if (!info.jar) {
        for (const t of toks) {
            if (t.endsWith(".jar")) {
                info.jar = t;
                break;
            }
        }
    }
    return info;
}

// systemctl is-active（经 sh -c 吞掉非零退出码，取 stdout 文本）
export function isActiveState() {
    return run(["sh", "-c", "systemctl is-active " + UNIT + " 2>/dev/null || true"]).then(
        (out) => {
            const t = String(out).trim();
            return { text: t, active: t === "active" };
        },
        () => ({ text: "unknown", active: false })
    );
}

// ---------------------------------------------------------------- 宿主探测

let memCache = { at: 0, data: null };

export function hostMeminfo() {
    if (memCache.data && Date.now() - memCache.at < 60000) return Promise.resolve(memCache.data);
    return run(["cat", "/proc/meminfo"]).then(
        (text) => {
            const grab = (key) => {
                const m = String(text).match(new RegExp("^" + key + ":\\s+(\\d+)\\s*kB", "m"));
                return m ? parseInt(m[1], 10) * 1024 : null;
            };
            memCache.data = {
                memTotal: grab("MemTotal"),
                memFree: grab("MemFree"),
                memAvailable: grab("MemAvailable")
            };
            memCache.at = Date.now();
            return memCache.data;
        },
        () => ({ memTotal: null, memFree: null, memAvailable: null })
    );
}

let bootEpoch = null;

// 由 /proc/uptime 推算开机时刻（epoch ms），用于把 ExecMainStartTimestampMonotonic 换算为运行时长。
export function bootEpochMs() {
    if (bootEpoch) return Promise.resolve(bootEpoch);
    return run(["cat", "/proc/uptime"]).then((t) => {
        const up = parseFloat(String(t).split(/\s+/)[0]);
        if (!Number.isFinite(up)) throw new Error("无法解析 /proc/uptime");
        bootEpoch = Date.now() - up * 1000;
        return bootEpoch;
    });
}

// 用户/组存在性检查（带缓存）
const idCache = new Map();
export function idCheck(user) {
    if (!user) return Promise.resolve({ exists: false, error: "用户名为空" });
    if (idCache.has(user)) return Promise.resolve(idCache.get(user));
    const p = run(["id", user]).then(
        (out) => {
            const text = String(out).trim();
            const uidM = text.match(/uid=(\d+)/);
            const gidM = text.match(/gid=(\d+)/);
            const parens = text.match(/\(([^)]*)\)/g) || [];
            const r = {
                exists: true,
                uid: uidM ? parseInt(uidM[1], 10) : null,
                gid: gidM ? parseInt(gidM[1], 10) : null,
                name: parens.length > 0 ? parens[0].slice(1, -1) : user,
                primaryGroup: parens.length > 1 ? parens[1].slice(1, -1) : null,
                text: text
            };
            idCache.set(user, r);
            return r;
        },
        (err) => {
            const r = { exists: false, error: errMsg(err) };
            idCache.set(user, r);
            return r;
        }
    );
    return p;
}

const grpCache = new Map();
export function groupCheck(group) {
    if (!group) return Promise.resolve({ exists: false, error: "组名为空" });
    if (grpCache.has(group)) return Promise.resolve(grpCache.get(group));
    const p = run(["getent", "group", group]).then(
        (out) => {
            const r = { exists: true, text: String(out).trim() };
            grpCache.set(group, r);
            return r;
        },
        (err) => {
            const r = { exists: false, error: errMsg(err) };
            grpCache.set(group, r);
            return r;
        }
    );
    return p;
}

// 以指定用户身份探测路径访问性（r/x/d）；探测本身失败返回 null（区别于 yes/no）
export function probeAccessAs(user, path, mode) {
    const flag = mode === "x" ? "-x" : mode === "d" ? "-d" : "-r";
    const script = "test " + flag + " '" + shellQuote(path) + "' && echo yes || echo no";
    return run(["sudo", "-n", "-u", user, "sh", "-c", script]).then(
        (out) => String(out).trim() === "yes",
        () => null
    );
}

export function existsDir(path) {
    if (!path) return Promise.resolve(false);
    const script = "test -d '" + shellQuote(path) + "' && echo yes || echo no";
    return run(["sh", "-c", script]).then(
        (out) => String(out).trim() === "yes",
        () => false
    );
}

// ---------------------------------------------------------------- 文件读写（root）

// 读取文件（失败返回 null，例如文件不存在或不可读）
export function readRootFile(path) {
    return run(["cat", path]).then(
        (t) => t,
        () => null
    );
}

export function utf8ToBase64(str) {
    const bytes = new TextEncoder().encode(str);
    let bin = "";
    const CHUNK = 0x8000;
    for (let i = 0; i < bytes.length; i += CHUNK) {
        bin += String.fromCharCode.apply(null, Array.from(bytes.subarray(i, i + CHUNK)));
    }
    return btoa(bin);
}

// 以 root 写文件：sudo -n bash -c，内容经 base64 传输（避免任何引号/转义问题），并保证目录存在。
export function writeRootFile(path, content) {
    const slash = path.lastIndexOf("/");
    const dir = slash > 0 ? path.slice(0, slash) : ".";
    const b64 = utf8ToBase64(content);
    const script =
        "umask 022 && mkdir -p '" + shellQuote(dir) +
        "' && printf '%s' '" + b64 +
        "' | base64 -d > '" + shellQuote(path) + "'";
    return run(["sudo", "-n", "bash", "-c", script]);
}

// ---------------------------------------------------------------- journal

export function journalTailText(n, extraArgs) {
    const args = ["journalctl", "-u", UNIT, "--no-pager", "-n", String(n)];
    if (extraArgs) args.push.apply(args, extraArgs);
    return run(args);
}

// 解析一行 journalctl -o json 输出：
// 外层为 journal 条目 JSON；MESSAGE 字段可能是 logstash-logback-encoder 的 JSON
// （{@timestamp, level, logger, message, traceId, thread, event}），解析失败则降级为原文。
export function parseJournalLine(line) {
    const raw = String(line);
    const entry = {
        ts: null, level: null, text: raw, raw: raw,
        logger: null, event: null, traceId: null, thread: null,
        structured: null, journal: null
    };
    let outer = null;
    try {
        outer = JSON.parse(raw);
    } catch (e) {
        return entry;
    }
    if (!outer || typeof outer !== "object") return entry;
    entry.journal = outer;
    if (outer.__REALTIME_TIMESTAMP) {
        const us = Number(outer.__REALTIME_TIMESTAMP);
        if (Number.isFinite(us)) entry.ts = us / 1000; // μs → ms
    }
    const msg = typeof outer.MESSAGE === "string" ? outer.MESSAGE : "";
    if (msg) {
        entry.raw = msg;
        entry.text = msg;
    }
    try {
        const j = JSON.parse(msg);
        if (j && typeof j === "object" && !Array.isArray(j)) {
            entry.structured = j;
            if (j.level !== undefined && j.level !== null) entry.level = String(j.level).toUpperCase();
            if (j.message !== undefined && j.message !== null) entry.text = String(j.message);
            if (j.logger) entry.logger = String(j.logger);
            if (j.event) entry.event = String(j.event);
            if (j.traceId) entry.traceId = String(j.traceId);
            if (j.thread) entry.thread = String(j.thread);
            if (j["@timestamp"]) {
                const t = Date.parse(j["@timestamp"]);
                if (Number.isFinite(t)) entry.ts = t;
            }
        }
    } catch (e) {
        /* MESSAGE 非 JSON（json-enabled=false 等）：保留原文显示 */
    }
    return entry;
}

export function journalTailParsed(n, extraArgs) {
    return journalTailText(n, extraArgs).then(
        (text) => String(text).split("\n").filter((l) => l.trim() !== "").map(parseJournalLine),
        () => []
    );
}

// ---------------------------------------------------------------- 状态合并（规格 §5.5 三源）

// show（ActiveState/SubState/MainPID）+ is-active + 应用 health → running/starting/degraded/stopped/failed/restarting
export function computeState(show, activeText, health) {
    const load = show ? show.LoadState : "";
    if (load && load !== "loaded" && load !== "reloaded" && load !== "merged") {
        return {
            key: "not-installed", label: "服务未安装", cls: "badge-gray",
            hint: "systemd 单元 " + UNIT + " 不存在（LoadState=" + load + "）"
        };
    }
    const active = show ? show.ActiveState : "";
    const sub = show ? show.SubState : "";
    if (active === "failed") {
        return {
            key: "failed", label: "失败", cls: "badge-red",
            hint: "systemd 状态：failed" + (show && show.ExecMainStatus ? "（退出码 " + show.ExecMainStatus + "）" : "")
        };
    }
    if (active === "activating") return { key: "starting", label: "启动中", cls: "badge-yellow" };
    if (active === "deactivating") return { key: "stopping", label: "停止中", cls: "badge-yellow" };
    if (active === "active") {
        if (sub === "running" || !sub) {
            if (!health || health.unavailable) {
                if (health && health.reason === "auth") {
                    return { key: "running", label: "运行中", cls: "badge-green", hint: "应用已启用认证，指标不可用" };
                }
                if (health && health.reason === "nocurl") {
                    return { key: "running", label: "运行中", cls: "badge-green", hint: "宿主机缺少 curl，未探测应用健康（仅 systemd 状态）" };
                }
                return {
                    key: "running-noapp", label: "运行中（应用无响应）", cls: "badge-yellow",
                    hint: "systemd 显示运行中，但应用 HTTP 接口无响应（规格 §5.5：降级为 systemd 单一状态源）"
                };
            }
            if (health.status === "DEGRADED") {
                return { key: "degraded", label: "降级", cls: "badge-yellow", hint: "应用健康状态：DEGRADED" };
            }
            return { key: "running", label: "运行中", cls: "badge-green" };
        }
        if (sub === "auto-restart") return { key: "restarting", label: "重启中", cls: "badge-yellow" };
        return { key: "starting", label: "启动中（" + sub + "）", cls: "badge-yellow" };
    }
    if (active === "inactive" || active === "") {
        return { key: "stopped", label: "已停止", cls: "badge-gray" };
    }
    return { key: "unknown", label: active || "未知", cls: "badge-gray" };
}

// ---------------------------------------------------------------- 行级 diff（LCS，用于确认框）

export function diffLines(aText, bText) {
    const a = String(aText == null ? "" : aText).split("\n");
    const b = String(bText == null ? "" : bText).split("\n");
    const n = a.length;
    const m = b.length;
    const dp = [];
    for (let i = 0; i <= n; i++) dp.push(new Array(m + 1).fill(0));
    for (let i = n - 1; i >= 0; i--) {
        for (let j = m - 1; j >= 0; j--) {
            dp[i][j] = a[i] === b[j] ? dp[i + 1][j + 1] + 1 : Math.max(dp[i + 1][j], dp[i][j + 1]);
        }
    }
    const out = [];
    let i = 0;
    let j = 0;
    while (i < n && j < m) {
        if (a[i] === b[j]) {
            out.push({ t: " ", s: a[i] });
            i++;
            j++;
        } else if (dp[i + 1][j] >= dp[i][j + 1]) {
            out.push({ t: "-", s: a[i] });
            i++;
        } else {
            out.push({ t: "+", s: b[j] });
            j++;
        }
    }
    while (i < n) out.push({ t: "-", s: a[i++] });
    while (j < m) out.push({ t: "+", s: b[j++] });
    return out;
}

// ---------------------------------------------------------------- 时间戳与 drop-in 生成

export function genTimestamp(d) {
    const t = d || new Date();
    const p = (x) => String(x).padStart(2, "0");
    return t.getFullYear() + "-" + p(t.getMonth() + 1) + "-" + p(t.getDate()) + " " +
        p(t.getHours()) + ":" + p(t.getMinutes()) + ":" + p(t.getSeconds());
}

// 导出文件名用紧凑时间戳：20261226120000
export function stampCompact(d) {
    const t = d || new Date();
    const p = (x) => String(x).padStart(2, "0");
    return "" + t.getFullYear() + p(t.getMonth() + 1) + p(t.getDate()) +
        p(t.getHours()) + p(t.getMinutes()) + p(t.getSeconds());
}

// 90-jvm.conf：ExecStart 整行重写（先行空 ExecStart= 重置），仅在需要时附 MemoryHigh/MemoryMax。
// 注意：绝不追加；完整保留原命令的所有参数（由调用方提供重写后的完整命令行）。
export function buildJvmDropin(execLine, caps, note) {
    const lines = [];
    lines.push("# 由 anotherviewer-admin (Cockpit) 生成于 " + genTimestamp());
    if (note) lines.push("# " + note);
    lines.push("[Service]");
    lines.push("ExecStart=");
    lines.push("ExecStart=" + execLine);
    if (caps) {
        lines.push("MemoryHigh=" + formatSizeShort(caps.high));
        lines.push("MemoryMax=" + formatSizeShort(caps.max));
    }
    return lines.join("\n") + "\n";
}

// 91-data-dir.conf：Environment 按变量名覆盖 + ReadWritePaths 追加合并（ProtectSystem=strict 必须放行新目录）
export function buildDataDirDropin(dirPath, note) {
    const lines = [];
    lines.push("# 由 anotherviewer-admin (Cockpit) 生成于 " + genTimestamp());
    if (note) lines.push("# " + note);
    lines.push("[Service]");
    lines.push("Environment=ANOTHERVIEWER_DATA_DIR=" + dirPath);
    lines.push("ReadWritePaths=" + dirPath);
    return lines.join("\n") + "\n";
}

// 92-user.conf：服务运行身份
export function buildUserDropin(user, group, note) {
    const lines = [];
    lines.push("# 由 anotherviewer-admin (Cockpit) 生成于 " + genTimestamp());
    if (note) lines.push("# " + note);
    lines.push("[Service]");
    lines.push("User=" + user);
    lines.push("Group=" + group);
    return lines.join("\n") + "\n";
}
