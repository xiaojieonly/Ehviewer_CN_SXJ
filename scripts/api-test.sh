#!/bin/bash
# WebUI API 综合测试 — auth-off 与 auth-on 两阶段
# 用法: bash api-test.sh <base_url> <phase_name> <data_dir>
#   phase_name: "auth-off" | "auth-on"
#   data_dir:   保留参数（当前未使用；为将来按 data-dir 定制断言预留）
# 环境变量:
#   AUTHREQ             期望的 authRequired 值（"false"/"true"），须与被测实例一致
#   AV_EXPECTED_VERSION 覆盖期望版本号；缺省从仓库 gradle.properties 的 webVersion 推导
#   AV_TMP_DIR          备份产物目录（默认 /tmp/av-api-test，自动创建）
set -u
BASE="$1"; PHASE="$2"; DATA="$3"
PASS=0; FAIL=0; FAILED_NAMES=()

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
EXPECTED_VERSION="${AV_EXPECTED_VERSION:-$(sed -n 's/^webVersion=//p' "$SCRIPT_DIR/../gradle.properties" 2>/dev/null | head -1)}"
TMP_DIR="${AV_TMP_DIR:-/tmp/av-api-test}"
mkdir -p "$TMP_DIR"

ck() { # ck <name> <expected_http> <curl_args...>
  local name="$1" expect="$2"; shift 2
  local code body
  body=$(curl -s -m 15 -w '\n%{http_code}' "$@" 2>/dev/null)
  code=$(echo "$body" | tail -1)
  body=$(echo "$body" | sed '$d')
  if [ "$code" = "$expect" ]; then PASS=$((PASS+1)); echo "  ✓ $name ($code)";
  else FAIL=$((FAIL+1)); FAILED_NAMES+=("$name"); echo "  ✗ $name: expect $expect got $code"; echo "    body: $(echo "$body" | head -c 300)"; fi
}
jq_get() { echo "$1" | python3 -c "import json,sys
try:
  d=json.load(sys.stdin)
except Exception:
  print('__BADJSON__'); sys.exit()
import functools
for k in '$2'.split('.'):
  if isinstance(d, dict) and k in d: d=d[k]
  elif isinstance(d, list) and k.isdigit(): d=d[int(k)]
  else: print('__MISSING__'); sys.exit()
print('' if d is None else (d if not isinstance(d,(dict,list)) else json.dumps(d)))"; }
jcheck() { # jcheck <name> <actual_json> <jqpath> <expect>（布尔值大小写不敏感）
  local name="$1" actual="$2" path="$3" expect="$4" got
  got=$(jq_get "$actual" "$path")
  if [ "$(echo "$got" | tr 'A-Z' 'a-z')" = "$(echo "$expect" | tr 'A-Z' 'a-z')" ]; then PASS=$((PASS+1)); echo "  ✓ $name ($path=$got)";
  else FAIL=$((FAIL+1)); FAILED_NAMES+=("$name"); echo "  ✗ $name: $path expect $expect got $got"; fi
}
contains() { # contains <name> <haystack> <needle>
  if echo "$2" | grep -qF "$3"; then PASS=$((PASS+1)); echo "  ✓ $1";
  else FAIL=$((FAIL+1)); FAILED_NAMES+=("$1"); echo "  ✗ $1: missing '$3' in $(echo "$2" | head -c 200)"; fi
}
section() { echo ""; echo "== [$PHASE] $1 =="; }

section "基础"
ck "health 200" 200 "$BASE/api/v1/health"
H=$(curl -s -m 15 "$BASE/api/v1/health")
jcheck "health version=$EXPECTED_VERSION" "$H" "version" "$EXPECTED_VERSION"
# observability.md §2.3 rev.1.1: galleryApi 为 informational-only，不参与聚合，
# 故 database+diskCache UP 时整体恒为 UP（galleryApi 自身 DOWN/UP 均不改变结论）。
jcheck "health status UP (galleryApi informational)" "$H" "status" "UP"
ck "metrics 200" 200 "$BASE/api/v1/metrics"
ck "auth/status 200" 200 "$BASE/api/v1/auth/status"
S=$(curl -s -m 15 "$BASE/api/v1/auth/status")
jcheck "authRequired=$AUTHREQ" "$S" "authRequired" "$AUTHREQ"

section "M-3 CORS / M-4 安全头"
ck "OPTIONS preflight 200" 200 -X OPTIONS -H "Origin: http://localhost:3000" -H "Access-Control-Request-Method: GET" "$BASE/api/v1/auth/status"
ACAO=$(curl -s -m 15 -D - -o /dev/null -H "Origin: http://localhost:3000" "$BASE/api/v1/auth/status" | grep -i "^access-control-allow-origin:" | tr -d '\r')
contains "CORS localhost origin reflected" "$ACAO" "localhost"
ACAO2=$(curl -s -m 15 -D - -o /dev/null -H "Origin: http://evil.example" "$BASE/api/v1/auth/status" | grep -i "^access-control-allow-origin:" | tr -d '\r')
if [ -z "$ACAO2" ]; then PASS=$((PASS+1)); echo "  ✓ CORS evil origin not reflected"; else FAIL=$((FAIL+1)); FAILED_NAMES+=("CORS-evil"); echo "  ✗ CORS evil origin reflected: $ACAO2"; fi
HDRS=$(curl -s -m 15 -D - -o /dev/null "$BASE/api/v1/health")
contains "X-Frame-Options DENY" "$HDRS" "X-Frame-Options: DENY"
contains "CSP header" "$HDRS" "Content-Security-Policy"
contains "X-Content-Type-Options" "$HDRS" "X-Content-Type-Options: nosniff"

section "M-6 统一错误 envelope"
E404=$(curl -s -m 15 "$BASE/api/v1/no-such-route")
jcheck "404 envelope code" "$E404" "error.code" "NOT_FOUND"
TID=$(jq_get "$E404" "error.traceId")
[ "$TID" != "__MISSING__" ] && [ "$TID" != "" ] && { PASS=$((PASS+1)); echo "  ✓ 404 traceId present ($TID)"; } || { FAIL=$((FAIL+1)); echo "  ✗ 404 traceId missing"; }
E405=$(curl -s -m 15 -X POST "$BASE/api/v1/auth/status")
jcheck "405 envelope code" "$E405" "error.code" "METHOD_NOT_ALLOWED"
E400=$(curl -s -m 15 -X POST "$BASE/api/v1/favorite/add" -H 'content-type: application/json' -d '{"gid":0,"token":"x"}')
jcheck "400 validation envelope" "$E400" "error.code" "VALIDATION_ERROR"

section "E2E-1/N-3/E2E-8 preferences (v4 服务器到达戳)"
PUSH0=$(curl -s -m 15 -X POST "$BASE/api/v1/sync/push" -H 'content-type: application/json' -d '{"deviceId":"api-test-1","timestamp":1755000000000,"entities":{"preferences":{"preferences":"{\"general\":{\"theme\":\"dark\",\"foreignKey\":true},\"mystery\":42}","lastModified":1755000000000,"deviceId":"api-test-1"}}}')
jcheck "push prefs success" "$PUSH0" "success" "True"
ck "GET /preferences 200 (异构串容错)" 200 "$BASE/api/v1/preferences"
PREF=$(curl -s -m 15 "$BASE/api/v1/preferences")
jcheck "pref theme=dark 生效" "$PREF" "general.theme" "dark"
# N-3 LWW（v4 到达戳，sync-conflict-rules §5.1 / ADR 0006 D1）：客户端上送
# lastModified 不参与仲裁，后到达的 push 胜。带更旧客户端戳的 push 同样后到胜。
curl -s -m 15 -X POST "$BASE/api/v1/sync/push" -H 'content-type: application/json' -d '{"deviceId":"api-test-1","timestamp":1755000000001,"entities":{"preferences":{"preferences":"{\"general\":{\"theme\":\"light\"}}","lastModified":1754000000000,"deviceId":"api-test-1"}}}' > /dev/null
PREF2=$(curl -s -m 15 "$BASE/api/v1/preferences")
jcheck "到达戳: 后到胜 (theme light)" "$PREF2" "general.theme" "light"
# E2E-8（v4）: pull 返回服务器到达戳，而非客户端上送值（客户端戳不落库）。
PL=$(curl -s -m 15 "$BASE/api/v1/sync/pull?since=0")
echo "$PL" | python3 -c "
import json, sys
try:
    p = json.load(sys.stdin)['entities']['preferences']
except Exception:
    sys.exit(1)
lm = p.get('lastModified')
ok = isinstance(lm, int) and lm > 1755000000000 and lm != 1754000000000
sys.exit(0 if ok else 1)
" && { PASS=$((PASS+1)); echo "  ✓ preferences lastModified=服务器到达戳 (E2E-8 v4)"; } || { FAIL=$((FAIL+1)); FAILED_NAMES+=("preferences lastModified=服务器到达戳 (E2E-8 v4)"); echo "  ✗ preferences E2E-8: 期望服务器到达戳(>1755000000000 且非客户端值) got $(jq_get "$PL" "entities.preferences.lastModified")"; }
# 恢复 dark（到达戳下后到胜）供后续读回。
curl -s -m 15 -X POST "$BASE/api/v1/sync/push" -H 'content-type: application/json' -d '{"deviceId":"api-test-1","timestamp":1755000000002,"entities":{"preferences":{"preferences":"{\"general\":{\"theme\":\"dark\",\"foreignKey\":true},\"mystery\":42}","lastModified":1755000000002,"deviceId":"api-test-1"}}}' > /dev/null
jcheck "preferences 恢复 theme=dark" "$(curl -s -m 15 "$BASE/api/v1/preferences")" "general.theme" "dark"

section "同步域: H-3/N-1/M-13/M-14/E2E-4"
# 全实体 push（各类型字段透传；lastModified=0 的边界记录稍后单独推）
PUSH1=$(curl -s -m 15 -X POST "$BASE/api/v1/sync/push" -H 'content-type: application/json' -d '{"deviceId":"api-test-1","timestamp":1755000000010,"entities":{
 "favorites":[{"gid":1001,"token":"t1","title":"Fav One","category":512,"rating":4,"rated":true,"simpleTags":"a;b","pages":5,"favoriteSlot":2,"lastModified":1755000000010,"deviceId":"api-test-1"}],
 "history":[{"gid":2001,"token":"t2","title":"Hist One","category":2,"rating":0,"rated":false,"mode":9,"time":1755000000011,"lastModified":1755000000011,"deviceId":"api-test-1"}],
 "downloads":[{"gid":3001,"token":"t3","title":"Dl One","category":0,"state":2,"legacy":0,"total":10,"finished":5,"label":"SmokeLabel","time":1755000000012,"lastModified":1755000000012,"deviceId":"api-test-1"}],
 "bookmarks":[{"gid":4001,"token":"t4","title":"Bm One","page":7,"lastModified":1755000000013,"deviceId":"api-test-1"}],
 "filters":[{"mode":0,"text":"ft","enabled":true,"lastModified":1755000000014,"deviceId":"api-test-1"}],
 "quickSearches":[{"name":"qs","mode":0,"category":0,"keyword":"sakura","time":1755000000015,"lastModified":1755000000015,"deviceId":"api-test-1"}],
 "downloadLabels":[{"label":"SmokeLabel","time":1755000000016,"lastModified":1755000000016,"deviceId":"api-test-1"}]
}}')
jcheck "push 7实体 success" "$PUSH1" "success" "True"
PULL=$(curl -s -m 15 "$BASE/api/v1/sync/pull?since=0")
# （H-3 同族：契约不承诺 pull 顺序——@Index 后 SQLite 行序可变，下标断言作废；
#  改集合断言：按 gid 定位记录再断言字段，原意保留。）
echo "$PULL" | python3 -c "
import json, sys
try:
    h = json.load(sys.stdin)['entities']['history']
