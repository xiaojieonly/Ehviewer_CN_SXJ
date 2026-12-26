// anotherviewer-admin / app.js
// index.html 的逻辑：服务状态、控制（启动/停止/重启/强制终止）、内存(-Xmx)、数据目录、服务用户、只读快速指标、应用设置（GET/PUT /api/v1/settings）。
// 纯浏览器端 ES 模块；所有特权操作经 sudo -n；所有写操作先经确认框展示生成的 drop-in 内容与命令（规格 §7.1/§7.2）。

import {
    UNIT, DROPIN_JVM, DROPIN_DATA, DROPIN_USER,
    cockpitReady, errMsg, run, runPrivileged, cmdDisplay, quoteArg,
    parseSizeToBytes, formatSizeShort, humanBytes,
    showUnit, catUnit, extractExecInfo, parseEnvironment, isActiveState,
    hostMeminfo, bootEpochMs, idCheck, groupCheck, probeAccessAs, existsDir,
    readRootFile, writeRootFile, journalTailText, journalTailParsed,
    computeState, diffLines, genTimestamp,
    buildJvmDropin, buildDataDirDropin, buildUserDropin
} from "./systemd.js";
import {
    setPort, getPort, getHealth, healthDbPath, getDashboard,
    getServerBase, setServerBase, restoreServerBase,
    getToken, setToken, clearToken,
    login as apiLogin, getSettings, putSettings,
    settingsUrl, displayPutCommand
} from "./api.js";

// ---------------------------------------------------------------- DOM 助手

function $(id) {
    return document.getElementById(id);
}

function el(tag, attrs, children) {
    const node = document.createElement(tag);
    if (attrs) {
        for (const k of Object.keys(attrs)) {
            const v = attrs[k];
            if (v === null || v === undefined || v === false) continue;
            if (k === "class") node.className = v;
            else if (k === "text") node.textContent = String(v);
            else if (k.startsWith("data-")) node.setAttribute(k, v);
            else if (k in node) node[k] = v;
            else node.setAttribute(k, v);
        }
    }
    if (children) {
        for (const c of children) {
            if (c === null || c === undefined) continue;
            node.appendChild(typeof c === "string" ? document.createTextNode(c) : c);
        }
    }
    return node;
}

function sleep(ms) {
    return new Promise((r) => setTimeout(r, ms));
}

// ---------------------------------------------------------------- 全局状态

const state = {
    unitInfo: null,        // systemctl show 结果
    cat: { ok: false, execStart: null, tokens: [], files: [] },
    jvm: { xms: null, xmx: null, port: null, dataDir: null, jar: null },
    active: { text: "unknown", active: false },
    health: null,
    dash: null,
    mem: { memTotal: null, memFree: null, memAvailable: null },
    dd: { env: null, execDir: null, dbPath: null, authoritative: null },
    notInstalled: false,
    busy: false,
    startMs: null,
    startLabel: null,
    rsyncOk: null,         // null=未探测 true/false
    memFormTouched: false,
    userFormTouched: false,
    settings: { loaded: false, data: null, username: null }  // 应用设置卡片状态
};

let ddProbe = { path: null, result: null };

function probeOldDir(path) {
    if (!path) return Promise.resolve(false);
    if (ddProbe.path === path && ddProbe.result !== null) return Promise.resolve(ddProbe.result);
    return existsDir(path).then((ok) => {
        ddProbe = { path: path, result: ok };
        return ok;
    });
}

// ---------------------------------------------------------------- 提示与忙态

function banner(type, text) {
    const box = $("banner");
    box.textContent = "";
    box.className = "banner banner-" + type;
    box.appendChild(el("span", { text: text }));
    box.classList.remove("hidden");
}

function hideBanner() {
    $("banner").classList.add("hidden");
}

function formMsg(id, type, msg) {
    const box = $(id);
    box.textContent = "";
    box.className = "form-msg " + (type === "error" ? "msg-error" : "msg-info");
    box.appendChild(el("span", { text: msg }));
}

function clearFormMsg(id) {
    const box = $(id);
    box.textContent = "";
    box.className = "form-msg";
}

const WRITE_BTN_IDS = ["btn-start", "btn-stop", "btn-restart", "btn-kill9", "mem-submit", "dd-submit", "user-submit"];

function setBusy(busy) {
    state.busy = busy;
    for (const id of WRITE_BTN_IDS) {
        const b = $(id);
        if (b) b.disabled = busy;
    }
    if (!busy) renderStatus(); // 按当前状态恢复各按钮的可用条件
}

function setWriteEnabled(enabled) {
    const fsts = document.querySelectorAll("fieldset.cfg");
    for (const fs of fsts) fs.disabled = !enabled;
}

// ---------------------------------------------------------------- 启动与轮询

function boot() {
    let tries = 0;
    const tick = () => {
        if (cockpitReady()) {
            startApp();
            return;
        }
        tries++;
        if (tries >= 20) {
            banner("error", "未检测到 cockpit.spawn：请通过 Cockpit 管理界面（http://<主机>:9090/）访问本页面；独立打开时功能不可用。");
            for (const id of WRITE_BTN_IDS) {
                const b = $(id);
                if (b) b.disabled = true;
            }
            setWriteEnabled(false);
            return;
        }
        setTimeout(tick, 250);
    };
    tick();
}

function startApp() {
    bindEvents();
    refreshAll(true);
    setInterval(() => {
        if (!document.hidden && !state.busy) refreshAll(false);
    }, 5000);
    setInterval(tickUptime, 1000);
    document.addEventListener("visibilitychange", () => {
        if (!document.hidden && !state.busy) refreshAll(false);
    });
}

function refreshAll(fresh) {
    showUnit({ fresh: !!fresh }).then((unit) => {
        state.unitInfo = unit;
        const load = unit.LoadState;
        if (load && load !== "loaded" && load !== "reloaded" && load !== "merged") {
            // 规格 §8：单元不存在 → 「服务未安装」，禁用全部写功能
            state.notInstalled = true;
            state.jvm = { xms: null, xmx: null, port: null, dataDir: null, jar: null };
            state.cat = { ok: false, execStart: null, tokens: [], files: [] };
            state.health = null;
            state.dash = null;
            banner("error", "服务未安装：systemd 单元 " + UNIT + " 不存在（LoadState=" + load + "）。请先完成服务安装，再使用本页面的管理功能。");
            setWriteEnabled(false);
            renderHeader(computeState(unit, state.active.text, null));
            renderStatus();
            renderMemory();
            renderDataDir();
            renderUser();
            renderMetrics();
            return;
        }
        state.notInstalled = false;
        hideBanner();
        setWriteEnabled(true);
        return Promise.all([
            isActiveState(),
            catUnit({ fresh: !!fresh }),
            getHealth(),
            getDashboard(),
            hostMeminfo()
        ]).then((res) => {
            state.active = res[0];
            state.cat = res[1];
            state.health = res[2];
            state.dash = res[3];
            state.mem = res[4];
            state.jvm = extractExecInfo(state.cat.tokens);
            // 端口解析（目标机事实：生产 --server.port=8081；回退默认 8080）
            let port = null;
            let src = "default";
            if (state.jvm.port && /^\d+$/.test(state.jvm.port)) {
                port = parseInt(state.jvm.port, 10);
                src = "exec";
            } else {
                const envMap = parseEnvironment(unit.Environment || "");
                if (envMap.SERVER_PORT && /^\d+$/.test(envMap.SERVER_PORT)) {
                    port = parseInt(envMap.SERVER_PORT, 10);
                    src = "env";
                }
            }
            setPort(port || 8080, src);
            computeDataDirSources();
            computeUptimeBase();
            renderAll();
        });
    }).catch((err) => {
        banner("error", "查询 systemd 状态失败：" + errMsg(err));
    });
}

function computeDataDirSources() {
    const envMap = parseEnvironment((state.unitInfo && state.unitInfo.Environment) || "");
    const env = envMap.ANOTHERVIEWER_DATA_DIR || null;
    const execDir = state.jvm.dataDir || null;
    const dbPath = healthDbPath(state.health);
    // 规格 §5.2：权威来源 = 健康检查中的数据库路径；依次回退 Environment / ExecStart
    const authoritative = dbPath || env || execDir || null;
    state.dd = { env: env, execDir: execDir, dbPath: dbPath, authoritative: authoritative };
}

function computeUptimeBase() {
    state.startMs = null;
    state.startLabel = null;
    const show = state.unitInfo || {};
    const ts = show.ExecMainStartTimestamp || "";
    const m = ts.match(/\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}/);
    if (m) state.startLabel = m[0];
    if (!state.active.active) return;
    const mono = show.ExecMainStartTimestampMonotonic;
    if (!mono || mono === "0" || mono === "n/a") return;
    bootEpochMs().then((epoch) => {
        // monotonic 时间戳单位 μs（自开机）；开机时刻 = 当前时间 - /proc/uptime
        state.startMs = epoch + Number(mono) / 1e6;
        tickUptime();
    }).catch(() => { /* 无法推算开机时刻：不显示运行时长 */ });
}

