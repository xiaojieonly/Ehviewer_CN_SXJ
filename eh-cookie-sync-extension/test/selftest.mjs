/**
 * test/selftest.mjs — node self-test for lib/core.js. Zero dependencies.
 *
 * Run: node test/selftest.mjs   (or: npm test)
 *
 * Covers: cookie-text builder (format, filtering, dedupe, priority order),
 * 16384-char cap truncation with priority retention, change fingerprinting,
 * auto-push decision table, response interpretation (sync + login), and
 * server-URL normalization / permission patterns.
 */

import assert from 'node:assert/strict';
import {
  EH_COOKIE_ATTRIBUTE_NAMES,
  MAX_COOKIE_TEXT,
  MIN_PUSH_INTERVAL_MS,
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
} from '../lib/core.js';

let passed = 0;
const failures = [];

async function test(name, fn) {
  try {
    await fn();
    passed++;
    console.log(`  ok  ${name}`);
  } catch (err) {
    failures.push({ name, err });
    console.error(`FAIL  ${name}\n      ${err && err.message}`);
  }
}

const ck = (name, value, domain = 'exhentai.org') => ({ name, value, domain });

// --- constants ---------------------------------------------------------------

await test('constants match the server contract', () => {
  assert.equal(MAX_COOKIE_TEXT, 16384);
  assert.equal(MIN_PUSH_INTERVAL_MS, 10 * 60 * 1000);
  for (const n of EH_COOKIE_ATTRIBUTE_NAMES) assert.equal(n, n.toLowerCase());
});

// --- isEhCookieDomain --------------------------------------------------------

await test('isEhCookieDomain: exact + subdomains true, lookalikes false', () => {
  assert.equal(isEhCookieDomain('e-hentai.org'), true);
  assert.equal(isEhCookieDomain('.exhentai.org'), true);
  assert.equal(isEhCookieDomain('forums.e-hentai.org'), true);
  assert.equal(isEhCookieDomain('www.exhentai.org'), true);
  assert.equal(isEhCookieDomain('E-HENTAI.ORG'), true); // case-insensitive
  assert.equal(isEhCookieDomain('notexhentai.org'), false); // dot-boundary
  assert.equal(isEhCookieDomain('exhentai.org.evil.com'), false);
  assert.equal(isEhCookieDomain('e-hentai.org.evil.net'), false);
  assert.equal(isEhCookieDomain(''), false);
  assert.equal(isEhCookieDomain(null), false);
  assert.equal(isEhCookieDomain(undefined), false);
});

// --- prepareCookies ------------------------------------------------------------

await test('prepareCookies: filters cf_clearance, attribute names, empties; dedupes', () => {
  const prepared = prepareCookies([
    ck('ipb_member_id', '12345'),
    ck('cf_clearance', 'should-be-dropped'),
    ck('CF_Clearance', 'also-dropped-case-insensitive'),
    ck('path', '/'), // attribute-like name
    ck('Secure', ''), // empty value
    ck('', 'x'), // empty name
    ck('ipb_member_id', 'dup-ignored'), // duplicate name → first wins
    ck(' igneous ', ' abc '), // trimmed
    ck('sk', 'P1t2s3'),
    { name: 'x', value: 'y', domain: 'evil.com' }, // non-EH domain → dropped
  ]);
  const names = prepared.map((c) => c.name);
  assert.deepEqual(names, ['ipb_member_id', 'igneous', 'sk']);
  assert.equal(prepared[0].value, '12345');
  assert.equal(prepared[1].value, 'abc'); // trimmed
});

await test('prepareCookies: priority order first, then alphabetical', () => {
  const prepared = prepareCookies([
    ck('zzz', '1'),
    ck('igneous', 'g'),
    ck('aaa', 'a'),
    ck('ipb_pass_hash', 'p'),
    ck('ipb_member_id', 'm'),
  ]);
  assert.deepEqual(
    prepared.map((c) => c.name),
    ['ipb_member_id', 'ipb_pass_hash', 'igneous', 'aaa', 'zzz'],
  );
});

