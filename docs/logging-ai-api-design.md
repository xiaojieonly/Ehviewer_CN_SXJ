# 结构化日志 + AI 访问 API 设计

> 目标：让"人"能从日志定位问题，让"AI 代理"能通过稳定的 API 自己观测、诊断、操作本服务，
> 同时不牺牲现有 WebUI/Android 的兼容性与安全性。本文档只定义设计；实现按末尾的 P0/P1/P2 推进。

## 0. 现状盘点（设计依据）

已具备：

| 能力 | 位置 | 说明 |
|---|---|---|
| 访问日志 | `application.yml` `server.tomcat.accesslog` | 每请求一行：`时间 IP "请求行" 状态码 字节 耗时`，落 `data/logs/access.YYYY-MM-DD.log`，保留 30 天 |
| 应用日志 | SLF4J 默认（无 `logback-spring.xml`） | 纯文本进 journald；无统一字段、无轮转、无关联 ID |
| 错误信封 | `config/GlobalExceptionHandler.kt`、`config/ApiError.kt` | `{error:{code,message,traceId,status}}`，仅未捕获异常的 500 带新 traceId |
| 状态/指标 | `api/HealthController.kt`、`api/MetricsController.kt` | 健康、组件状态、指标、dashboard |
| 实时进度 | `websocket/DownloadProgressHandler.kt` | 下载进度 WS 推送 |
| 领域操作 | 各 Controller（39 个） | subscription/triage/download/maintenance 等 REST 面已较完整 |

缺口（本设计要补的）：

1. **没有全链路 traceId**：只有未捕获异常才生成 traceId，访问日志、业务日志、异步任务之间无法关联；
   500 时拿到响应的 traceId 也搜不到请求日志（access log 不含 traceId）。
2. **日志不可机器消费**：纯文本无 schema，无法按字段过滤/聚合；无日志查询接口，AI 只能 SSH + grep。
3. **无领域事件记录**：订阅刷新、评估、派发、下载状态迁移只有零散 `logger.info`，无法回答
   "这条下载为什么没开始/为什么排在这个位置"，也没有审计。
4. **排序无稳定 tie-break**：`DownloadService.sortOf` 只按 `time`/`title` 排，同一毫秒入队的多行
   SQLite 返回顺序不稳定；`time_desc` 下"系列章节"看起来就是乱的——这与用户反馈的"下载队列顺序错"直接相关。
5. **异步上下文丢失**：下载线程池、调度器线程的日志没有触发者 traceId。

## 1. 总体架构

```
                     ┌─────────────── 观测面 ───────────────┐
 HTTP 请求 ──► TraceFilter ──► 业务代码 ──► DomainEventLogger ──► app.jsonl (JSON Lines)
                     │            │                                   │
                     │            └──► audit_event (SQLite) ◄─────────┘ (关键事件双写)
                     ▼                                                │
              X-Trace-Id 响应头                         LogReader / EventReader
                                                                      │
                                            ┌─────────────────────────┴──────────┐
                                            │   /api/v1/ai/*  (AI API Gateway)    │
                                            │   scope: read / ops / admin         │
                                            └──────────────┬─────────────────────┘
                                                           │
                                        MCP server（薄封装）│ 或任意 HTTP agent
```

设计原则：

- **一份事实、两种视图**：日志（append-only，全量、可检索）与审计事件（结构化、可关联聚合）分开；
  审计事件同时写 `audit_event` 表并落一条 JSON 日志，二者用 `trace_id` 关联。
- **读接口无副作用**；写接口默认 `dryRun` 可用、全量审计、幂等键保护，AI 不能"误伤"生产。
- **不改变现有前端契约**：AI API 是新增命名空间 `/api/v1/ai/**`，现有 `/api/v1/**` 不动。

## 2. 日志机制

### 2.1 分级与分类

- 级别沿用 SLF4J：`ERROR`（需要人介入）、`WARN`（可自愈/降级）、`INFO`（生命周期/业务里程碑）、
  `DEBUG`（默认关闭，`--logging-level` 临时开）。
- 分类用 MDC `domain` + 结构化字段表达，**不为分类新增 logger 名**：