function formatDuration(ms) {
    if (!Number.isFinite(ms) || ms < 0) return "—";
    const s = Math.floor(ms / 1000);
    const d = Math.floor(s / 86400);
    const h = Math.floor((s % 86400) / 3600);
    const mi = Math.floor((s % 3600) / 60);
    const sec = s % 60;
    if (d > 0) return d + " 天 " + h + " 小时";
    if (h > 0) return h + " 小时 " + mi + " 分钟";
    if (mi > 0) return mi + " 分钟 " + sec + " 秒";
    return sec + " 秒";
}

function tickUptime() {
    const box = $("svc-uptime");
    if (!box) return;
    if (state.startMs) {
        box.textContent = "已运行 " + formatDuration(Date.now() - state.startMs);
    } else if (state.startLabel) {
        box.textContent = "启动于 " + state.startLabel;
    } else {
        box.textContent = "";
    }
}

// ---------------------------------------------------------------- 渲染

function renderAll() {
    renderHeader(computeState(state.unitInfo, state.active.text, state.health));
    renderStatus();
    renderMemory();
    renderDataDir();
    renderUser();
    renderMetrics();
}

function renderHeader(st) {
    const badge = $("svc-badge");
    badge.textContent = "";
    if (!st) {
        badge.appendChild(el("span", { class: "badge badge-gray", text: "未知" }));
        return;
    }
    badge.appendChild(el("span", { class: "badge " + st.cls, text: st.label }));
}

const PORT_SRC_LABEL = {
    exec: "来自 ExecStart --server.port",
    env: "来自环境变量 SERVER_PORT",
    default: "默认端口（ExecStart 中未找到 --server.port）"
};

function renderStatus() {
    const unit = state.unitInfo || {};
    $("st-active").textContent = unit.ActiveState || "—";
    $("st-sub").textContent = unit.SubState || "—";
    const pid = parseInt(unit.MainPID, 10);
    const hasPid = Number.isFinite(pid) && pid > 0;
    $("st-pid").textContent = hasPid ? String(pid) : "—";
    $("st-user").textContent = (unit.User || "root") + " : " + (unit.Group || "root");
    const pg = getPort();
    $("st-port").textContent = pg.port + "（" + (PORT_SRC_LABEL[pg.source] || pg.source) + "）";
    $("st-wd").textContent = unit.WorkingDirectory || "—";
    // 应用健康（三源合并之第三源）
    const h = state.health;
    let htext = "尚未获取";
    if (h && h.unavailable) {
        if (h.reason === "auth") htext = "应用已启用认证，指标不可用";
        else if (h.reason === "down") htext = "服务无响应（HTTP 连接失败）";
        else if (h.reason === "nocurl") htext = "宿主机缺少 curl，无法探测应用健康";
        else if (h.reason === "http") htext = "健康检查返回 HTTP " + h.status;
        else if (h.reason === "parse") htext = "健康检查响应不是有效 JSON";
        else htext = "服务无响应（" + (h.error || "未知错误") + "）";
    } else if (h && !h.unavailable) {
        htext = "status: " + h.status + (h.version ? " · 版本 " + h.version : "");
    }
    $("st-health").textContent = htext;
    // 提示
    const st = computeState(state.unitInfo, state.active.text, state.health);
    $("svc-hint").textContent = st.hint || "";
    // 按钮可用条件
    const busy = state.busy;
    const ni = state.notInstalled;
    $("btn-start").disabled = busy || ni || state.active.active || unit.ActiveState === "activating";
    $("btn-stop").disabled = busy || ni || !state.active.active;
    $("btn-restart").disabled = busy || ni;
    $("btn-kill9").disabled = busy || ni || !hasPid;
}

function renderMemory() {
    const unit = state.unitInfo || {};
    $("mem-xms-val").textContent = state.jvm.xms || "未设置";
    $("mem-xmx-val").textContent = state.jvm.xmx || "未设置";
    const rss = parseSizeToBytes(unit.MemoryCurrent);
    $("mem-rss-val").textContent = state.active.active && rss !== null ? humanBytes(rss) : "—";
    $("mem-high-val").textContent = formatSizeShort(parseSizeToBytes(unit.MemoryHigh));
    $("mem-max-val").textContent = formatSizeShort(parseSizeToBytes(unit.MemoryMax));
    $("mem-total-val").textContent = humanBytes(state.mem.memTotal);
    $("mem-avail-val").textContent = humanBytes(state.mem.memAvailable);
    // 当前 Xmx 已高于 MemoryHigh → cgroup OOM 风险警示
    const warn = $("mem-warn");
    const xmxBytes = state.jvm.xmx ? parseSizeToBytes(state.jvm.xmx) : null;
    const highBytes = parseSizeToBytes(unit.MemoryHigh);
    if (xmxBytes !== null && xmxBytes !== Infinity && highBytes !== null && highBytes !== Infinity && xmxBytes > highBytes) {
        warn.textContent = "警示：当前 -Xmx 已超过 cgroup MemoryHigh（" + formatSizeShort(highBytes) + "），内核可能 OOM-kill JVM。建议同步调高 MemoryHigh/MemoryMax。";
        warn.classList.remove("hidden");
    } else {
        warn.classList.add("hidden");
    }
    // 预设回同步（仅在用户未改动表单时）
    if (!state.memFormTouched) {
        const cur = (state.jvm.xmx || "").toLowerCase();
        const sel = $("mem-xmx-preset");
        const known = ["512m", "1g", "2g", "4g", "8g"];
        if (known.indexOf(cur) >= 0) {
            sel.value = cur;
            $("mem-custom-row").classList.add("hidden");
        } else if (cur) {
            sel.value = "custom";
            $("mem-custom-row").classList.remove("hidden");
            const m = cur.match(/^(\d+(?:\.\d+)?)([mg])$/);
            if (m) {
                $("mem-custom-num").value = m[1];
                $("mem-custom-unit").value = m[2];
            }
        }
    }
}

function renderDataDir() {
    const tbody = $("dd-sources");
    tbody.textContent = "";
    const rows = [
        ["① systemctl show Environment", state.dd.env],
        ["② ExecStart --data-dir", state.dd.execDir],
        ["③ 应用健康检查（权威，规格 §5.2）", state.dd.dbPath]
    ];
    for (const r of rows) {
        tbody.appendChild(el("tr", {}, [
            el("td", { text: r[0] }),
            el("td", { class: "val", text: r[1] || "（未提供）" })
        ]));
    }
    const cons = $("dd-consistency");
    const present = [state.dd.env, state.dd.execDir, state.dd.dbPath].filter(Boolean);
    const uniq = [];
    for (const p of present) if (uniq.indexOf(p) < 0) uniq.push(p);
    if (uniq.length === 0) {
        cons.textContent = "三个来源均未提供数据目录，请人工核对服务配置。";
        cons.className = "warn-box";
    } else if (uniq.length === 1) {
        cons.textContent = "三源一致：" + uniq[0];
        cons.className = "hint";
    } else {
        cons.textContent = "各来源数据目录不一致，请人工核对。权威来源（数据库路径）：" + (state.dd.dbPath || state.dd.env || uniq[0]);
        cons.className = "warn-box";
    }
    // 迁移可用性探测（带缓存）
    const oldDir = state.dd.authoritative;
    const migrate = $("dd-migrate");
    const note = $("dd-migrate-note");
    probeOldDir(oldDir).then((ok) => {
        migrate.disabled = !ok || state.busy || state.notInstalled;
        if (!oldDir) note.textContent = "当前数据目录未知，无法提供迁移。";
        else if (!ok) note.textContent = "旧数据目录不存在或不可访问：" + oldDir + "，无法迁移。";
        else note.textContent = "迁移将以 rsync -a（或 cp -a）把 " + oldDir + " 的全部内容（含 security.key、数据库、downloads/cache/backups）复制到新目录。";
    });
}

function renderUser() {
    const unit = state.unitInfo || {};
    $("user-current").textContent = (unit.User || "root") + " : " + (unit.Group || "root");
}

function renderMetrics() {
    const body = $("metrics-body");
    const note = $("metrics-note");
    body.textContent = "";
    note.textContent = "";
    const d = state.dash;
    if (!d) {
        note.textContent = "尚未获取。";
        return;
    }
    if (d.unavailable) {
        let text;
        if (d.reason === "auth") text = "应用已启用认证，指标不可用（规格 §4：接口需认证时优雅降级）。";
        else if (d.reason === "down") text = "指标不可用：应用 HTTP 接口无响应（服务可能刚启动或未运行）。";
        else if (d.reason === "nocurl") text = "指标不可用：宿主机缺少 curl。";
        else if (d.reason === "http") text = "指标不可用：接口返回 HTTP " + d.status + "。";
        else text = "指标不可用：" + (d.error || "未知错误") + "。";
        note.textContent = text;
        return;
    }
    const data = d.data || {};
    const rows = [];
    const push = (label, value) => {
        if (value === null || value === undefined || value === "") return;
        rows.push([label, String(value)]);
    };
    const summary = data.summary || {};
    push("应用状态", summary.status !== undefined ? summary.status : data.status);
    push("版本", summary.version !== undefined ? summary.version : data.version);
    const cache = data.cache || {};
    push("缓存内存使用率", cache.memoryUsagePercent !== undefined ? cache.memoryUsagePercent + "%" : null);
    push("磁盘使用率", data.diskUsagePercent !== undefined ? data.diskUsagePercent + "%" : null);
    if (data.hitRatio !== undefined && data.hitRatio !== null) {
        const hr = Number(data.hitRatio);
        if (Number.isFinite(hr)) push("缓存命中率", (hr <= 1 ? Math.round(hr * 100) : Math.round(hr)) + "%");
    }
    const dl = data.downloads || {};
    push("活动下载数", dl.active);
    push("失败下载总数", dl.failedTotal);
    const pr = data.processing || {};
    push("处理队列长度", pr.queueSize);
    push("活动处理任务", pr.activeCount);
    if (pr.processorAvailable !== undefined) push("处理器可用", pr.processorAvailable ? "是" : "否");
    if (rows.length === 0) {
        note.textContent = "接口响应正常，但未包含可展示的指标字段。";
        return;
    }
    for (const r of rows) {
        body.appendChild(el("div", { class: "metric-row" }, [
            el("span", { class: "m-label", text: r[0] }),
            el("span", { class: "m-value", text: r[1] })
        ]));
    }
    note.textContent = "数据来源：GET /api/v1/metrics/dashboard（只读）。应用内配置管理见下方「应用设置」卡片。";
}