except Exception:
    sys.exit(1)
rec = [r for r in h if r.get('gid') == 2001]
sys.exit(0 if rec and rec[0].get('mode') == 9 else 1)
" && { PASS=$((PASS+1)); echo "  ✓ pull history mode=9 (M-13)"; } || { FAIL=$((FAIL+1)); FAILED_NAMES+=("pull history mode=9 (M-13)"); echo "  ✗ pull history mode=9 (M-13) 集合断言失败: $(echo "$PULL" | head -c 300)"; }
jcheck "pull download label=SmokeLabel (M-14)" "$PULL" "entities.downloads.0.label" "SmokeLabel"
jcheck "pull favorite category=512 (Int)" "$PULL" "entities.favorites.0.category" "512"
jcheck "pull download state=2 透传 (B3 侧)" "$PULL" "entities.downloads.0.state" "2"
echo "$PULL" | python3 -c "
import json, sys
try:
    f = json.load(sys.stdin)['entities']['favorites']
except Exception:
    sys.exit(1)
rec = [r for r in f if r.get('gid') == 1001]
sys.exit(0 if rec and rec[0].get('rated') is True else 1)
" && { PASS=$((PASS+1)); echo "  ✓ pull favorite rated=true 持久化 (B4)"; } || { FAIL=$((FAIL+1)); FAILED_NAMES+=("pull favorite rated=true 持久化 (B4)"); echo "  ✗ pull favorite rated=true (B4) 集合断言失败: $(echo "$PULL" | head -c 300)"; }
echo "$PULL" | python3 -c "
import json, sys
try:
    f = json.load(sys.stdin)['entities']['favorites']