| domain | 典型事件 |
|---|---|
| `http` | 每请求一条（method/path/status/durationMs/bytes/traceId/remoteAddr） |
| `auth` | 登录/登出/失败限流/AI token 使用 |
| `subscription` | refresh、backfill、evaluate、import/export |
| `triage` | run、llm 调用、预算熔断 |
| `download` | enqueue/start/page/done/fail/ban/pause/resume/cancel/queue |
| `availability` | probe、ban、recover |
| `sync` | push/pull/merge/冲突 |
| `maintenance` | scrub、retention、backup |

### 2.2 统一 JSON 字段

`logback-spring.xml` 使用 `logstash-logback-encoder`（`net.logstash.logback:logstash-logback-encoder:8.0`），
`app.jsonl` 每行一个对象：

```json
{"@timestamp":"2026-12-12T21:57:03.412+08:00","level":"INFO","logger":"c.h.a.w.service.DownloadService",
 "thread":"http-nio-8080-exec-4","message":"download start",
 "traceId":"8f3c2a91d4b07e55","spanId":"2f1","requestId":"req-7c1a",
 "route":"POST /api/v1/download/start/{id}","status":202,"durationMs":38,
 "domain":"download","action":"download.start","outcome":"ok",
 "aggregateType":"download","aggregateId":"12345",
 "gid":12345,"taskId":12345,"ruleId":null,"userId":1,
 "err":{"type":null,"message":null,"stack":null}}
```

约定：

- `traceId`：16 hex（沿用 `newTraceId()` 的格式），Filter 生成、响应头 `X-Trace-Id` 返回、MDC 全链路传播；
  异步线程用 `TaskDecorator` 复制 MDC（下载池、WS 池、调度器统一包一层）。
- `domain`/`action`：小写点分，来自枚举常量，禁止自由字符串。
- `outcome`：`ok|failed|skipped|retry|banned|rejected`。
- 异常字段统一 `err.type`/`err.message`/`err.stack`，堆栈只保留前 40 帧、单行转义。
- 脱敏：`Authorization`、`Cookie`、`Set-Cookie`、`security.key`、EH cookie、代理账号、`?p=`/`passkey` 参数、
  本地绝对路径中的用户名一律替换为 `***`。由 `RedactionConverter` 统一处理（日志参数 > 正则兜底）。
- 时间用 ISO-8601 带时区；SQLite 中存 epoch millis。

### 2.3 落盘与轮转

- `data/logs/app.jsonl`：RollingFileAppender，按大小 50MB + 按天，保留 14 个文件或 30 天；
  磁盘剩余 < 2GB 时自动禁用 DEBUG。
- `data/logs/access.YYYY-MM-DD.log`：保留现状（Tomcat 原生），供取证；JSON 日志里也有 `http` 事件，
  两者不冲突。
- 控制台输出保持人类可读 pattern（systemd/journald 用），文件用 JSON；`logback-spring.xml` 用
  `<springProfile>` 区分 `json`（默认）与 `console`。

### 2.4 审计事件表

同一 SQLite 库新增表（独立于 JPA 业务表，用 JPA `AuditEventEntity` 管理，DDL 由 `ddl-auto` 生成；
大版本可切独立 `logs.db` 避免与业务库锁竞争）：

```sql
CREATE TABLE audit_event (
  id             INTEGER PRIMARY KEY AUTOINCREMENT,
  ts             INTEGER NOT NULL,              -- epoch millis
  trace_id       TEXT,
  category       TEXT NOT NULL,                 -- http|auth|subscription|triage|download|...
  action         TEXT NOT NULL,                 -- 点分动作
  severity       TEXT NOT NULL,                 -- info|warn|error
  outcome        TEXT NOT NULL,                 -- ok|failed|skipped|banned|rejected
  actor          TEXT,                          -- user:1 | ai:token-label | system
  aggregate_type TEXT,
  aggregate_id   TEXT,
  duration_ms    INTEGER,
  payload        TEXT                           -- JSON，已脱敏、截断 ≤ 8KB
);
CREATE INDEX idx_audit_ts ON audit_event(ts);
CREATE INDEX idx_audit_trace ON audit_event(trace_id);
CREATE INDEX idx_audit_cat ON audit_event(category, action, ts);
CREATE INDEX idx_audit_agg ON audit_event(aggregate_type, aggregate_id, id);
```

写入策略：`DomainEventLogger.log(...)` 同时 (a) 写一行 JSON 日志，(b) 对 `category ∈
{download, subscription, triage, auth, ai}` 的关键动作写 `audit_event`。批量写入用单独单线程队列，
队列满时降级为只写日志（不反压业务）。保留 90 天，由 `MaintenanceService` 定时清理。