// ---------------------------------------------------------------- 确认模态框（规格 §7.1/§7.2）

function confirmAction(opts) {
    return new Promise((resolve) => {
        const root = $("modal-root");
        const box = $("modal-box");
        root.textContent = "";
        box.textContent = "";
        box.className = "modal";
        root.classList.remove("hidden");
        let settled = false;
        const finish = (ok) => {
            if (settled) return;
            settled = true;
            document.removeEventListener("keydown", onKey);
            root.onclick = null;
            root.classList.add("hidden");
            root.textContent = "";
            box.textContent = "";
            resolve(ok);
        };
        const onKey = (ev) => {
            if (ev.key === "Escape") finish(false);
        };
        document.addEventListener("keydown", onKey);
        root.onclick = (ev) => {
            if (ev.target === root) finish(false);
        };

        box.appendChild(el("h3", { class: "modal-title", text: opts.title || "请确认操作" }));
        if (opts.warnings && opts.warnings.length) {
            const ul = el("ul", { class: "cmd-list" });
            for (const w of opts.warnings) ul.appendChild(el("li", {}, [el("span", { class: opts.danger ? "risk-warn" : "", text: w })]));
            box.appendChild(el("div", { class: opts.danger ? "warn-box" : "info-box" }, [
                el("div", { class: "section-label", text: opts.danger ? "高危操作警示" : "操作提示" }),
                ul
            ]));
        }
        if (opts.info) box.appendChild(el("p", { class: "hint", text: opts.info }));
        if (opts.diffTitle) box.appendChild(el("div", { class: "section-label", text: opts.diffTitle }));
        if (opts.diff && opts.diff.length) {
            const dv = el("div", { class: "diff-view" });
            for (const d of opts.diff) {
                dv.appendChild(el("div", {
                    class: "diff-line" + (d.t === "+" ? " diff-add" : d.t === "-" ? " diff-del" : ""),
                    text: (d.t === "+" ? "+ " : d.t === "-" ? "- " : "  ") + d.s
                }));
            }
            box.appendChild(dv);
        }
        if (opts.commands && opts.commands.length) {
            box.appendChild(el("div", { class: "section-label", text: "将执行的命令" }));
            const ul = el("ul", { class: "cmd-list" });
            for (const c of opts.commands) ul.appendChild(el("li", {}, [el("code", { text: c })]));
            box.appendChild(ul);
        }
        const actions = el("div", { class: "modal-actions" }, [
            el("button", { class: "btn", type: "button", text: "取消", onclick: () => finish(false) }),
            el("button", {
                class: "btn " + (opts.danger ? "danger" : "primary"), type: "button",
                text: opts.confirmLabel || "确认执行", onclick: () => finish(true)
            })
        ]);
        box.appendChild(actions);
        setTimeout(() => {
            const b = actions.lastChild;
            if (b && b.focus) b.focus();
        }, 0);
    });
}

function newFileDiff(content) {
    return content.replace(/\n+$/, "").split("\n").map((s) => ({ t: "+", s: s }));
}

// ---------------------------------------------------------------- 操作记录面板

function addOpsEntry(title) {
    const list = $("ops-list");
    const entry = el("div", { class: "ops-entry" });
    const badge = el("span", { class: "ops-badge st-run", text: "执行中" });
    const head = el("div", { class: "ops-head" }, [
        badge,
        el("span", { class: "ops-title", text: title }),
        el("span", { class: "ops-time", text: genTimestamp() })
    ]);
    entry.appendChild(head);
    const steps = el("div", { class: "ops-steps" });
    entry.appendChild(steps);
    const note = el("div", { class: "ops-note hidden" });
    entry.appendChild(note);
    list.insertBefore(entry, list.firstChild);
    while (list.children.length > 15) list.removeChild(list.lastChild);

    return {
        addStep: function (label, cmdText) {
            const icon = el("span", { class: "st-icon", text: "…" });
            const out = el("pre", { class: "st-out hidden" });
            const stepEl = el("div", { class: "ops-step" }, [
                icon,
                el("span", { class: "st-label", text: label }),
                cmdText ? el("code", { class: "st-cmd", text: cmdText }) : null,
                out
            ]);
            steps.appendChild(stepEl);
            return {
                setCmd: function (t) {
                    const c = stepEl.querySelector(".st-cmd");
                    if (c) c.textContent = t;
                },
                setStatus: function (status, output) {
                    stepEl.classList.remove("st-ok", "st-fail");
                    if (status === "ok") stepEl.classList.add("st-ok");
                    else if (status === "fail") stepEl.classList.add("st-fail");
                    icon.textContent = status === "ok" ? "✓" : status === "fail" ? "✗" : "…";
                    if (output) {
                        const t = String(output);
                        out.textContent = t.length > 4000 ? t.slice(0, 4000) + "…（截断）" : t;
                        out.classList.remove("hidden");
                    }
                }
            };
        },
        finish: function (ok, noteText, journalEntries, tailText) {
            badge.classList.remove("st-run");
            badge.classList.add(ok ? "ok" : "fail");
            badge.textContent = ok ? "成功" : "失败";
            if (noteText) {
                note.textContent = noteText;
                note.classList.remove("hidden");
            }
            if (tailText) {
                const t = String(tailText);
                const pre = el("pre", { text: t.length > 12000 ? "…（仅显示末尾）\n" + t.slice(-12000) : t });
                entry.appendChild(el("div", { class: "ops-tail" }, [
                    el("div", { class: "section-label", text: "失败详情：journalctl -n 200" }),
                    pre
                ]));
            }
            if (journalEntries && journalEntries.length) {
                const wrap = el("div", { class: "ops-journal" }, [
                    el("div", { class: "section-label", text: "最近 3 条日志" })
                ]);
                for (const e of journalEntries) {
                    const lv = (e.level || "").toUpperCase();
                    const cls = lv === "ERROR" ? "mini-log lvl-ERROR" : lv === "WARN" || lv === "WARNING" ? "mini-log lvl-WARN" : "mini-log";
                    wrap.appendChild(el("div", { class: cls, text: "[" + (e.level || "INFO") + "] " + String(e.text || e.raw || "").slice(0, 300) }));
                }
                entry.appendChild(wrap);
            }
        }
    };
}

// ---------------------------------------------------------------- ExecStart 改写工具

// 在 token 列表中设置 JVM 标志（合并形式 -Xmx4g 或分离形式 -Xmx 4g 均可）；不存在则插入 java 可执行文件之后。
function setJvmFlag(tokens, flag, value) {
    const out = tokens.slice();
    for (let i = 0; i < out.length; i++) {
        if (out[i] === flag) {
            if (i + 1 < out.length && !out[i + 1].startsWith("-")) {
                out[i + 1] = value; // 分离形式
            } else {
                out[i] = flag + value;
            }
            return out;
        }
        if (out[i].startsWith(flag)) {
            out[i] = flag + value; // 合并形式
            return out;
        }
    }
    let at = 1;
    for (let i = 0; i < out.length; i++) {
        if (out[i] === "java" || out[i].endsWith("/java")) {
            at = i + 1;
            break;
        }
    }
    out.splice(at, 0, flag + value);
    return out;
}

// ---------------------------------------------------------------- 功能②③④：写操作（确认 → 应用）