// --- hasIdentityCookies ---------------------------------------------------------

await test('hasIdentityCookies: requires BOTH identity cookies', () => {
  assert.equal(hasIdentityCookies([ck('ipb_member_id', '1'), ck('ipb_pass_hash', '2')]), true);
  assert.equal(hasIdentityCookies([ck('ipb_member_id', '1'), ck('igneous', 'g')]), false);
  assert.equal(hasIdentityCookies([ck('ipb_pass_hash', '2')]), false);
  assert.equal(hasIdentityCookies([]), false);
  assert.equal(hasIdentityCookies(null), false);
});

// --- buildCookieText -------------------------------------------------------------

await test('buildCookieText: "name=value; name2=value2" in priority order', () => {
  const built = buildCookieText([
    ck('igneous', 'ghi'),
    ck('ipb_pass_hash', 'abc'),
    ck('ipb_member_id', '123'),
  ]);
  assert.equal(built.text, 'ipb_member_id=123; ipb_pass_hash=abc; igneous=ghi');
  assert.equal(built.truncated, false);
  assert.deepEqual(built.dropped, []);
});

await test('buildCookieText: keeps values containing "=" intact', () => {
  const built = buildCookieText([ck('tok', 'a=b=c'), ck('ipb_member_id', '1')]);
  assert.equal(built.text, 'ipb_member_id=1; tok=a=b=c');
});

await test('buildCookieText: truncation under 16384 keeps identity cookies, drops low priority', () => {
  const cookies = [
    ck('ipb_member_id', '1234567890'),
    ck('ipb_pass_hash', 'a'.repeat(64)),
    ck('igneous', 'b'.repeat(40)),
    ck('junk_big', 'x'.repeat(20000)), // oversized → must be dropped
    ck('aaa', 'y'.repeat(9000)), // filler near the cap
    ck('bbb', 'z'.repeat(9000)), // filler → won't fit after aaa
  ];
  const built = buildCookieText(cookies);
  assert.ok(built.text.length <= MAX_COOKIE_TEXT, `text length ${built.text.length} > cap`);
  assert.ok(built.text.startsWith('ipb_member_id='), 'identity cookie must survive first');
  assert.ok(built.text.includes('ipb_pass_hash='));
  assert.ok(built.text.includes('igneous='));
  assert.ok(built.dropped.includes('junk_big'));
  assert.ok(built.truncated);
  assert.equal(built.hardTruncated, false);
  // re-parsing the text yields only kept names
  const kept = built.text.split('; ').map((p) => p.slice(0, p.indexOf('=')));
  assert.ok(!kept.includes('junk_big'));
});

await test('buildCookieText: oversized single top cookie is hard-truncated, never empty', () => {
  const built = buildCookieText([ck('ipb_member_id', 'q'.repeat(30000))]);
  assert.equal(built.text.length, MAX_COOKIE_TEXT);
  assert.equal(built.hardTruncated, true);
  assert.ok(built.text.startsWith('ipb_member_id=qqq'));
});

await test('buildCookieText: empty input → empty text, no truncation', () => {
  const built = buildCookieText([]);
  assert.equal(built.text, '');
  assert.equal(built.truncated, false);
});

// --- fingerprintCookies -------------------------------------------------------------