## 3. AI API

### 3.1 命名空间与约定

- Base：`/api/v1/ai`；OpenAPI：`/api/v1/ai/openapi.json`（springdoc 生成，或用静态 schema 兜底）。
- 响应信封：成功 `{"ok":true,"data":...}`；失败复用现有 `ApiErrorEnvelope` 形状并追加 `ok:false`。
  所有错误带 `traceId`，AI 可用它回查日志。
- 分页：cursor-based（`limit` + `cursor`，cursor 为不透明编码的 `(ts,id)`），避免 offset 漂移。
- 幂等：写接口接受 `Idempotency-Key`（同 key 24h 内返回首次结果；冲突返回 409 `AI_IDEMPOTENT_REPLAY`）。
- Dry-run：所有写接口支持 `?dryRun=true` 或 body `dryRun:true`，返回"将要执行的动作"而不落库。
- 速率限制：read 120 req/min/token、write 20 req/min/token；超限 429 + `Retry-After`。
- 审计：每个 AI 调用写 `audit_event(category=ai, action=ai.<method>)`，actor=`ai:<tokenLabel>`。

### 3.2 认证与授权

现有 Web 端是会话 Bearer token（`AuthTokenFilter`）。AI 另设**长生命周期 API token**：

- 前缀 `avai_`，32 字节随机，数据库只存 SHA-256；创建入口：`Settings` 页面或 CLI
  `--create-ai-token --label claude --scope read,ops`。
- Scope：`read`（状态/日志/事件/列表）、`ops`（触发刷新/评估/重试/暂停）、`admin`（diagnostics bundle、
  token 管理）。写操作要求 `ops` 或 `admin`。
- 可选 IP allowlist（`ai.allowed-cidrs`）、`ai.enabled=false` 默认关闭；开启后仅监听 token 请求。
- 审计记录 token label（不记明文）；泄露处置：`POST /api/v1/ai/tokens/{id}/revoke`（admin）。

### 3.3 端点矩阵

| 方法 | 路径 | 用途 | scope |
|---|---|---|---|
| GET | `/ai/status` | 版本、运行时长、DB/磁盘/availability、队列深度、最近 5 条 error 事件 | read |
| GET | `/ai/logs/search` | 按 `query/level/domain/traceId/from/to` 搜 `app.jsonl`，limit≤500 | read |
| GET | `/ai/logs/tail` | SSE 实时日志（filter 同上） | read |
| GET | `/ai/events` | 审计事件查询（category/aggregate/actor/since） | read |
| GET | `/ai/events/{traceId}` | 单次请求时间线（http + 领域事件按 id 排序） | read |
| GET | `/ai/downloads/queue` | 队列视图：`(time,id)` 稳定升序，含 state/queuePos | read |
| GET | `/ai/downloads` | 下载列表（复用 HTTP 参数，稳定排序） | read |
| POST | `/ai/downloads/{id}/start` | 开始/重试 | ops |
| POST | `/ai/downloads/{id}/pause` | 暂停 | ops |
| POST | `/ai/downloads/{id}/cancel` | 取消 | ops |
| POST | `/ai/downloads/start-all` | 全部开始（按 id 升序） | ops |
| GET | `/ai/subscriptions` | 规则列表（含 lastRun/nextRun/cursor） | read |
| POST | `/ai/subscriptions/{id}/refresh` | 手动刷新一次 | ops |
| POST | `/ai/subscriptions/{id}/backfill` | 回溯（body: pages/maxPages/dryRun） | ops |
| POST | `/ai/subscriptions/{id}/evaluate` | 离线批筛（body: batchSize/autoDownload/dryRun） | ops |
| POST | `/ai/triage/run` | 跑一次 LLM 分诊（dryRun） | ops |
| POST | `/ai/search` | 画廊搜索（body: q/tags/page/sort），返回 gid/token/标题/标签/token | read |
| POST | `/ai/downloads` | 新增下载（gid 或 url；label/startNow），返回 downloadId | ops |
| DELETE | `/ai/downloads/{id}` | 软删除下载（墓碑语义，支持 dryRun） | ops |
| GET | `/ai/availability` | 当前 EH 状态、bannedUntil、最近探测 | read |
| GET | `/ai/metrics` | 指标摘要（复用 `MetricsController` 计算） | read |
| POST | `/ai/diagnostics/bundle` | 打包：日志窗口 + 脱敏配置 + 事件导出 + 指标 | admin |
| GET | `/ai/openapi.json` | 机器可读 schema | read |