async function onMemSubmit(ev) {
    ev.preventDefault();
    if (state.busy || state.notInstalled) return;
    clearFormMsg("mem-msg");
    if (!state.cat || !state.cat.ok || !state.cat.tokens.length) {
        formMsg("mem-msg", "error", "无法读取当前 ExecStart（systemctl cat 失败或单元无 ExecStart），不能生成修改。");
        return;
    }
    // 解析目标 -Xmx
    const sel = $("mem-xmx-preset").value;
    let xmx = null;
    if (sel === "custom") {
        const num = parseInt($("mem-custom-num").value, 10);
        const u = $("mem-custom-unit").value;
        if (!Number.isFinite(num) || num < 256) {
            formMsg("mem-msg", "error", "自定义 -Xmx 必须是不小于 256 的整数（单位 m 或 g）。");
            return;
        }
        xmx = String(num) + u;
    } else if (sel) {
        xmx = sel;
    } else {
        formMsg("mem-msg", "error", "请选择 -Xmx 预设或自定义。");
        return;
    }
    const xmxBytes = parseSizeToBytes(xmx);
    if (xmxBytes === null || xmxBytes === Infinity) {
        formMsg("mem-msg", "error", "无法解析 -Xmx：" + xmx);
        return;
    }
    // 规格 §5.3：Xmx 不得超过宿主内存
    if (state.mem.memTotal && xmxBytes > state.mem.memTotal) {
        formMsg("mem-msg", "error", "-Xmx " + xmx + "（≈" + humanBytes(xmxBytes) + "）超过宿主总内存 " + humanBytes(state.mem.memTotal) + "（规格 §5.3），请调低。");
        return;
    }
    // -Xms（留空 = 保持当前值）
    const xmsInput = $("mem-xms").value.trim();
    let xmsEff = state.jvm.xms || null;
    if (xmsInput) {
        if (!/^\d+[mkgMKG]?$/.test(xmsInput)) {
            formMsg("mem-msg", "error", "-Xms 格式不正确（示例：512m、1g）：" + xmsInput);
            return;
        }
        const xb = parseSizeToBytes(xmsInput);
        if (xb === null || xb > xmxBytes) {
            formMsg("mem-msg", "error", "-Xms（" + xmsInput + "）不能大于 -Xmx（" + xmx + "）。");
            return;
        }
        xmsEff = xmsInput;
    }
    const xmsEffBytes = xmsEff ? parseSizeToBytes(xmsEff) : null;
    const curXmxBytes = state.jvm.xmx ? parseSizeToBytes(state.jvm.xmx) : null;
    const curXmsBytes = state.jvm.xms ? parseSizeToBytes(state.jvm.xms) : null;
    if (curXmxBytes === xmxBytes && xmsEffBytes === curXmsBytes) {
        formMsg("mem-msg", "info", "内存参数与当前一致（-Xms=" + (xmsEff || "未设置") + "，-Xmx=" + xmx + "），无需修改。");
        return;
    }
    // 生成完整新命令行（保留原有全部参数，仅替换 -Xms/-Xmx）
    let newTokens = state.cat.tokens.slice();
    if (xmsEff) newTokens = setJvmFlag(newTokens, "-Xms", xmsEff);
    newTokens = setJvmFlag(newTokens, "-Xmx", xmx);
    const newExecLine = newTokens.map(quoteArg).join(" ");
    // cgroup 上限联动：新 Xmx 超过 MemoryHigh 时，同一 drop-in 内调整 MemoryHigh/MemoryMax
    const unit = state.unitInfo || {};
    const highBytes = parseSizeToBytes(unit.MemoryHigh);
    let caps = null;
    let capsNote = "";
    if (highBytes !== null && highBytes !== Infinity && xmxBytes > highBytes) {
        let newHigh = xmxBytes + 1024 * 1024 * 1024;      // Xmx + 1G
        let newMax = xmxBytes + 2 * 1024 * 1024 * 1024;   // Xmx + 2G
        if (state.mem.memTotal) {
            newHigh = Math.min(newHigh, state.mem.memTotal);
            newMax = Math.min(newMax, state.mem.memTotal);
        }
        if (newMax < newHigh) newMax = newHigh;
        caps = { high: newHigh, max: newMax };
        capsNote = "新 -Xmx 超过现有 MemoryHigh（" + formatSizeShort(highBytes) + "），需同步调整 MemoryHigh/MemoryMax，否则内核 cgroup 会 OOM-kill JVM";
    }
    const content = buildJvmDropin(newExecLine, caps, capsNote || null);
    const existing = await readRootFile(DROPIN_JVM);
    const warnings = ["修改 JVM 参数需重启服务后生效（规格 §9）。"];
    if (caps) {
        warnings.push(capsNote + "：本次将同时写入 MemoryHigh=" + formatSizeShort(caps.high) + "、MemoryMax=" + formatSizeShort(caps.max) + "（以宿主内存为上限）。");
    }
    warnings.push("宿主总内存 " + humanBytes(state.mem.memTotal) + "，当前可用 " + humanBytes(state.mem.memAvailable) + "；新 -Xmx " + xmx + " ≈ " + humanBytes(xmxBytes) + "。");
    if (state.jvm.xms && xmsEff && state.jvm.xms !== xmsEff) warnings.push("-Xms：" + state.jvm.xms + " → " + xmsEff + "。");
    if (!state.jvm.xms && xmsEff) warnings.push("当前未设置 -Xms，本次将新增 -Xms " + xmsEff + "。");
    if (state.jvm.xmx && state.jvm.xmx !== xmx) warnings.push("-Xmx：" + state.jvm.xmx + " → " + xmx + "。");
    const ok = await confirmAction({
        title: "确认修改 JVM 内存参数",
        warnings: warnings,
        info: "将写入 drop-in：" + DROPIN_JVM + "（ExecStart 整行重写，完整保留原命令的全部参数；文件名以 90- 开头，排序在既有 10-proxy.conf 之后，不影响 JAVA_TOOL_OPTIONS）。",
        diffTitle: existing === null ? "新文件内容（" + DROPIN_JVM + " 当前不存在）" : "与现有 " + DROPIN_JVM + " 的差异",
        diff: existing === null ? newFileDiff(content) : diffLines(existing, content),
        commands: [
            "以 root 写入 " + DROPIN_JVM + "（sudo -n，内容见上方 diff）",
            cmdDisplay(["sudo", "-n", "systemctl", "daemon-reload"]),
            cmdDisplay(["sudo", "-n", "systemctl", "restart", UNIT])
        ],
        confirmLabel: "写入并重启"
    });
    if (!ok) return;
    applyJvmChange(content);
}

function applyJvmChange(content) {
    setBusy(true);
    const ops = addOpsEntry("修改 JVM 内存参数");
    let currentStep = "";
    (async () => {
        try {
            currentStep = "写入 90-jvm.conf";
            let s = ops.addStep("写入 drop-in 90-jvm.conf", "以 root 写入 " + DROPIN_JVM);
            await writeRootFile(DROPIN_JVM, content);
            s.setStatus("ok", "");
            currentStep = "daemon-reload";
            s = ops.addStep("重载 systemd 配置", cmdDisplay(["sudo", "-n", "systemctl", "daemon-reload"]));
            await runPrivileged(["systemctl", "daemon-reload"]);
            s.setStatus("ok", "");
            currentStep = "重启服务";
            s = ops.addStep("重启服务", cmdDisplay(["sudo", "-n", "systemctl", "restart", UNIT]));
            await runPrivileged(["systemctl", "restart", UNIT]);
            s.setStatus("ok", "");
            let entries = null;
            try { entries = await journalTailParsed(3); } catch (e) { /* 日志读取失败不影响主流程 */ }
            resetMemForm();
            await refreshAll(true);
            ops.finish(true, "JVM 参数已写入并重启服务。修改 JVM 参数需重启生效——本次重启即为生效动作。", entries, null);
        } catch (err) {
            let tail = "";
            try { tail = await journalTailText(200); } catch (e) { /* ignore */ }
            ops.finish(false, errMsg(err) + "（失败步骤：" + currentStep + "；服务可能处于中间状态，请核对）", null, tail);
        } finally {
            setBusy(false);
        }
    })();
}

function resetMemForm() {
    state.memFormTouched = false;
    $("mem-form").reset();
    $("mem-custom-row").classList.add("hidden");
    clearFormMsg("mem-msg");
}