await test('fingerprintCookies: order-independent, deduped, value-sensitive', async () => {
  const setA = [ck('ipb_member_id', '1'), ck('ipb_pass_hash', '2'), ck('igneous', '3')];
  const setB = [ck('igneous', '3'), ck('ipb_pass_hash', '2'), ck('ipb_member_id', '1')];
  const setDup = [...setA, ck('ipb_member_id', '1'), ck('igneous', '3')]; // cross-domain dupes
  const fpA = await fingerprintCookies(setA);
  assert.equal(fpA, await fingerprintCookies(setB));
  assert.equal(fpA, await fingerprintCookies(setDup));
  assert.match(fpA, /^[0-9a-f]{64}$/);
  // igneous rotation changes the fingerprint
  const setRotated = [ck('ipb_member_id', '1'), ck('ipb_pass_hash', '2'), ck('igneous', '4')];
  assert.notEqual(fpA, await fingerprintCookies(setRotated));
  // identity change changes it too
  assert.notEqual(
    fpA,
    await fingerprintCookies([ck('ipb_member_id', '9'), ck('ipb_pass_hash', '2'), ck('igneous', '3')]),
  );
});

await test('fingerprintCookies: ignores non-identity cookies; null when nothing relevant', async () => {
  const base = [ck('ipb_member_id', '1'), ck('ipb_pass_hash', '2')];
  const withNoise = [...base, ck('sk', 'noise'), ck('cf_clearance', 'x')];
  assert.equal(await fingerprintCookies(base), await fingerprintCookies(withNoise));
  assert.equal(await fingerprintCookies([ck('sk', 'only')]), null);
  assert.equal(await fingerprintCookies([]), null);
});

// --- shouldAutoPush -------------------------------------------------------------------

const baseInput = {
  now: 1_000_000,
  enabled: true,
  hasServer: true,
  hasIdentity: true,
  fingerprint: 'fp1',
  lastFingerprint: 'fp0',
  lastPushAt: 0,
  backoffUntil: 0,
};

await test('shouldAutoPush: decision table', () => {
  assert.deepEqual(shouldAutoPush({ ...baseInput, hasServer: false }), { push: false, reason: 'no-server' });
  assert.deepEqual(shouldAutoPush({ ...baseInput, enabled: false }), { push: false, reason: 'auto-disabled' });
  assert.deepEqual(shouldAutoPush({ ...baseInput, hasIdentity: false }), { push: false, reason: 'no-identity' });
  assert.deepEqual(shouldAutoPush({ ...baseInput, backoffUntil: baseInput.now + 1 }), { push: false, reason: 'backoff' });
  assert.deepEqual(shouldAutoPush({ ...baseInput, fingerprint: 'fp0', lastFingerprint: 'fp0' }), { push: false, reason: 'unchanged' });
  assert.deepEqual(shouldAutoPush({ ...baseInput, fingerprint: null }), { push: false, reason: 'unchanged' });
  assert.deepEqual(
    shouldAutoPush({ ...baseInput, lastPushAt: baseInput.now - 60_000 }),
    { push: false, reason: 'interval' },
  );
  assert.deepEqual(shouldAutoPush(baseInput), { push: true, reason: 'changed' });
  // exactly at the interval boundary → push allowed
  assert.deepEqual(
    shouldAutoPush({ ...baseInput, lastPushAt: baseInput.now - MIN_PUSH_INTERVAL_MS }),
    { push: true, reason: 'changed' },
  );
  // first-ever push (no lastFingerprint, no lastPushAt)
  assert.deepEqual(
    shouldAutoPush({ ...baseInput, lastFingerprint: null, lastPushAt: 0 }),
    { push: true, reason: 'changed' },
  );
});

// --- interpretSyncResponse --------------------------------------------------------------

await test('interpretSyncResponse: 200 + imported>0 → success', () => {
  const v = interpretSyncResponse(200, { success: true, message: 'Imported 3 cookie(s)', imported: 3 });
  assert.equal(v.kind, 'success');
  assert.equal(v.ok, true);
  assert.equal(v.imported, 3);
});

await test('interpretSyncResponse: 200 without imported>0 → unexpected', () => {
  assert.equal(interpretSyncResponse(200, { success: true, imported: 0 }).kind, 'unexpected');
  assert.equal(interpretSyncResponse(200, null).kind, 'unexpected');
  assert.equal(interpretSyncResponse(200, { success: false, message: 'x', imported: 0 }).kind, 'unexpected');
});