except Exception:
    sys.exit(1)
rec = [r for r in f if r.get('gid') == 1001]
sys.exit(0 if rec and rec[0].get('simpleTags') == 'a;b' else 1)
" && { PASS=$((PASS+1)); echo "  ✓ pull favorite simpleTags 持久化 (B4)"; } || { FAIL=$((FAIL+1)); FAILED_NAMES+=("pull favorite simpleTags 持久化 (B4)"); echo "  ✗ pull favorite simpleTags (B4) 集合断言失败: $(echo "$PULL" | head -c 300)"; }
# N-1: 硬删 tombstone 增量传播
# （注意顺序：history/list 的 mode 断言必须在 tombstone 删除 history 之前做）
HL0=$(curl -s -m 15 "$BASE/api/v1/history/list")
echo "$HL0" | python3 -c "
import json, sys
try:
    h = json.load(sys.stdin)['history']
except Exception:
    sys.exit(1)
rec = [r for r in h if r.get('gid') == 2001]
sys.exit(0 if rec and rec[0].get('mode') == 9 else 1)
" && { PASS=$((PASS+1)); echo "  ✓ history/list mode=9 回显 (M-13 REST)"; } || { FAIL=$((FAIL+1)); FAILED_NAMES+=("history/list mode=9 回显 (M-13 REST)"); echo "  ✗ history/list mode=9 (M-13 REST) 集合断言失败: $(echo "$HL0" | head -c 300)"; }
curl -s -m 15 -X POST "$BASE/api/v1/sync/push" -H 'content-type: application/json' -d '{"deviceId":"api-test-1","timestamp":1755000000020,"entities":{"history":[{"gid":2001,"token":"t2","title":"","category":0,"mode":0,"time":0,"lastModified":1755000000021,"deviceId":"api-test-1","deleted":true}]}}' > /dev/null
# v4 到达戳：增量 since 用上一拉返回的服务器水位（serverTimestamp）。
# 固定旧戳（1755000000019）在到达戳下远早于所有记录，会退化为全量。
PULL1_TS=$(jq_get "$PULL" "serverTimestamp")
PULL2=$(curl -s -m 15 "$BASE/api/v1/sync/pull?since=$PULL1_TS")
# 集合断言：契约不承诺 pull 顺序，按 gid 定位墓碑行再断言 deleted=true。
echo "$PULL2" | python3 -c "
import json, sys
try:
    h = json.load(sys.stdin)['entities']['history']