async function onDdSubmit(ev) {
    ev.preventDefault();
    if (state.busy || state.notInstalled) return;
    clearFormMsg("dd-msg");
    const input = $("dd-newpath").value.trim();
    if (!input) {
        formMsg("dd-msg", "error", "请输入新的数据目录路径。");
        return;
    }
    if (!input.startsWith("/")) {
        formMsg("dd-msg", "error", "数据目录必须是绝对路径（以 / 开头）。");
        return;
    }
    if (!/^[A-Za-z0-9._~@%+=:,\/-]+$/.test(input)) {
        formMsg("dd-msg", "error", "路径包含不允许的字符（为避免转义问题，不支持空格、引号等）：" + input);
        return;
    }
    const oldDir = state.dd.authoritative;
    if (!oldDir) {
        formMsg("dd-msg", "error", "当前数据目录未知（三个来源均为空），无法确定迁移源。请先核对服务配置。");
        return;
    }
    if (input === oldDir) {
        formMsg("dd-msg", "info", "新目录与当前数据目录相同（" + oldDir + "），无需修改。");
        return;
    }
    if (input.startsWith(oldDir + "/") || oldDir.startsWith(input + "/")) {
        formMsg("dd-msg", "error", "新目录与当前目录（" + oldDir + "）存在包含关系，请选择相互独立的目录。");
        return;
    }
    const migrate = $("dd-migrate").checked;
    if (migrate) {
        const oldExists = await probeOldDir(oldDir);
        if (!oldExists) {
            formMsg("dd-msg", "error", "旧数据目录不存在或不可访问（" + oldDir + "），无法迁移。请取消勾选「迁移现有数据」。");
            return;
        }
        if (state.rsyncOk === null) {
            state.rsyncOk = await run(["rsync", "--version"]).then(() => true, () => false);
        }
    }
    const migrateCmd = state.rsyncOk === false
        ? ["cp", "-a", oldDir + "/.", input + "/"]
        : ["rsync", "-a", oldDir + "/", input + "/"];
    const user = (state.unitInfo && state.unitInfo.User) || "root";
    const group = (state.unitInfo && state.unitInfo.Group) || "root";
    const content = buildDataDirDropin(input, null);
    const stepTexts = [
        cmdDisplay(["sudo", "-n", "systemctl", "stop", UNIT]),
        cmdDisplay(["sudo", "-n", "mkdir", "-p", input])
    ];
    if (migrate) {
        stepTexts.push(cmdDisplay(["sudo", "-n"].concat(migrateCmd)));
        stepTexts.push(cmdDisplay(["sudo", "-n", "chown", "-R", user + ":" + group, input]));
        stepTexts.push(cmdDisplay(["sudo", "-n", "chmod", "750", input]));
    }
    stepTexts.push("以 root 写入 " + DROPIN_DATA);
    stepTexts.push(cmdDisplay(["sudo", "-n", "systemctl", "daemon-reload"]));
    stepTexts.push(cmdDisplay(["sudo", "-n", "systemctl", "start", UNIT]));
    const warnings = ["修改数据目录需要重启服务" + (migrate ? "，且迁移期间会先停止服务。" : "。")];
    if (migrate) {
        warnings.push("迁移将" + (state.rsyncOk === false ? "以 cp -a（未检测到 rsync，已回退）" : "以 rsync -a") + "把 " + oldDir + " 的全部内容复制到新目录，请确保新目录所在磁盘空间充足。");
    } else {
        warnings.push("不迁移则新目录为空：若原目录含 security.key 或数据库文件，变更后应用可能无法读取历史数据，且 downloads/cache 为空（规格 §7.3）。");
    }
    warnings.push("security.key 警示（规格 §7.3）：数据目录中的 security.key 用于保护/加密敏感数据；若迁移不完整或密钥缺失，既有数据可能无法解密。");
    const existing = await readRootFile(DROPIN_DATA);
    const ok = await confirmAction({
        title: "确认修改数据目录",
        warnings: warnings,
        info: "新数据目录：" + input + "（当前权威来源：" + oldDir + "）。将写入 drop-in：" + DROPIN_DATA + "（Environment 按变量覆盖 + ReadWritePaths 追加合并，ProtectSystem=strict 下必须放行新目录）。",
        diffTitle: existing === null ? "新文件内容（91-data-dir.conf 当前不存在）" : "与现有 91-data-dir.conf 的差异",
        diff: existing === null ? newFileDiff(content) : diffLines(existing, content),
        commands: stepTexts,
        confirmLabel: migrate ? "迁移并应用" : "应用"
    });
    if (!ok) return;
    applyDataDirChange({ oldDir: oldDir, newDir: input, migrate: migrate, migrateCmd: migrateCmd, user: user, group: group, content: content });
}

function applyDataDirChange(opts) {
    setBusy(true);
    const ops = addOpsEntry("修改数据目录 → " + opts.newDir);
    let currentStep = "";
    (async () => {
        try {
            currentStep = "停止服务";
            let s = ops.addStep("停止服务", cmdDisplay(["sudo", "-n", "systemctl", "stop", UNIT]));
            await runPrivileged(["systemctl", "stop", UNIT]);
            s.setStatus("ok", "");
            currentStep = "创建新目录";
            s = ops.addStep("创建新数据目录", cmdDisplay(["sudo", "-n", "mkdir", "-p", opts.newDir]));
            await runPrivileged(["mkdir", "-p", opts.newDir]);
            s.setStatus("ok", "");
            if (opts.migrate) {
                currentStep = "迁移数据";
                s = ops.addStep("迁移现有数据", cmdDisplay(["sudo", "-n"].concat(opts.migrateCmd)));
                const out = await runPrivileged(opts.migrateCmd);
                s.setStatus("ok", out ? String(out).slice(0, 2000) : "（命令无输出）");
                currentStep = "修正属主";
                s = ops.addStep("修正新目录属主", cmdDisplay(["sudo", "-n", "chown", "-R", opts.user + ":" + opts.group, opts.newDir]));
                await runPrivileged(["chown", "-R", opts.user + ":" + opts.group, opts.newDir]);
                s.setStatus("ok", "");
                currentStep = "设置权限";
                s = ops.addStep("设置新目录权限 750", cmdDisplay(["sudo", "-n", "chmod", "750", opts.newDir]));
                await runPrivileged(["chmod", "750", opts.newDir]);
                s.setStatus("ok", "");
            }
            currentStep = "写入 91-data-dir.conf";
            s = ops.addStep("写入 drop-in 91-data-dir.conf", "以 root 写入 " + DROPIN_DATA);
            await writeRootFile(DROPIN_DATA, opts.content);
            s.setStatus("ok", "");
            currentStep = "daemon-reload";
            s = ops.addStep("重载 systemd 配置", cmdDisplay(["sudo", "-n", "systemctl", "daemon-reload"]));
            await runPrivileged(["systemctl", "daemon-reload"]);
            s.setStatus("ok", "");
            currentStep = "启动服务";
            s = ops.addStep("启动服务", cmdDisplay(["sudo", "-n", "systemctl", "start", UNIT]));
            await runPrivileged(["systemctl", "start", UNIT]);
            s.setStatus("ok", "");
            currentStep = "健康复查";
            s = ops.addStep("等待并复查应用健康", "等待 3 秒 → GET /api/v1/health（端口 " + getPort().port + "）");
            await sleep(3000);
            const h = await getHealth();
            state.health = h;
            if (h && !h.unavailable) s.setStatus("ok", "健康检查状态：" + h.status + (h.version ? "（版本 " + h.version + "）" : ""));
            else if (h && h.reason === "auth") s.setStatus("ok", "应用已启用认证，健康检查不可见（属正常）。");
            else s.setStatus("fail", "启动后健康检查仍不可用：" + ((h && (h.error || h.reason)) || "未知") + "。服务可能仍在启动中，请稍后在状态卡确认。");
            resetDdForm();
            await refreshAll(true);
            ops.finish(true, "数据目录已修改为 " + opts.newDir + (opts.migrate ? "，现有数据已迁移。" : "。"), null, null);
        } catch (err) {
            let tail = "";
            try { tail = await journalTailText(200); } catch (e) { /* ignore */ }
            ops.finish(false, errMsg(err) + "（失败步骤：" + currentStep + "；服务可能处于停止状态，请核对数据目录与 drop-in 后手动恢复）", null, tail);
        } finally {
            setBusy(false);
        }
    })();
}

function resetDdForm() {
    $("dd-newpath").value = "";
    $("dd-migrate").checked = true;
    ddProbe = { path: null, result: null };
    clearFormMsg("dd-msg");
}

