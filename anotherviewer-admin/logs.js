// logs.js — AnotherViewer 日志页（规格 §5.4）
// 数据源：journald 只读（journalctl -u anotherviewer-web）。绝不读取 /var/log 或应用日志文件。
// 简单模式：前端缓冲区过滤（关键字/事件名/级别）；查询模式：journalctl --since/--until/-p/-n 服务端过滤 + 前端过滤。

import { UNIT, run, errMsg, parseJournalLine, journalTailParsed, stampCompact, cockpitReady } from "./systemd.js";

const $ = (id) => document.getElementById(id);
const MAX_BUFFER = 5000;   // 缓冲区上限（行）
const LIVE_TAIL = 200;     // 实时跟随启动时先回填的最近行数
const MAX_QUERY_LINES = 5000;

const state = {
    mode: "live",          // "live" | "query"
    job: null,             // 当前 cockpit.spawn 流作业
    stopByUser: false,
    streaming: false,
    buf: "",               // 流式半行缓冲
    entries: [],           // 解析后的条目缓冲（含被过滤掉的，导出用）
    nearBottom: true,
};

// ---------------------------------------------------------------- DOM 辅助

function el(tag, attrs, children) {
    const n = document.createElement(tag);
    for (const [k, v] of Object.entries(attrs || {})) {
        if (k === "class") n.className = v;
        else if (k === "text") n.textContent = v;
        else n.setAttribute(k, v);
    }
    for (const c of children || []) {
        n.appendChild(typeof c === "string" ? document.createTextNode(c) : c);
    }
    return n;
}

function pad2(x) { return String(x).padStart(2, "0"); }

function fmtTime(ms) {
    if (!ms) return "";
    const t = new Date(ms);
    return pad2(t.getHours()) + ":" + pad2(t.getMinutes()) + ":" + pad2(t.getSeconds()) +
        "." + String(t.getMilliseconds()).padStart(3, "0");
}

function setStatus(text, isError) {
    $("log-status-text").textContent = text || "";
    const e = $("log-status-error");
    e.textContent = isError ? String(isError) : "";
}

function updateCount() {
    const shown = $("log-view").childElementCount;
    $("log-count").textContent = "缓冲区 " + state.entries.length + " 行 · 显示 " + shown + " 行";
}

// ---------------------------------------------------------------- 过滤

function levelEnabled(e) {
    const raw = e.level ? String(e.level).toUpperCase() : "";
    if (!raw || raw === "NONE") return true; // 无级别行始终显示
    // 级别别名归一：WARNING→WARN、TRACE→DEBUG、FATAL→ERROR（复选框仅覆盖 ERROR/WARN/INFO/DEBUG）
    const alias = { WARNING: "WARN", TRACE: "DEBUG", FATAL: "ERROR" };
    const box = $("chk-" + (alias[raw] || raw));
    return box ? box.checked : true; // 未知级别默认显示
}

function matchesKeyword(e) {
    const kw = $("log-keyword").value.trim().toLowerCase();
    if (!kw) return true;
    const hay = (e.text + " " + (e.logger || "") + " " + (e.event || "")).toLowerCase();
    return hay.includes(kw);
}

function matchesEvent(e) {
    const ev = $("log-event").value.trim().toLowerCase();
    if (!ev) return true;
    return String(e.event || "").toLowerCase().includes(ev);
}

function passes(e) { return levelEnabled(e) && matchesKeyword(e) && matchesEvent(e); }

// ---------------------------------------------------------------- 渲染

function renderEntry(e) {
    const div = el("div", { class: "log-line" });
    div.appendChild(el("span", { class: "ll-time", text: fmtTime(e.ts) }));
    const lvl = e.level ? String(e.level).toUpperCase() : "";
    div.appendChild(el("span", {
        class: "ll-lvl lvl-" + (lvl || "none"),
        text: lvl || "—",
    }));
    if (e.logger) div.appendChild(el("span", { class: "ll-logger", text: e.logger }));
    div.appendChild(el("span", { class: "ll-msg", text: e.text || "" }));
    const extras = [];
    if (e.event) extras.push("event=" + e.event);
    if (e.traceId) extras.push("traceId=" + e.traceId);
    if (e.thread) extras.push("thread=" + e.thread);
    if (e.raw && e.raw !== e.text) extras.push("raw=" + String(e.raw).slice(0, 500));
    if (extras.length) div.appendChild(el("span", { class: "ll-extra", text: extras.join(" · ") }));
    div.addEventListener("click", () => div.classList.toggle("expanded"));
    return div;
}

function appendEntry(e) {
    if (!passes(e)) return;
    const view = $("log-view");
    const stick = state.nearBottom && $("chk-autoscroll").checked;
    view.appendChild(renderEntry(e));
    while (view.childElementCount > MAX_BUFFER) view.removeChild(view.firstChild);
    if (stick) view.scrollTop = view.scrollHeight;
    updateCount();
}