except Exception:
    sys.exit(1)
rec = [r for r in h if r.get('gid') == 2001]
ok = bool(rec) and rec[0].get('deleted') is True
sys.exit(0 if ok else 1)
" && { PASS=$((PASS+1)); echo "  ✓ 增量 pull 传播墓碑 deleted=true (N-1)"; } || { FAIL=$((FAIL+1)); FAILED_NAMES+=("增量 pull 传播墓碑 deleted=true (N-1)"); echo "  ✗ 增量 pull N-1 集合断言失败 (since=$PULL1_TS): $(echo "$PULL2" | head -c 300)"; }
# 复跑稳健恢复：N-1 的墓碑会跨跑残留。v4 到达戳下每次 push 重新盖戳（后到胜），
# 下一跑 live 重推会复活该记录；M-13 REST 断言需看到活记录。保证同一 data dir
# 连跑 N 遍幂等。
NOW_MS=$(python3 -c "import time; print(int(time.time()*1000))")
curl -s -m 15 -X POST "$BASE/api/v1/sync/push" -H 'content-type: application/json' -d "{\"deviceId\":\"api-test-1\",\"timestamp\":$NOW_MS,\"entities\":{\"history\":[{\"gid\":2001,\"token\":\"t2\",\"title\":\"Hist One\",\"category\":2,\"rating\":0,\"rated\":false,\"mode\":9,\"time\":$NOW_MS,\"lastModified\":$NOW_MS,\"deviceId\":\"api-test-1\"}]}}" > /dev/null
# H-3 since=0 边界（v4 到达戳）：客户端上送 lastModified=0 的记录落库时统一盖
# 服务器到达戳，不再落库 0 戳。since=0 全量必须返回 gid=5001 且 lastModified>0
# （客户端 0 戳不落库）、deleted=false，并包含 gid=2001。真正 lastModified=0 的
# 存量行由 web 单测覆盖（SyncControllerTest / SyncServiceTest 直接 seed）。
curl -s -m 15 -X POST "$BASE/api/v1/sync/push" -H 'content-type: application/json' -d '{"deviceId":"api-test-1","timestamp":1755000000030,"entities":{"history":[{"gid":5001,"token":"z","title":"Zero","category":0,"mode":0,"time":0,"lastModified":0,"deviceId":"api-test-1"}]}}' > /dev/null
PULL3=$(curl -s -m 15 "$BASE/api/v1/sync/pull?since=0")
echo "$PULL3" | python3 -c "
import json, sys
try:
    h = json.load(sys.stdin)['entities']['history']