async function onUserSubmit(ev) {
    ev.preventDefault();
    if (state.busy || state.notInstalled) return;
    clearFormMsg("user-msg");
    const newUser = $("user-new").value.trim();
    const newGroupInput = $("user-newgroup").value.trim();
    if (!newUser && !newGroupInput) {
        formMsg("user-msg", "error", "请输入新的服务用户（和/或用户组）。");
        return;
    }
    if (newUser && !/^[A-Za-z0-9._-]+$/.test(newUser)) {
        formMsg("user-msg", "error", "用户名格式不正确（仅允许字母、数字、. _ -）：" + newUser);
        return;
    }
    if (newGroupInput && !/^[A-Za-z0-9._-]+$/.test(newGroupInput)) {
        formMsg("user-msg", "error", "用户组格式不正确：" + newGroupInput);
        return;
    }
    const curUser = (state.unitInfo && state.unitInfo.User) || "root";
    const curGroup = (state.unitInfo && state.unitInfo.Group) || "root";
    const targetUser = newUser || curUser;
    let targetGroup = newGroupInput || (newUser ? "" : curGroup);
    const idRes = await idCheck(targetUser);
    if (!idRes.exists) {
        formMsg("user-msg", "error", "用户不存在：" + targetUser + (idRes.error ? "（" + idRes.error + "）" : "") + "。请先创建用户，例如：sudo useradd -r -s /usr/sbin/nologin " + targetUser);
        return;
    }
    if (!targetGroup) targetGroup = idRes.primaryGroup || targetUser;
    if (targetUser === curUser && targetGroup === curGroup) {
        formMsg("user-msg", "info", "服务用户与当前一致（" + curUser + ":" + curGroup + "），无需修改。");
        return;
    }
    const gcheck = await groupCheck(targetGroup);
    if (!gcheck.exists) {
        formMsg("user-msg", "error", "用户组不存在：" + targetGroup + "。请先创建或改选其它组。");
        return;
    }
    // jar 目录可读性探测（规格 §3.2）：新用户读不到 jar 时需要一并 chown 其目录
    const jar = state.jvm.jar;
    let jarDir = null;
    let doJarChown = false;
    if (jar) {
        jarDir = jar.lastIndexOf("/") > 0 ? jar.slice(0, jar.lastIndexOf("/")) : "/";
        const readable = await probeAccessAs(targetUser, jar, "r");
        doJarChown = readable === false;
    }
    const dataDir = state.dd.authoritative;
    const content = buildUserDropin(targetUser, targetGroup, null);
    const stepTexts = [];
    if (dataDir) {
        stepTexts.push(cmdDisplay(["sudo", "-n", "chown", "-R", targetUser + ":" + targetGroup, dataDir]));
        stepTexts.push(cmdDisplay(["sudo", "-n", "chmod", "750", dataDir]));
    } else {
        stepTexts.push("（数据目录未知：跳过数据目录属主修正）");
    }
    if (doJarChown) stepTexts.push(cmdDisplay(["sudo", "-n", "chown", "-R", targetUser + ":" + targetGroup, jarDir]));
    stepTexts.push("以 root 写入 " + DROPIN_USER);
    stepTexts.push(cmdDisplay(["sudo", "-n", "systemctl", "daemon-reload"]));
    stepTexts.push(cmdDisplay(["sudo", "-n", "systemctl", "restart", UNIT]));
    stepTexts.push("验证：读取 /proc/<MainPID>/status 的 Uid/Gid 并与目标用户比对（规格 §5.1）");
    const warnings = ["修改服务用户需要重启服务。"];
    warnings.push("将递归把数据目录" + (dataDir ? "（" + dataDir + "）" : "（未知，将跳过）") + "的属主改为 " + targetUser + ":" + targetGroup + "，并设置权限 750；目录很大时可能需要一些时间。");
    if (doJarChown) warnings.push("新用户无法读取应用 jar（" + jar + "），将一并修正其所在目录 " + jarDir + " 的属主（规格 §3.2）。");
    warnings.push("请确认新用户在主机上可用（存在且组有效）；服务本身不需要 sudo 权限。");
    const existing = await readRootFile(DROPIN_USER);
    const ok = await confirmAction({
        title: "确认修改服务用户",
        warnings: warnings,
        info: "当前：" + curUser + ":" + curGroup + " → 目标：" + targetUser + ":" + targetGroup + "（UID=" + (idRes.uid !== null && idRes.uid !== undefined ? idRes.uid : "未知") + "）。将写入 drop-in：" + DROPIN_USER + "。",
        diffTitle: existing === null ? "新文件内容（92-user.conf 当前不存在）" : "与现有 92-user.conf 的差异",
        diff: existing === null ? newFileDiff(content) : diffLines(existing, content),
        commands: stepTexts,
        confirmLabel: "应用并重启"
    });
    if (!ok) return;
    applyUserChange({
        targetUser: targetUser, targetGroup: targetGroup,
        expectedUid: idRes.uid, expectedGid: idRes.gid,
        dataDir: dataDir, jarDir: jarDir, doJarChown: doJarChown, content: content
    });
}

function applyUserChange(opts) {
    setBusy(true);
    const ops = addOpsEntry("修改服务用户 → " + opts.targetUser + ":" + opts.targetGroup);
    let currentStep = "";
    (async () => {
        try {
            let s = null;
            if (opts.dataDir) {
                currentStep = "修正数据目录属主";
                s = ops.addStep("修正数据目录属主", cmdDisplay(["sudo", "-n", "chown", "-R", opts.targetUser + ":" + opts.targetGroup, opts.dataDir]));
                await runPrivileged(["chown", "-R", opts.targetUser + ":" + opts.targetGroup, opts.dataDir]);
                s.setStatus("ok", "");
                currentStep = "设置数据目录权限";
                s = ops.addStep("设置数据目录权限 750", cmdDisplay(["sudo", "-n", "chmod", "750", opts.dataDir]));
                await runPrivileged(["chmod", "750", opts.dataDir]);
                s.setStatus("ok", "");
            }
            if (opts.doJarChown) {
                currentStep = "修正 jar 目录属主";
                s = ops.addStep("修正 jar 目录属主", cmdDisplay(["sudo", "-n", "chown", "-R", opts.targetUser + ":" + opts.targetGroup, opts.jarDir]));
                await runPrivileged(["chown", "-R", opts.targetUser + ":" + opts.targetGroup, opts.jarDir]);
                s.setStatus("ok", "");
            }
            currentStep = "写入 92-user.conf";
            s = ops.addStep("写入 drop-in 92-user.conf", "以 root 写入 " + DROPIN_USER);
            await writeRootFile(DROPIN_USER, opts.content);
            s.setStatus("ok", "");
            currentStep = "daemon-reload";
            s = ops.addStep("重载 systemd 配置", cmdDisplay(["sudo", "-n", "systemctl", "daemon-reload"]));
            await runPrivileged(["systemctl", "daemon-reload"]);
            s.setStatus("ok", "");
            currentStep = "重启服务";
            s = ops.addStep("重启服务", cmdDisplay(["sudo", "-n", "systemctl", "restart", UNIT]));
            await runPrivileged(["systemctl", "restart", UNIT]);
            s.setStatus("ok", "");
            currentStep = "验证进程身份";
            s = ops.addStep("验证新用户身份（规格 §5.1）", "等待 2 秒 → systemctl show 取 MainPID → cat /proc/<pid>/status");
            await sleep(2000);
            const unit2 = await showUnit({ fresh: true });
            const pid = parseInt(unit2.MainPID, 10);
            if (!Number.isFinite(pid) || pid <= 0) {
                throw new Error("重启后服务未在运行（MainPID=" + unit2.MainPID + "，ActiveState=" + unit2.ActiveState + "）");
            }
            const statusText = await run(["cat", "/proc/" + pid + "/status"]);
            const uidM = String(statusText).match(/^Uid:\s+(\d+)/m);
            const gidM = String(statusText).match(/^Gid:\s+(\d+)/m);
            const actualUid = uidM ? parseInt(uidM[1], 10) : null;
            const actualGid = gidM ? parseInt(gidM[1], 10) : null;
            const uidOk = opts.expectedUid === null || opts.expectedUid === undefined || actualUid === opts.expectedUid;
            const gidOk = opts.expectedGid === null || opts.expectedGid === undefined || actualGid === opts.expectedGid;
            if (!uidOk || !gidOk) {
                s.setStatus("fail", "验证失败：进程 UID=" + actualUid + "（期望 " + opts.expectedUid + "），GID=" + actualGid + "（期望 " + opts.expectedGid + "）");
                throw new Error("进程身份验证未通过（UID=" + actualUid + "，GID=" + actualGid + "）");
            }
            s.setStatus("ok", "验证通过：PID " + pid + " 进程 UID=" + actualUid + "、GID=" + actualGid + "，与目标用户一致；单元 User=" + (unit2.User || "root") + "、Group=" + (unit2.Group || "root"));
            resetUserForm();
            await refreshAll(true);
            ops.finish(true, "服务用户已修改为 " + opts.targetUser + ":" + opts.targetGroup + "，并已验证进程身份。", null, null);
        } catch (err) {
            let tail = "";
            try { tail = await journalTailText(200); } catch (e) { /* ignore */ }
            ops.finish(false, errMsg(err) + "（失败步骤：" + currentStep + "；请核对 drop-in 与服务状态）", null, tail);
        } finally {
            setBusy(false);
        }
    })();
}

function resetUserForm() {
    state.userFormTouched = false;
    $("user-new").value = "";
    $("user-newgroup").value = "";
    clearFormMsg("user-msg");
}

// ---------------------------------------------------------------- 功能⑤：服务控制

function svcAction(action) {
    if (state.busy || state.notInstalled) return;
    if (action === "kill9") {
        kill9();
        return;
    }
    setBusy(true);
    const label = action === "start" ? "启动服务" : action === "stop" ? "停止服务（优雅）" : "重启服务";
    const ops = addOpsEntry(label);
    let currentStep = "";
    (async () => {
        try {
            currentStep = "systemctl " + action;
            const s = ops.addStep(label, cmdDisplay(["sudo", "-n", "systemctl", action, UNIT]));
            await runPrivileged(["systemctl", action, UNIT]);
            s.setStatus("ok", "");
            let entries = null;
            try { entries = await journalTailParsed(3); } catch (e) { /* ignore */ }
            await refreshAll(true);
            ops.finish(true, action === "stop" ? "服务已停止（systemctl stop 为优雅停止，TimeoutStopSec=30）。" : "命令执行成功。", entries, null);
        } catch (err) {
            let tail = "";
            try { tail = await journalTailText(200); } catch (e) { /* ignore */ }
            ops.finish(false, errMsg(err) + "（失败步骤：" + currentStep + "）", null, tail);
        } finally {
            setBusy(false);
        }
    })();
}

// 强制终止：SIGKILL，二次确认后执行（规格 §5.5：默认只做优雅停止）
function kill9() {
    const unit = state.unitInfo || {};
    const pid = parseInt(unit.MainPID, 10);
    if (!Number.isFinite(pid) || pid <= 0) return;
    confirmAction({
        title: "强制终止进程（SIGKILL）",
        danger: true,
        warnings: [
            "SIGKILL 不会让 JVM 优雅退出：内存中的状态将丢失，正在处理的请求会被中断，日志可能不完整。",
            "仅在「停止」无效时使用。单元配置了 Restart=on-failure，进程被杀后 systemd 会自动重启服务。"
        ],
        info: "目标进程：PID " + pid + "（" + UNIT + " 的 MainPID）。",
        commands: [cmdDisplay(["sudo", "-n", "kill", "-9", String(pid)])],
        confirmLabel: "确认强制终止"
    }).then((ok) => {
        if (!ok) return;
        setBusy(true);
        const ops = addOpsEntry("强制终止进程");
        (async () => {
            try {
                const s = ops.addStep("kill -9 " + pid, cmdDisplay(["sudo", "-n", "kill", "-9", String(pid)]));
                await runPrivileged(["kill", "-9", String(pid)]);
                s.setStatus("ok", "");
                let entries = null;
                try { entries = await journalTailParsed(3); } catch (e) { /* ignore */ }
                await refreshAll(true);
                ops.finish(true, "已向 PID " + pid + " 发送 SIGKILL；systemd 将按 Restart 策略重启服务。", entries, null);
            } catch (err) {
                ops.finish(false, errMsg(err) + "（进程可能已退出）", null, null);
            } finally {
                setBusy(false);
            }
        })();
    });
}

