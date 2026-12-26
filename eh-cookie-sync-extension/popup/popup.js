/**
 * popup/popup.js — popup logic (ESM).
 *
 * The popup is deliberately thin: all real work (cookie reads, login,
 * permission-gated fetches to the server) happens in the background service
 * worker via chrome.runtime messages. The one chrome API that MUST run here
 * is chrome.permissions.request — it needs the user-gesture context of the
 * 保存配置 click, and it must be called synchronously (no await before it).
 *
 * SECURITY: the password field is never prefilled; a saved password is only
 * indicated by the placeholder. Nothing here logs values.
 */

import { normalizeServerUrl } from '../lib/core.js';

const $ = (id) => document.getElementById(id);

const els = {
  serverUrl: $('serverUrl'),
  username: $('username'),
  password: $('password'),
  autoSync: $('autoSync'),
  saveBtn: $('saveBtn'),
  syncBtn: $('syncBtn'),
  msg: $('msg'),
  lastSync: $('lastSync'),
  lastNote: $('lastNote'),
  ehState: $('ehState'),
};

/** Last state snapshot from the service worker (for sync comparisons). */
let lastState = null;

function send(msg) {
  return chrome.runtime.sendMessage(msg);
}

function showMsg(text, kind) {
  if (!text) {
    els.msg.hidden = true;
    els.msg.textContent = '';
    return;
  }
  els.msg.hidden = false;
  els.msg.textContent = text;
  els.msg.className = 'msg' + (kind ? ' ' + kind : '');
}

function fmtTime(ms) {
  try {
    return new Date(ms).toLocaleString('zh-CN', { hour12: false });
  } catch {
    return String(ms);
  }
}

function renderStatus(s) {
  const st = (s && s.status) || {};
  const line = els.lastSync;
  if (st.lastError) {
    line.textContent = `错误：${st.lastError}`;
    line.className = 'line err';
  } else if (st.lastSyncAt) {
    line.textContent = `上次同步：${fmtTime(st.lastSyncAt)} · 导入 ${st.lastImported || 0} 条 Cookie`;
    line.className = 'line ok';
  } else {
    line.textContent = '上次同步：尚未同步';
    line.className = 'line';
  }

  if (st.lastNote) {
    els.lastNote.hidden = false;
    els.lastNote.textContent = `备注：${st.lastNote}`;
  } else {
    els.lastNote.hidden = true;
    els.lastNote.textContent = '';
  }

  const eh = (s && s.eh) || {};
  const parts = [];
  parts.push(
    eh.hasIdentity
      ? '身份 Cookie（ipb_member_id / ipb_pass_hash）：已检测到 ✓'
      : '身份 Cookie（ipb_member_id / ipb_pass_hash）：未检测到 — 请先登录 e-hentai.org 或 exhentai.org',
  );
  parts.push(eh.hasIgneous ? 'igneous：已检测到 ✓' : 'igneous：未检测到（仅浏览过 e-hentai.org 时属正常）');
  if (Array.isArray(eh.cookieNames) && eh.cookieNames.length > 0) {
    parts.push(`将同步的 Cookie（${eh.cookieNames.length} 项）：${eh.cookieNames.join(', ')}`);
  }
  els.ehState.textContent = '浏览器 EH 登录状态 — ' + parts.join('；');
}

async function refresh() {
  try {
    const s = await send({ type: 'get-state' });
    lastState = s;
    els.serverUrl.value = (s.config && s.config.serverUrl) || '';
    els.username.value = (s.config && s.config.username) || '';
    // Never prefill the password.
    els.password.value = '';
    els.password.placeholder =
      s.config && s.config.hasPassword
        ? '已保存（留空则保持不变）'
        : '请输入（服务器开启登录时必填）';
    els.autoSync.checked = !!s.autoSyncEnabled;
    renderStatus(s);
  } catch (err) {
    showMsg('无法读取扩展状态，请重新打开弹窗。', 'err');
  }
}

function setBusy(busy) {
  els.saveBtn.disabled = busy;
  els.syncBtn.disabled = busy;
}

async function onSaveClick() {
  showMsg('');
  const norm = normalizeServerUrl(els.serverUrl.value);
  if (!norm.ok) {
    showMsg(norm.error, 'err');
    return;
  }

  // Request host permission for the server origin FIRST, synchronously in the
  // click gesture (Chrome shows an approval prompt when not already granted).
  let granted = false;
  try {
    granted = await chrome.permissions.request({ origins: [norm.pattern] });
  } catch {
    granted = false;
  }
  if (!granted) {
    showMsg('未获得服务器访问权限，无法保存。请在弹出的权限提示中点击「允许」。', 'err');
    return;
  }

  // Drop the permission for the OLD origin when the server URL changed.
  const prevUrl = lastState && lastState.config ? lastState.config.serverUrl : '';
  if (prevUrl && prevUrl !== norm.url) {
    const oldNorm = normalizeServerUrl(prevUrl);
    if (oldNorm.ok) {
      try {
        await chrome.permissions.remove({ origins: [oldNorm.pattern] });
      } catch {
        // best effort — stale permission is harmless
      }
    }
  }

  setBusy(true);
  showMsg('正在保存并测试连接…');
  try {
    const res = await send({
      type: 'save-config',
      payload: {
        serverUrl: norm.url,
        username: els.username.value.trim(),
        password: els.password.value || null, // empty = keep stored password
      },
    });
    if (res && res.ok && !res.testFailed) showMsg(res.message || '已保存。', 'ok');
    else if (res) showMsg(res.message || '保存失败。', res.testFailed ? 'err' : 'ok');
    else showMsg('保存失败：后台无响应。', 'err');
  } catch {
    showMsg('保存失败：后台无响应。', 'err');
  } finally {
    setBusy(false);
    els.password.value = '';
    await refresh();
  }
}

async function onSyncClick() {
  showMsg('');
  setBusy(true);
  showMsg('正在同步…');
  try {
    const res = await send({ type: 'sync-now' });
    if (res && res.ok) showMsg(res.message || '同步成功。', 'ok');
    else if (res && res.message) showMsg(res.message, 'err');
    else showMsg('同步失败：后台无响应。', 'err');
  } catch {
    showMsg('同步失败：后台无响应。', 'err');
  } finally {
    setBusy(false);
    await refresh();
  }
}

async function onAutoChange() {
  try {
    await send({ type: 'set-auto', enabled: els.autoSync.checked });
  } catch {
    // non-fatal
  }
}

els.saveBtn.addEventListener('click', onSaveClick);
els.syncBtn.addEventListener('click', onSyncClick);
els.autoSync.addEventListener('change', onAutoChange);

refresh();