except Exception:
    sys.exit(1)
zero = [r for r in h if r.get('gid') == 5001]
lm = zero[0].get('lastModified') if zero else None
ok = bool(zero) and isinstance(lm, int) and lm > 0 and not zero[0].get('deleted')
ok = ok and any(r.get('gid') == 2001 for r in h)
sys.exit(0 if ok else 1)
" && { PASS=$((PASS+1)); echo "  ✓ since=0 返回 gid=5001 且为服务器到达戳 (H-3 v4)"; } || { FAIL=$((FAIL+1)); FAILED_NAMES+=("since=0 返回 gid=5001 且为服务器到达戳 (H-3 v4)"); echo "  ✗ since=0 H-3 集合断言失败: $(echo "$PULL3" | head -c 300)"; }

section "收藏/历史 REST (E2E-4/N-5)"
ck "POST /favorite/add 200" 200 -X POST "$BASE/api/v1/favorite/add" -H 'content-type: application/json' -d '{"gid":6001,"token":"t6","title":"Slot Test","category":512,"slot":99}'
# （F-UX5 同族：tab0 语义对齐 app——slot=0 只返回默认夹（favoriteSlot∈{-1,0}），
#  种子行 favoriteSlot=9（及 sync 推的 slot=2）不再列于 tab0，原无参 tab0 查询
#  断言不到种子行。E2E-4 原意=category Int 回显、N-5 原意=slot clamp，二者均
#  改查已播种的 slot=9 行，集合断言语义不变。）
FAV=$(curl -s -m 15 "$BASE/api/v1/favorite/list?slot=9")
jcheck "favorite/list category Int (E2E-4)" "$FAV" "favorites.0.category" "512"
jcheck "slot=99 clamp 到 9 (N-5)" "$FAV" "favorites.0.gid" "6001"
# history/list 的 mode 断言已在同步域（tombstone 删除前）执行