// ---------------------------------------------------------------- 应用设置卡片（规格 §9 覆盖项：应用内配置管理）
//
// GET/PUT /api/v1/settings（Bearer 令牌）。本卡片刻意不受 setWriteEnabled/fieldset.cfg 禁用逻辑约束：
// 它走 HTTP API、不依赖本机 systemd 单元——即使单元未安装，也可通过「服务器地址」覆盖管理远端实例。
// 密码类字段（proxy.password、processing.entrypointToken）为只写字段：服务端恒返回空值，
// 本面板不显示也不编辑其值，仅展示「已配置/未配置」状态（与 index.html 卡片内提示一致）。

// 字段表：type text/int/bool；min/max 为前端预校验，与服务端 coerceIn/@Min/@Max 镜像
//（ServerConfigService：memoryPoolMb 64-32768、enhancedMaxSizeMb 512-102400 等；服务端仍会兜底钳制）。
const SETTINGS_SECTIONS = [
    { key: "download", label: "下载（download）", fields: [
        { key: "path", label: "下载路径", type: "text", max: 255 },
        { key: "downloadDelay", label: "下载延迟（毫秒）", type: "int", min: 0 },
        { key: "downloadTimeout", label: "下载超时（毫秒）", type: "int", min: 0 },
        { key: "maxConcurrentGalleries", label: "并发漫画数（1-20）", type: "int", min: 1, max: 20 },
        { key: "maxConcurrentImages", label: "并发图片数（1-20）", type: "int", min: 1, max: 20 }
    ] },
    { key: "cache", label: "缓存（cache）", fields: [
        { key: "path", label: "缓存路径", type: "text", max: 255 },
        { key: "sizeMb", label: "磁盘缓存上限（MB）", type: "int", min: 1 },
        { key: "memoryPoolMb", label: "内存图片池上限（MB · 64-32768 · 热配置）", type: "int", min: 64, max: 32768 }
    ] },
    { key: "smb", label: "SMB（smb）", fields: [
        { key: "enabled", label: "启用 SMB 共享", type: "bool" }
    ] },
    { key: "security", label: "安全（security）", fields: [
        { key: "requireAuth", label: "启用认证（requireAuth）", type: "bool" },
        { key: "sessionTimeout", label: "会话超时（秒）", type: "int", min: 0 }
    ] },
    { key: "processing", label: "图像处理（processing）", fields: [
        { key: "enabled", label: "启用处理服务", type: "bool" },
        { key: "defaultType", label: "默认处理类型（如 UPSCALE_2X）", type: "text", max: 32 },
        { key: "outputFormat", label: "输出格式（如 png）", type: "text", max: 16 },
        { key: "outputQuality", label: "输出质量（1-100）", type: "int", min: 1, max: 100 },
        { key: "entrypointUrl", label: "EntryPoint 地址", type: "text", max: 255 },
        { key: "automationEnabled", label: "自动化处理", type: "bool" },
        { key: "periodicEnabled", label: "周期任务", type: "bool" },
        { key: "periodicIntervalMinutes", label: "周期间隔（分钟 · 15-10080）", type: "int", min: 15, max: 10080 },
        { key: "enhancedRetentionEnabled", label: "增强图留存清理", type: "bool" },
        { key: "enhancedMaxSizeMb", label: "增强图磁盘限额（MB · 512-102400）", type: "int", min: 512, max: 102400 }
    ] },
    { key: "proxy", label: "代理（proxy）", fields: [
        { key: "enabled", label: "启用代理", type: "bool" },
        { key: "type", label: "代理类型（如 http/socks5）", type: "text", max: 32 },
        { key: "host", label: "代理主机", type: "text", max: 255 },
        { key: "port", label: "代理端口（0-65535）", type: "int", min: 0, max: 65535 },
        { key: "username", label: "代理用户名", type: "text", max: 255 }
        // password 为只写字段：不渲染输入框，仅下方状态提示
    ] },
    { key: "metadata", label: "元数据巡检（metadata）", fields: [
        { key: "enabled", label: "启用元数据巡检", type: "bool" },
        { key: "intervalMinutes", label: "巡检间隔（分钟 · 360-525600）", type: "int", min: 360, max: 525600 },
        { key: "lookbackDays", label: "回溯天数（0-365）", type: "int", min: 0, max: 365 },
        { key: "commentRefreshDays", label: "评论刷新窗口（天 · 1-365）", type: "int", min: 1, max: 365 }
    ] }
];

// 只写状态提示字段：服务端仅返回「是否已配置」布尔，永不回传值本身
const SETTINGS_INFO_FLAGS = [
    { section: "processing", key: "entrypointTokenSet", label: "处理服务令牌", on: "已配置", off: "未配置" },
    { section: "proxy", key: "proxyPasswordSet", label: "代理密码", on: "已设置", off: "未设置" }
];

function setFieldId(sectionKey, fieldKey) {
    return "set-f-" + sectionKey + "-" + fieldKey;
}

function fmtSettingVal(v) {
    if (v === null || v === undefined) return "（未设置）";
    if (v === true) return "true";
    if (v === false) return "false";
    const s = String(v);
    return s === "" ? "（空）" : s;
}

function renderSettingsForm(data) {
    const wrap = $("set-fields");
    wrap.textContent = "";
    for (const sec of SETTINGS_SECTIONS) {
        const secData = data[sec.key] || {};
        wrap.appendChild(el("div", { class: "section-label", text: sec.label }));
        for (const f of sec.fields) {
            const raw = secData[f.key];
            const id = setFieldId(sec.key, f.key);
            const input = f.type === "bool"
                ? el("input", { type: "checkbox", id: id })
                : el("input", { type: f.type === "int" ? "number" : "text", id: id, class: "grow", style: "max-width:340px" });
            if (f.type === "bool") {
                input.checked = raw === true;
            } else {
                if (f.type === "int") {
                    if (f.min !== undefined) input.min = String(f.min);
                    if (f.max !== undefined) input.max = String(f.max);
                    input.step = "1";
                } else if (f.max !== undefined) {
                    input.maxLength = f.max;
                }
                input.value = raw === null || raw === undefined ? "" : String(raw);
            }
            wrap.appendChild(el("div", { class: "form-row" }, [
                el("label", { for: id, text: f.label }),
                input
            ]));
        }
        // 只写字段的状态提示（只读展示）
        for (const info of SETTINGS_INFO_FLAGS) {
            if (info.section !== sec.key) continue;
            wrap.appendChild(el("div", { class: "form-row" }, [
                el("label", { text: info.label + "（只写）" }),
                el("span", { class: "hint", text: secData[info.key] === true ? info.on : info.off })
            ]));
        }
    }
}

// 收集变更：逐输入框与 GET 到的原值比对，仅提交修改项（部分更新语义，规格 §7.1）。
// 返回 {body, changes}；校验失败返回 null（已写错误提示）。
function collectSettingsChanges() {
    const data = state.settings.data || {};
    const body = {};
    const changes = [];
    for (const sec of SETTINGS_SECTIONS) {
        const secData = data[sec.key] || {};
        for (const f of sec.fields) {
            const input = $(setFieldId(sec.key, f.key));
            if (!input) continue;
            const orig = secData[f.key];
            if (f.type === "bool") {
                const val = input.checked === true;
                if (val === (orig === true)) continue;
                body[sec.key] = body[sec.key] || {};
                body[sec.key][f.key] = val;
                changes.push(sec.key + "." + f.key + ": " + fmtSettingVal(orig) + " → " + fmtSettingVal(val));
                continue;
            }
            const txt = input.value.trim();
            if (f.type === "int") {
                if (txt === "") {
                    if (orig === null || orig === undefined) continue;  // 服务端未返回该字段且未填写：不提交
                    formMsg("set-msg", "error", f.label + "：不能为空。");
                    return null;
                }
                const val = Number(txt);
                if (!Number.isInteger(val)) {
                    formMsg("set-msg", "error", f.label + "：必须是整数。");
                    return null;
                }
                if (f.min !== undefined && val < f.min) {
                    formMsg("set-msg", "error", f.label + "：不能小于 " + f.min + "。");
                    return null;
                }
                if (f.max !== undefined && val > f.max) {
                    formMsg("set-msg", "error", f.label + "：不能大于 " + f.max + "。");
                    return null;
                }
                if (val === Number(orig)) continue;
                body[sec.key] = body[sec.key] || {};
                body[sec.key][f.key] = val;
                changes.push(sec.key + "." + f.key + ": " + fmtSettingVal(orig) + " → " + val);
            } else {
                const origTxt = orig === null || orig === undefined ? "" : String(orig);
                if (txt === origTxt) continue;
                body[sec.key] = body[sec.key] || {};
                body[sec.key][f.key] = txt;
                changes.push(sec.key + "." + f.key + ": " + fmtSettingVal(orig) + " → " + txt);
            }
        }
    }
    return { body, changes };
}