### 3.4 关键语义

- **队列顺序**：`GET /ai/downloads/queue` 与 Web 列表统一改用 `Sort.by("time").and(Sort.by("id"))`
  （`time_desc` 时 `time` 降序、`id` 降序），并在响应中给出 `queueSeq = id`。这样同一毫秒入队的多行
  顺序由 SQLite 自增 id 保证，不再依赖引擎默认顺序。自动派发循环按"规则命中顺序"入队，因此
  "系列章节"顺序 = 入队顺序 = id 升序，可被 AI 与用户同时验证。
- **评估 500 可诊断**：Evaluate 接口的响应/日志必带 traceId；`/ai/events/{traceId}` 返回该请求的
  事件时间线（evaluate.start → rule.hit → download.enqueue → download.start），再配合
  `/ai/logs/search?traceId=...` 拿到异常堆栈。
- **LLM triage**：`/ai/triage/run` 返回 `{examined,accepted,rejected,ambiguous,downloads,dryRun}`，
  LLM 超时/预算熔断以 `outcome=skipped` 记录，不抛 500。

### 3.5 MCP 薄封装（给 Claude/Cursor 等）

`scripts/ai-mcp-server.mjs`（Node 20，无第三方依赖）：读 `ANOTHERVIEWER_BASE_URL` +
`ANOTHERVIEWER_AI_TOKEN`，暴露 tools：

```
get_status            -> GET /ai/status
search_logs           -> GET /ai/logs/search
get_events            -> GET /ai/events
get_download_queue    -> GET /ai/downloads/queue
list_subscriptions    -> GET /ai/subscriptions
evaluate_subscription -> POST /ai/subscriptions/{id}/evaluate (dryRun 默认 true)
retry_download        -> POST /ai/downloads/{id}/start
bundle_diagnostics    -> POST /ai/diagnostics/bundle
```

每个 tool 的 description 写清副作用与 dryRun 语义；MCP server 不缓存、不改语义，纯转发 + 401/403 透传。

### 3.6 外部 Agent 操作面（搜索 / 下载 / 删除）

目标形态：**平台不内置任何 LLM 适配**，外部 Agent（Claude、Cursor、自建 agent）拿 token 通过
`/api/v1/ai/**` 完成搜索 → 评估 → 下载 → 管理，平台只提供数据、工具与审计。因此 API 面必须覆盖
完整操作闭环，而不是只读观测：

| 能力 | 端点 | 说明 |
|---|---|---|
| 搜索画廊 | `POST /ai/search` | 包装现有搜索（关键词/标签/分页），返回 `gid/token/title/simpleTags/pages/rating`，默认 pageSize=20 |
| 新增下载 | `POST /ai/downloads` | body `{gid, token?, label?, startNow?}`；`token` 为空时由搜索接口返回，禁止让 Agent 猜 |
| 启停/重试 | `POST /ai/downloads/{id}/start|pause|cancel` | 复用现有语义，返回最新 state |
| 删除 | `DELETE /ai/downloads/{id}` | 软删（墓碑行，等 Android 端同步后物理清），必须 `ops` scope；支持 `?dryRun=true` |
| 查队列 | `GET /ai/downloads/queue` | `(time,id)` 稳定排序，见 §4 |
| 查结果 | `GET /ai/downloads/{id}` | state/pages/total/error，Agent 据此决定重试或放弃 |
| 长任务 | `202 + jobId`，`GET /ai/jobs/{id}` | 回填/评估/批量下载一律异步，禁止 HTTP 长阻塞 |
| 通知 | `webhook`（可选） | `download.done/fail` 事件回调，HMAC 签名，重试 3 次后落 `audit_event` |

Agent 契约（写进 `docs/ai-api.md` + OpenAPI）：

- **幂等**：`POST /ai/downloads` 对同 gid 天然幂等（已有语义）；其余写接口支持 `Idempotency-Key`。
- **错误可行动**：4xx 返回稳定 `code` + 人类可读 `message` + `traceId`；503 表示上游 EH 不可达，
  Agent 应退避而非重试风暴。
- **破坏性操作**：`DELETE` 必须显式 `ops` scope，且响应带 `deleted:true` 与墓碑 id；默认建议 Agent 先
  `dryRun=true` 核对目标。