section "设置 (M-5)"
S0=$(curl -s -m 15 "$BASE/api/v1/settings")
# 复跑稳健：maxConcurrentGalleries 持久化在 data dir——干净库首跑是缺省 3，
# 复跑看到上一跑持久化的 7；两者均为合法状态（范围 1..20）。
GC0=$(jq_get "$S0" "download.maxConcurrentGalleries")
if [ "$GC0" = "3" ] || [ "$GC0" = "7" ]; then PASS=$((PASS+1)); echo "  ✓ GET /settings 200 (download.maxConcurrentGalleries=$GC0)";
else FAIL=$((FAIL+1)); FAILED_NAMES+=("GET /settings 200"); echo "  ✗ GET /settings 200: download.maxConcurrentGalleries expect 3 (干净) 或 7 (复跑持久化) got $GC0"; fi
ck "PUT /settings 非法 maxConcurrentGalleries -> 400" 400 -X PUT "$BASE/api/v1/settings" -H 'content-type: application/json' -d '{"download":{"maxConcurrentGalleries":99999}}'
ck "PUT /settings 非法 maxConcurrentImages -> 400" 400 -X PUT "$BASE/api/v1/settings" -H 'content-type: application/json' -d '{"download":{"maxConcurrentImages":99999}}'
ck "PUT /settings 合法 -> 200" 200 -X PUT "$BASE/api/v1/settings" -H 'content-type: application/json' -d '{"download":{"maxConcurrentGalleries":7,"maxConcurrentImages":7}}'
S1=$(curl -s -m 15 "$BASE/api/v1/settings")
jcheck "maxConcurrentGalleries=7 持久化" "$S1" "download.maxConcurrentGalleries" "7"
jcheck "maxConcurrentImages=7 持久化" "$S1" "download.maxConcurrentImages" "7"

section "备份导出 (M-12 无关 / T-3 日志)"
ck "GET /backup/export 200" 200 "$BASE/api/v1/backup/export" -o "$TMP_DIR/backup.zip"
BZ=$(file "$TMP_DIR/backup.zip" 2>/dev/null | grep -o "Zip archive")
contains "backup zip 合法" "$BZ" "Zip archive"
EXPECTED_VERSION="$EXPECTED_VERSION" AV_TMP_DIR="$TMP_DIR" python3 -c "
import os, zipfile, json
tmp = os.environ['AV_TMP_DIR']; ver = os.environ['EXPECTED_VERSION']
z = zipfile.ZipFile(os.path.join(tmp, 'backup.zip'))
n = z.namelist()
assert 'manifest.json' in n and any(s.startswith('slice-') for s in n), n
m = json.loads(z.read('manifest.json'))
s = m['slices'][0]
assert m['appVersion'] == ver and s['sha256'] and s['sizeBytes'] > 0, m
print('manifest ok: appVersion=' + m['appVersion'])
" && { PASS=$((PASS+1)); echo "  ✓ backup manifest 结构/appVersion=$EXPECTED_VERSION/slices[0].sha256"; } || { FAIL=$((FAIL+1)); echo "  ✗ backup manifest 校验失败"; }