// 读取当前配置并渲染表单。silent=true 时不写提示（用于保存成功后的刷新）。
async function reloadSettings(silent) {
    const r = await getSettings(getToken());
    if (!r.ok) {
        if (!silent) {
            const why = r.reason === "auth"
                ? (r.message || "令牌缺失或已失效，请先「登录获取令牌」或在上方粘贴有效令牌。")
                : (r.message || "请求失败。");
            formMsg("set-conn-msg", "error", "读取失败：" + why);
        }
        return false;
    }
    state.settings.loaded = true;
    state.settings.data = r.data;
    renderSettingsForm(r.data);
    $("set-form-wrap").classList.remove("hidden");
    if (!silent) {
        formMsg("set-msg", "info", "已读取当前配置。修改字段后点「保存变更」；仅变更项会被提交。");
    }
    return true;
}

async function onSettingsSave() {
    if (state.busy || !state.settings.loaded) return;
    clearFormMsg("set-msg");
    const got = collectSettingsChanges();
    if (!got) return;
    if (!got.changes.length) {
        formMsg("set-msg", "info", "没有检测到变更。");
        return;
    }
    // 规格 §7.1：写操作前确认——展示全部变更项与将要执行的（打码）命令
    const ok = await confirmAction({
        title: "确认保存应用设置",
        warnings: [
            "保存后变更立即写入应用配置：热配置项（如内存图片池上限 cache.memoryPoolMb）无需重启即刻生效。",
            "「安全」段变更（启用认证、会话超时）会立即影响应用登录策略，请确认手中令牌可用后再操作。",
            "仅提交下方列出的变更项（部分更新语义），未修改的字段保持不变。"
        ],
        info: "目标接口：" + settingsUrl() + "；Bearer 令牌取自本浏览器 localStorage，仅经宿主机 curl argv 传递，展示命令中已打码。",
        diffTitle: "变更内容（" + got.changes.length + " 项）",
        diff: got.changes.map((s) => ({ t: "+", s: s })),
        commands: [displayPutCommand(got.body)],
        confirmLabel: "确认保存"
    });
    if (!ok) return;
    const saveBtn = $("btn-set-save");
    saveBtn.disabled = true;
    const ops = addOpsEntry("保存应用设置");
    const step = ops.addStep("PUT /api/v1/settings（" + got.changes.length + " 项变更）", displayPutCommand(got.body));
    try {
        const r = await putSettings(getToken(), got.body);
        if (r.ok) {
            step.setStatus("ok", "");
            ops.finish(true, "设置已保存：" + got.changes.length + " 项变更。", null, null);
            formMsg("set-msg", "info", "保存成功：" + got.changes.join("；") + "。正在重新读取配置…");
            await reloadSettings(true);
        } else {
            step.setStatus("fail", r.reason === "rejected" || r.reason === "auth" ? "HTTP " + (r.status || "?") : (r.reason || "error"));
            ops.finish(false, r.message || "保存失败。", null, null);
            formMsg("set-msg", "error", (r.reason === "auth" ? "令牌问题：" : r.reason === "rejected" ? "服务端拒绝：" : "保存失败：") + (r.message || "未知错误。"));
        }
    } catch (err) {
        step.setStatus("fail", errMsg(err));
        ops.finish(false, errMsg(err), null, null);
        formMsg("set-msg", "error", errMsg(err));
    } finally {
        saveBtn.disabled = false;
    }
}

function updateTokenState() {
    const t = getToken();
    const u = state.settings.username;
    $("set-token-state").textContent = t
        ? "令牌已保存" + (u ? "（用户 " + u + "）" : "") + " · 存于本浏览器 localStorage（键 av-admin-token）"
        : "未保存令牌";
}

function onSettingsServerChange() {
    const v = $("set-server").value.trim();
    const ok = setServerBase(v);
    if (!ok) {
        formMsg("set-conn-msg", "error", "服务器地址无效：应为 http(s)://主机[:端口] 的完整地址，或留空恢复自动检测。");
        return;
    }
    formMsg("set-conn-msg", "info", v
        ? "服务器地址已覆盖为：" + getServerBase()
        : "已恢复自动检测（http://127.0.0.1:<单元检测端口>）。");
}

async function onSettingsTest() {
    formMsg("set-conn-msg", "info", "正在测试 " + getServerBase() + " …");
    const h = await getHealth();
    if (!h.unavailable) {
        formMsg("set-conn-msg", "info", "连接成功：应用状态 " + (h.status || "?") + (h.version ? "，版本 " + h.version : "") + "（" + getServerBase() + "）。");
    } else if (h.reason === "down") {
        formMsg("set-conn-msg", "error", "应用无响应：" + getServerBase() + " 连接被拒绝或超时。请确认服务已启动，或检查上方服务器地址。");
    } else if (h.reason === "nocurl") {
        formMsg("set-conn-msg", "error", "宿主机缺少 curl，无法发起请求。");
    } else {
        formMsg("set-conn-msg", "error", "连接失败（" + (h.reason || "?") + "）：" + (h.error || ""));
    }
}

async function onSettingsLogin() {
    clearFormMsg("set-conn-msg");
    const u = $("set-username").value.trim();
    const p = $("set-password").value;
    if (!u) { formMsg("set-conn-msg", "error", "请输入用户名。"); return; }
    if (!p) { formMsg("set-conn-msg", "error", "请输入密码。"); return; }
    const btn = $("btn-set-login");
    btn.disabled = true;
    try {
        const r = await apiLogin(u, p);
        if (r.ok) {
            setToken(r.token);
            $("set-token").value = r.token;
            $("set-password").value = "";
            state.settings.username = r.username;
            updateTokenState();
            formMsg("set-conn-msg", "info", "登录成功：用户 " + r.username + "，令牌已保存到本浏览器。现在可以点「读取配置」。");
        } else if (r.reason === "locked") {
            formMsg("set-conn-msg", "error", "登录被锁定：" + (r.message || "请稍后再试。"));
        } else if (r.reason === "auth") {
            formMsg("set-conn-msg", "error", "登录失败：" + (r.message || "用户名或密码错误。"));
        } else {
            formMsg("set-conn-msg", "error", "登录失败：" + (r.message || "请求失败。"));
        }
    } catch (err) {
        formMsg("set-conn-msg", "error", errMsg(err));
    } finally {
        btn.disabled = false;
    }
}

function initSettingsCard() {
    // 服务器地址：恢复 localStorage 覆盖；无覆盖时留空（placeholder 说明自动检测）
    restoreServerBase();
    const autoBase = "http://127.0.0.1:" + getPort().port;
    const base = getServerBase();
    if (base !== autoBase) $("set-server").value = base;
    $("set-token").value = getToken();
    updateTokenState();

    $("set-server").addEventListener("change", onSettingsServerChange);
    $("set-token").addEventListener("input", () => {
        setToken($("set-token").value.trim());
        updateTokenState();
    });
    $("btn-set-login").addEventListener("click", onSettingsLogin);
    $("btn-set-test").addEventListener("click", onSettingsTest);
    $("btn-set-load").addEventListener("click", () => { clearFormMsg("set-msg"); reloadSettings(false); });
    $("btn-set-clear").addEventListener("click", () => {
        clearToken();
        $("set-token").value = "";
        state.settings.username = null;
        updateTokenState();
        formMsg("set-conn-msg", "info", "令牌已从本浏览器清除。已加载的配置仍显示，但保存将需要重新登录。");
    });
    $("btn-set-save").addEventListener("click", onSettingsSave);
}

// ---------------------------------------------------------------- 事件绑定与启动

function bindEvents() {
    $("btn-start").addEventListener("click", () => svcAction("start"));
    $("btn-stop").addEventListener("click", () => svcAction("stop"));
    $("btn-restart").addEventListener("click", () => svcAction("restart"));
    $("btn-kill9").addEventListener("click", kill9);

    $("mem-form").addEventListener("submit", onMemSubmit);
    $("mem-xmx-preset").addEventListener("change", (ev) => {
        state.memFormTouched = true;
        $("mem-custom-row").classList.toggle("hidden", ev.target.value !== "custom");
    });
    $("mem-custom-num").addEventListener("input", () => { state.memFormTouched = true; });
    $("mem-custom-unit").addEventListener("change", () => { state.memFormTouched = true; });
    $("mem-xms").addEventListener("input", () => { state.memFormTouched = true; });

    $("dd-form").addEventListener("submit", onDdSubmit);
    $("dd-newpath").addEventListener("input", () => { /* 输入过程不探测，提交时统一校验 */ });

    $("user-form").addEventListener("submit", onUserSubmit);
    $("user-new").addEventListener("input", () => { state.userFormTouched = true; });
    $("user-newgroup").addEventListener("input", () => { state.userFormTouched = true; });

    initSettingsCard();
}

boot();