function rerenderAll() {
    const view = $("log-view");
    view.textContent = "";
    for (const e of state.entries) {
        if (passes(e)) view.appendChild(renderEntry(e));
    }
    while (view.childElementCount > MAX_BUFFER) view.removeChild(view.firstChild);
    updateCount();
}

function pushEntries(list) {
    for (const e of list) {
        state.entries.push(e);
        appendEntry(e);
    }
    while (state.entries.length > MAX_BUFFER) state.entries.shift();
}

// ---------------------------------------------------------------- 实时跟随（cockpit.spawn stream）

// 流式 UTF-8 解码器：cockpit stream 块可能为二进制，且多字节字符可能跨块截断
let logDecoder = new TextDecoder("utf-8");

function feedChunk(s) {
    // stream 回调可能收到数组、Uint8Array 或不完整半行；统一解码并做行缓冲。
    if (Array.isArray(s)) { for (const x of s) feedChunk(x); return; }
    if (s instanceof Uint8Array || s instanceof ArrayBuffer) {
        try { s = logDecoder.decode(s, { stream: true }); } catch (e) { s = String(s); }
    }
    state.buf += String(s);
    const lines = state.buf.split("\n");
    state.buf = lines.pop() || "";
    const parsed = [];
    for (const l of lines) {
        if (l.trim() !== "") parsed.push(parseJournalLine(l));
    }
    if (parsed.length) pushEntries(parsed);
}

function stopLive(silent) {
    state.stopByUser = true;
    if (state.job) {
        try { if (typeof state.job.close === "function") state.job.close("cancelled"); } catch (e) { /* 忽略 */ }
        state.job = null;
    }
    state.streaming = false;
    state.stopByUser = false;
    if (!silent) {
        $("btn-live").textContent = "实时跟随";
        $("btn-live").classList.remove("active");
        setStatus("已暂停（缓冲区保留 " + state.entries.length + " 行）");
    }
}

function startLive() {
    if (state.streaming) return;
    if (!cockpitReady()) {
        setStatus("", "cockpit.spawn 不可用：请通过 Cockpit 管理界面（http://<主机>:9090/）访问日志页。");
        return;
    }
    stopLive(true);
    state.stopByUser = false;
    state.buf = "";
    logDecoder = new TextDecoder("utf-8"); // 重置解码器状态（避免上次流的残留半字符）
    // 缓冲区已有内容时不再回填（-n 0），避免与已有行重复；首次启动回填 LIVE_TAIL 行
    const tailN = state.entries.length ? 0 : LIVE_TAIL;
    const argv = ["journalctl", "-u", UNIT, "-f", "-o", "json", "-n", String(tailN)];
    let job;
    try {
        job = window.cockpit.spawn(argv, { batch: 8192, latency: 300, err: "message" });
    } catch (e) {
        setStatus("", "启动日志流失败：" + errMsg(e));
        return;
    }
    state.job = job;
    state.streaming = true;
    $("btn-live").textContent = "暂停跟随";
    $("btn-live").classList.add("active");
    setStatus("实时跟随中（journalctl -u " + UNIT + " -f -o json）…");

    const onFail = (err) => {
        state.streaming = false;
        if (!state.stopByUser) {
            $("btn-live").textContent = "实时跟随";
            $("btn-live").classList.remove("active");
            setStatus("日志流中断（可点击「实时跟随」重试）", errMsg(err));
        }
    };
    const onDone = () => {
        if (state.job === job) {
            state.streaming = false;
            state.job = null;
        }
    };
    // 兼容两种 cockpit job 接口：旧版 job.fail/job.always；新版 Promise 样 job.catch/finally
    try { job.stream((s) => { if (!state.stopByUser) feedChunk(s); }); } catch (e) { /* 老接口兜底 */ }
    if (job && typeof job.fail === "function" && typeof job.always === "function") {
        job.fail(onFail);
        job.always(onDone);
    } else if (job && typeof job.catch === "function") {
        job.catch(onFail);
        if (typeof job.finally === "function") job.finally(onDone);
        else job.then(onDone, onDone);
    }
}

// ---------------------------------------------------------------- 查询模式