- **分页**：所有列表返回 `nextCursor`，禁止一次返回全库。
- **速率**：写接口 20 req/min/token，超限 429 + `Retry-After`；平台侧下载并发仍受
  `max-concurrent-galleries` 约束，Agent 不能绕过。
- **审计**：每个 AI 调用写 `audit_event(category=ai, actor=ai:<label>)`，含目标 aggregate id。

MCP 封装（`scripts/ai-mcp-server.mjs`）按"意图"策展，不做端点镜像：

```
search_galleries(q, tags, page)        -> POST /ai/search
get_gallery(gid)                       -> GET /ai/gallery/{gid}（新增，读缓存/详情）
queue_download(gid, startNow)          -> POST /ai/downloads
download_status(id)                    -> GET /ai/downloads/{id}
cancel_download(id)                    -> POST /ai/downloads/{id}/cancel
delete_download(id, dryRun)            -> DELETE /ai/downloads/{id}
list_subscriptions()                   -> GET /ai/subscriptions
run_subscription(id, mode)             -> POST /ai/subscriptions/{id}/refresh|backfill
search_logs(traceId, query)            -> GET /ai/logs/search
```

传输选 Streamable HTTP（服务端自持、可升级、可审计），stdio 仅作为本地开发者可选包；工具标注
`readOnlyHint/destructiveHint/idempotentHint`，但安全控制放在服务端 scope 与审计上，不依赖客户端遵守
提示。MCP server 不转发客户端 token 到平台（token 面向平台签发），避免 token passthrough。

## 4. 与本次崩溃/排序问题的关系

- 用户反馈："自动下载（评估、派发、下载链路）崩溃" 与 "下载队列/任务列表顺序错"。
- 现状证据：`access.2026-12-11/12.log` 中 **没有 500**；journal 中大量 `EhUnavailableException: EH 平台
  当前不可达`（调度器在 DOWN 期间的正常噪声）。因此 500 需要现场复现或用 traceId 定位——正是 P0 的
  TraceFilter + JSON 日志 + `/ai/logs/search?traceId=` 要解决的问题。
- 排序缺陷有明确代码根因：`DownloadService.sortOf` 缺少 `id` 次序键；P0 一并修复，并用
  `/ai/downloads/queue` 固化契约与测试。
- 另外发现：`SubscriptionMetaCacheService.evaluatePending` 的 `tryAutoDownload` 只对
  `startDownload` 做 `runCatching`，`addDownload`/`recordDecision` 抛错会直接 500；P0 加日志与
  单条错误隔离（单条失败记录 `evaluation.item_failed` 事件后继续，不中断整批）。

## 5. 安全与隐私

- AI token 默认关闭；开启需显式配置；scope 最小化；写操作强制审计。
- 日志/事件中的敏感字段先脱敏再落盘，`diagnostics bundle` 二次校验（禁止包含 `security.key`、
  DB 原文件、cookies）。
- `/ai/**` 与现有登录共享 CORS/CSRF 策略（无状态 token，不参与 session cookie）。
- 速率限制与并发上限防 AI 自激（如循环重试）。

## 6. 容量与性能预算

- 事件量：正常单用户 ≤ 2 万条/天；JSON 日志 ≤ 200MB/天（含 access 双写可关闭 http 事件去重）。
- SQLite 写入：批量 1 次/秒，WAL 下对业务库影响可忽略；事件表 90 天约 ≤ 200 万行，索引可控。
- 日志搜索：按文件倒序扫描 + 提前终止（limit），单次 ≤ 500 行、≤ 50MB 输入；大范围查询建议用
  `since` 缩小窗口。
- SSE tail：单连接 1 个 tailer，最多 10 并发，超限 429。

## 7. 实施路线

### P0（可观测性 + 读 API + 排序修复，约 2-3 天）

1. `logback-spring.xml` JSON encoder + 轮转 + 脱敏 converter。
2. `TraceFilter`：traceId/requestId/route/duration/status 进 MDC，`X-Trace-Id` 响应头，异步 MDC 传播。
3. `DomainEventLogger` + `audit_event` 表 + 关键链路埋点（evaluate/enqueue/start/page/done/fail/ban）。
4. `/ai/status`、`/ai/logs/search`、`/ai/events`、`/ai/events/{traceId}`、`/ai/downloads/queue`。
5. 排序修复：`sortOf` 增加 `id` 次序键；`evaluatePending` 单条错误隔离。
6. 单测：JSON schema、脱敏、trace 传播、排序（同毫秒多行）、权限拒绝；集成：注入异常 → 500 带 traceId →
   `/ai/logs/search?traceId=` 命中堆栈。