await test('interpretSyncResponse: 400 / 401 / 429 / 5xx map correctly', () => {
  const bad = interpretSyncResponse(400, { success: false, message: 'No usable site cookies found in the pasted text', imported: 0 });
  assert.equal(bad.kind, 'bad-request');
  assert.equal(bad.ok, false);
  assert.match(bad.message, /No usable site cookies/);
  assert.equal(interpretSyncResponse(401, { success: false }).kind, 'unauthorized');
  const rl = interpretSyncResponse(429, { success: false, message: 'Too many login attempts. Try again later.', imported: 0 });
  assert.equal(rl.kind, 'rate-limited');
  assert.equal(interpretSyncResponse(500, null).kind, 'server-error');
  assert.equal(interpretSyncResponse(503, { message: 'down' }).message, 'down');
});

await test('networkVerdict: shape', () => {
  const v = networkVerdict('请求超时');
  assert.equal(v.kind, 'network');
  assert.equal(v.ok, false);
  assert.equal(v.message, '请求超时');
});

// --- interpretLoginResponse ----------------------------------------------------------------

await test('interpretLoginResponse: success / failure / rate-limit', () => {
  const ok = interpretLoginResponse(200, { success: true, message: '登录成功', token: 'abc', username: 'u' });
  assert.equal(ok.ok, true);
  assert.equal(ok.token, 'abc');
  assert.equal(interpretLoginResponse(200, { success: true, message: 'x' }).ok, false); // no token
  const bad = interpretLoginResponse(400, { success: false, message: 'Invalid username or password' });
  assert.equal(bad.ok, false);
  assert.equal(bad.rateLimited, false);
  assert.match(bad.message, /Invalid username/);
  assert.equal(interpretLoginResponse(429, { message: 'Too many' }).rateLimited, true);
  assert.equal(interpretLoginResponse(500, null).ok, false);
});

// --- normalizeServerUrl ---------------------------------------------------------------------

await test('normalizeServerUrl: scheme prepend, trim, origin + pattern', () => {
  const a = normalizeServerUrl('http://192.168.1.50:8081');
  assert.equal(a.ok, true);
  assert.equal(a.url, 'http://192.168.1.50:8081');
  assert.equal(a.pattern, 'http://192.168.1.50:8081/*');

  const b = normalizeServerUrl('  192.168.1.50:8081/  ');
  assert.equal(b.ok, true);
  assert.equal(b.url, 'http://192.168.1.50:8081');

  const c = normalizeServerUrl('https://nas.example.com');
  assert.equal(c.ok, true);
  assert.equal(c.url, 'https://nas.example.com');

  const d = normalizeServerUrl('http://192.168.1.5:8081/some/path');
  assert.equal(d.url, 'http://192.168.1.5:8081'); // path dropped
});

await test('normalizeServerUrl: rejects garbage', () => {
  assert.equal(normalizeServerUrl('').ok, false);
  assert.equal(normalizeServerUrl('   ').ok, false);
  assert.equal(normalizeServerUrl(null).ok, false);
  assert.equal(normalizeServerUrl('ftp://files.example.com').error, '仅支持 HTTP/HTTPS 协议');
  assert.equal(normalizeServerUrl('http://').ok, false);
  assert.equal(normalizeServerUrl('not a url at all !!').ok, false);
});

await test('serverPermissionPattern: null for invalid input', () => {
  assert.equal(serverPermissionPattern('http://10.0.0.2:8081'), 'http://10.0.0.2:8081/*');
  assert.equal(serverPermissionPattern('nope!!'), null);
});

// --- report ----------------------------------------------------------------------------

console.log(`\n${passed} passed, ${failures.length} failed`);
if (failures.length > 0) {
  for (const f of failures) console.error(`  FAILED: ${f.name}`);
  process.exitCode = 1;
}