section "代理测试"
PT=$(curl -s -m 20 -X POST "$BASE/api/v1/proxy/test" -H 'content-type: application/json' -d '{"url":"https://e-hentai.org/"}')
SP=$(jq_get "$PT" "success")
# 环境网络受限时可达性波动，不硬断言 success 真伪，只校验返回结构化 JSON（success 布尔字段）。
if [ "$SP" = "True" ] || [ "$SP" = "False" ]; then PASS=$((PASS+1)); echo "  ✓ proxy/test 返回结构化 JSON (success=$SP)";
else FAIL=$((FAIL+1)); FAILED_NAMES+=("proxy/test JSON"); echo "  ✗ proxy/test: 期望 success 布尔字段，got '$SP'"; fi

section "M-2 登录限速 (auth-on 阶段验证)"
if [ "$PHASE" = "auth-on" ]; then
  for i in 1 2 3 4 5; do curl -s -o /dev/null -m 15 -X POST "$BASE/api/v1/auth/login" -H 'content-type: application/json' -d '{"username":"nobody","password":"wrong"}'; done
  R6=$(curl -s -m 15 -w '%{http_code}' -X POST "$BASE/api/v1/auth/login" -H 'content-type: application/json' -d '{"username":"nobody","password":"wrong"}')
  contains "第6次登录 429" "$R6" "429"
  ck "匿名访问受保护 API -> 401" 401 "$BASE/api/v1/favorite/list"
  REG=$(curl -s -m 15 -X POST "$BASE/api/v1/auth/register" -H 'content-type: application/json' -d '{"username":"u1","password":"pass1234"}')
  contains "注册成功(首用户) auth-on" "$REG" "Registration successful"
  LOGIN=$(curl -s -m 15 -X POST "$BASE/api/v1/auth/login" -H 'content-type: application/json' -d '{"username":"u1","password":"pass1234"}')
  TOKEN=$(jq_get "$LOGIN" "token")
  ck "带 token 访问 /favorite/list 200" 200 "$BASE/api/v1/favorite/list" -H "Authorization: Bearer $TOKEN"
  PAIR=$(curl -s -m 15 -X POST "$BASE/api/v1/auth/pair" -H "Authorization: Bearer $TOKEN")
  CODE=$(jq_get "$PAIR" "code")
  [ "$CODE" != "__MISSING__" ] && [ ${#CODE} -eq 6 ] && { PASS=$((PASS+1)); echo "  ✓ pair 6位码"; } || { FAIL=$((FAIL+1)); echo "  ✗ pair code: $PAIR"; }
  PC=$(curl -s -m 15 -X POST "$BASE/api/v1/auth/pair/complete" -H 'content-type: application/json' -d "{\"code\":\"$CODE\",\"deviceId\":\"api-device-1\",\"deviceName\":\"APITest\"}")
  NEWTOKEN=$(jq_get "$PC" "token")
  [ "$NEWTOKEN" != "__MISSING__" ] && [ "$NEWTOKEN" != "" ] && { PASS=$((PASS+1)); echo "  ✓ pair/complete 换 token"; } || { FAIL=$((FAIL+1)); echo "  ✗ pair/complete: $PC"; }
  ck "配对 token 可用" 200 "$BASE/api/v1/sync/status" -H "Authorization: Bearer $NEWTOKEN"
  ck "backup/export 带 token 200 (T-3)" 200 "$BASE/api/v1/backup/export" -o "$TMP_DIR/backup2.zip" -H "Authorization: Bearer $NEWTOKEN"
fi

echo ""
echo "===== [$PHASE] 结果: $PASS 通过 / $FAIL 失败 ====="
[ "$FAIL" -gt 0 ] && printf '失败项: %s\n' "${FAILED_NAMES[*]}"
exit $FAIL