async function runQuery() {
    const since = $("log-since").value.trim();
    const until = $("log-until").value.trim();
    const prio = $("log-priority").value;
    let n = parseInt($("log-lines").value, 10);
    if (!Number.isFinite(n) || n < 1) n = 500;
    if (n > MAX_QUERY_LINES) n = MAX_QUERY_LINES;

    if (!cockpitReady()) {
        setStatus("", "cockpit.spawn 不可用：请通过 Cockpit 管理界面访问日志页。");
        return;
    }

    if (state.streaming) stopLive(true);
    state.mode = "query";
    $("btn-live").classList.remove("active");
    $("btn-live").textContent = "实时跟随";
    setStatus("查询中（journalctl -u " + UNIT + " --no-pager -o json -n " + n +
        (since ? " --since '" + since + "'" : "") +
        (until ? " --until '" + until + "'" : "") +
        (prio !== "all" ? " -p " + prio : "") + "）…");

    const argv = ["journalctl", "-u", UNIT, "--no-pager", "-o", "json", "-n", String(n)];
    if (since) argv.push("--since", since);
    if (until) argv.push("--until", until);
    if (prio !== "all") argv.push("-p", prio);

    let text;
    try {
        text = await run(argv);
    } catch (e) {
        setStatus("查询失败", errMsg(e));
        return;
    }
    const list = String(text).split("\n").filter((l) => l.trim() !== "").map(parseJournalLine);
    state.entries = list;
    $("log-view").textContent = "";
    rerenderAll();
    setStatus("查询完成：命中 " + list.length + " 行（前端过滤后显示 " + $("log-view").childElementCount + " 行）");
}

// ---------------------------------------------------------------- 导出

function exportFile(kind) {
    const visible = state.entries.filter(passes);
    if (!visible.length) {
        setStatus("导出失败", "当前缓冲区中没有可导出的日志行。");
        return;
    }
    let content, mime, ext;
    if (kind === "jsonl") {
        content = visible.map((e) => JSON.stringify({
            ts: e.ts, level: e.level, logger: e.logger, event: e.event,
            traceId: e.traceId, thread: e.thread, text: e.text, raw: e.raw,
        })).join("\n") + "\n";
        mime = "application/x-ndjson";
        ext = "jsonl";
    } else {
        content = visible.map((e) => {
            const t = e.ts ? new Date(e.ts) : null;
            const ts = t ? genStamp(t) : "----/--/-- --:--:--";
            return ts + " [" + (e.level || "NONE") + "] " + (e.logger ? e.logger + ": " : "") + (e.text || "");
        }).join("\n") + "\n";
        mime = "text/plain";
        ext = "log";
    }
    const name = "anotherviewer-web-" + stampCompact(new Date()) + "." + ext;
    try {
        const blob = new Blob([content], { type: mime + ";charset=utf-8" });
        const a = document.createElement("a");
        a.href = URL.createObjectURL(blob);
        a.download = name;
        document.body.appendChild(a);
        a.click();
        setTimeout(() => { URL.revokeObjectURL(a.href); a.remove(); }, 1000);
        setStatus("已导出 " + name + "（" + visible.length + " 行）");
    } catch (e) {
        setStatus("导出失败", errMsg(e));
    }
}

function genStamp(t) {
    const p = (x) => String(x).padStart(2, "0");
    return t.getFullYear() + "-" + p(t.getMonth() + 1) + "-" + p(t.getDate()) + " " +
        p(t.getHours()) + ":" + p(t.getMinutes()) + ":" + p(t.getSeconds()) + "." +
        String(t.getMilliseconds()).padStart(3, "0");
}

// ---------------------------------------------------------------- 事件绑定与启动

function bind() {
    $("btn-live").addEventListener("click", () => {
        state.mode = "live";
        if (state.streaming) stopLive(false);
        else startLive();
    });
    $("btn-query").addEventListener("click", runQuery);
    $("btn-clear").addEventListener("click", () => {
        state.entries = [];
        $("log-view").textContent = "";
        updateCount();
        setStatus(state.streaming ? "实时跟随中（缓冲区已清空）" : "缓冲区已清空");
    });
    $("btn-export-log").addEventListener("click", () => exportFile("log"));
    $("btn-export-jsonl").addEventListener("click", () => exportFile("jsonl"));

    for (const id of ["chk-ERROR", "chk-WARN", "chk-INFO", "chk-DEBUG"]) {
        $(id).addEventListener("change", rerenderAll);
    }
    for (const id of ["log-keyword", "log-event"]) {
        $(id).addEventListener("input", rerenderAll);
    }

    const view = $("log-view");
    view.addEventListener("scroll", () => {
        state.nearBottom = view.scrollHeight - view.scrollTop - view.clientHeight < 60;
    });
}

async function boot() {
    bind();
    updateCount();
    if (!cockpitReady()) {
        setStatus("", "未检测到 cockpit.spawn：请通过 Cockpit 管理界面（http://<主机>:9090/）访问本页面；独立打开时日志功能不可用。");
        return;
    }
    // 先一次性回填最近 200 行，再进入实时跟随。
    try {
        const list = await journalTailParsed(LIVE_TAIL);
        if (list.length) pushEntries(list);
        setStatus("已回填最近 " + list.length + " 行，准备实时跟随…");
    } catch (e) {
        setStatus("回填失败", errMsg(e));
    }
    startLive();
}

boot();