### P1（控制 API + 审计 + 幂等，约 2 天）

- `AiToken` 表 + 创建/吊销 CLI + scope 校验。
- 写接口：downloads start/pause/cancel、subscriptions refresh/backfill/evaluate、triage run。
- Idempotency-Key、dryRun、速率限制、`/ai/events` 审计覆盖所有写调用。

### P2（实时与生态，约 2 天）

- `/ai/logs/tail` SSE；`/ai/diagnostics/bundle`；`/ai/openapi.json`；`scripts/ai-mcp-server.mjs`；
  文档 `docs/ai-api.md`（含 curl 示例与 agent 工作流）。

## 8. 验收标准

- 任意一次 500：响应 `traceId` → `/api/v1/ai/logs/search?traceId=...` 能拿到同一请求的访问日志、
  业务日志与异常堆栈；`/api/v1/ai/events/{traceId}` 能拿到领域事件时间线。
- 同一毫秒创建 20 条下载，`/ai/downloads/queue` 与 Web 列表顺序一致且按 id 稳定。
- 评估链路单条失败不导致整批 500，且 `audit_event` 有 `evaluation.item_failed`。
- 未带 token 访问 `/ai/**` 返回 401；`read` token 调写接口返回 403；所有写调用可在 `/ai/events` 查到。
- 日志中不出现 `Authorization`/`Cookie`/`passkey`/`security.key` 原文。

## 9. 风险与备选

| 风险 | 缓解 |
|---|---|
| 引入 logstash-encoder 依赖 | 仅 web 模块加；版本锁定 8.0；离线构建需先 `--refresh-dependencies` |
| SQLite 事件表写放大 | 批量写、只记关键动作、保留 90 天；可切独立 logs.db |
| traceId 泄露内部信息 | 16 hex 随机，无业务含义；日志内网可读 |
| AI 误操作 | dryRun 默认、scope 分离、幂等键、全量审计、可选 IP allowlist |
| SSE 连接堆积 | 并发上限 + 心跳 + 空闲超时 |

## 10. 附录

### 10.1 logback-spring.xml 骨架

```xml
<configuration>
  <appender name="JSON" class="ch.qos.logback.core.rolling.RollingFileAppender">
    <file>${anotherviewer.data-dir}/logs/app.jsonl</file>
    <rollingPolicy class="ch.qos.logback.core.rolling.SizeAndTimeBasedRollingPolicy">
      <fileNamePattern>${anotherviewer.data-dir}/logs/app.%d{yyyy-MM-dd}.%i.jsonl</fileNamePattern>
      <maxFileSize>50MB</maxFileSize><maxHistory>30</maxHistory><totalSizeCap>2GB</totalSizeCap>
    </rollingPolicy>
    <encoder class="net.logstash.logback.encoder.LogstashEncoder">
      <includeMdc>true</includeMdc>
      <customFields>{"service":"anotherviewer-web"}</customFields>
      <provider class="net.logstash.logback.composite.loggingevent.StackTraceJsonProvider">
        <throwableConverter class="net.logstash.logback.stacktrace.ShortenedThrowableConverter">
          <maxDepthPerThrowable>40</maxDepthPerThrowable>
        </throwableConverter>
      </provider>
    </encoder>
  </appender>
  <root level="INFO"><appender-ref ref="JSON"/></root>
</configuration>
```

### 10.2 示例

```bash
# 1) 拿到 traceId
curl -s -D- http://host:8081/api/v1/subscription/meta-cache/evaluate/3 -X POST \
  -H 'Authorization: Bearer <token>' -H 'Content-Type: application/json' -d '{"batchSize":50}'
# 2) AI 查同一请求
curl -s 'http://host:8081/api/v1/ai/logs/search?traceId=8f3c2a91d4b07e55' -H 'Authorization: Bearer avai_...'
curl -s 'http://host:8081/api/v1/ai/events/8f3c2a91d4b07e55' -H 'Authorization: Bearer avai_...'
```

```bash
# 3) 队列顺序
curl -s 'http://host:8081/api/v1/ai/downloads/queue?limit=50' -H 'Authorization: Bearer avai_...'
```
