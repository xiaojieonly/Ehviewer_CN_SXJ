# 自动订阅下载 + LLM 内容甄别 + 行为反馈闭环 —— 可行性评估与方案设计

> **已废弃（2026-12-12）**：本文档中的「内置 LLM 甄别」（原方案 ②「AI 适配」）已整体移除，
> 服务端不再内置 LLM 调用链；内容判定改由外部 Agent 通过平台 AI API 决策
> （见 `docs/logging-ai-api-design.md`）。保留项：订阅自动抓取（方案 ①）、规则引擎、
> `triage_decision` 候选/去重载体，以及行为反馈闭环（方案 ③）。文中提到的
> `triage/` 包（LlmClient、LlmTriageService、TriageScheduler、TriageBudgetService）、
> `KEY_LLM_*` 配置与 `/triage/run`、`/triage/test` 端点均已删除，以下内容仅作历史设计记录。

状态：**评估稿**；**功能① 已于 2026-12-05 实施**（见 §10），②③ 代码已落地但默认关闭、未验收。**2026-12-06 收件箱降级为「候选记录」**，规则表单重排并撤掉四个字段（见 §12）。
作者：lead agent。日期：2026-11-29；**2026-12-05 复评**（见 §9）。
需求来源（用户原话摘意）：
1. 定期更新 E-Hentai 列表，并根据预设规则下载对应的本子；
2. 允许接入 OpenAI 兼容 API 模型，自动分析更新列表中哪些内容符合需求；
3. 基于 WebUI / Android 端行为不断优化评估效率和能力。
本文档所有代码路径均已实地核验（branch `BiLi_PC_Gamer` @ `3b2239d1`）。

---

## 0. 结论速览

**三个功能全部可行**，且与现有架构高度契合——项目里几乎每个需要的"零件形状"都已有先例可抄：

| 需求 | 可行性 | 主要依据（现成件） | 主要新建物 |
|---|---|---|---|
| ① 定期刷新列表 + 规则自动下载 | ★★★★★ | `ProcessingAutomation` 调度门控模板、`JobService`、`DownloadService.addDownload/startDownload` 全套、`ListUrlBuilder` 已支持订阅标签搜索、`getWatchedList/addTag` 可管理 EH 原生 watched tags | 订阅规则引擎（服务端今天**没有任何**规则执行代码）+ 游标增量抓取 + GPB/配额预算器 |
| ② OpenAI 兼容 LLM 甄别 | ★★★★☆ | `ep/OkHttpEntryPointClient` 外部 HTTP 服务客户端模板、`ServerConfigService` 加密 KV、`JobType`+STOMP 进度、`gallery_tags` 表先例 | LLM 客户端、候选暂存表、判定结果表、prompt/校验层 |
| ③ 行为反馈优化 | ★★★☆☆ | 行为信号已随 sync 到达服务器（history.page/favoriteSlot/download 终态/bookmark）、`SyncUpdateEvent` 事件总线、`user_preference` JSON 位 | 信号加权打分器；（进阶）"用户确认判定"闭环数据集。**硬限制：现有埋点无时长/完读/跳过信号** |

风险集中在三点（§7 详述）：EH 抓取频率与配额（509/GPB）、LLM 幻觉与 API 成本、以及"优化评估能力"这一目标的信号粒度不足。三者都有对应的架构对策，不阻塞立项。

---

## 1. 现有架构盘点（与本需求相关的部分）

### 1.1 进程/部署拓扑

单 Spring Boot 进程（`anotherviewer-web`，胖 JAR，:8080，SQLite + 本地文件），前端 SPA 构建产物直接进 `anotherviewer-web/src/main/resources/static`（`web-frontend/vite.config.ts` build.outDir）。Docker 单容器（`docker-compose.yml`，卷 `./data ./cache ./downloads`），目标形态 Caddy:443 → Spring:8080。**没有消息队列、没有独立 worker、没有第二个 Java 进程**——所有"后台自动化"都发生在这个进程内的 `@Scheduled` + 线程池里。ADR-0001 单用户假设贯穿全局。

### 1.2 与本需求直接相关的后端件

| 子系统 | 关键文件 | 对本需求的意义 |
|---|---|---|
| EH 列表抓取 | `anotherviewer-core/.../client/SiteEngine.java` `getGalleryList:263`、`client/data/ListUrlBuilder.java` | HTML 抓取（web 侧从不走 `fillGalleryListByApi:302`）。`ListUrlBuilder` 已有 `MODE_SUBSCRIPTION:55`（`build():579` → `SiteUrl.getWatchedUrl()` = `{host}/watched`，`SiteUrl.java:82-83`）、`MODE_TOP_LIST`、advanced search 参数族；`GalleryListParser.Result.noWatchedTags:80` 证明订阅列表解析已被解析支持。**且 web 后端已接线**：`GalleryService.feedGallery:220` + `feedMode:295`（`"subscription"`→MODE_SUBSCRIPTION）+ `buildFeedUrl:300`——`GET /api/v1/gallery/feed?mode=subscription` 今天就能拉 EH watched 列表（需登录态，未登录→`success=false`，:216-218 注释载明）——**按 EH watched tags 拉"更新列表"零 core 改动** |
| EH 原生订阅 | `SiteEngine.getWatchedList:1279 / addTag:1308 / deleteWatchedTag:1346` | 服务端管理 EH watched tag 的能力已存在，web 层未接线 |
| 搜索/feed API | `web/api/GalleryController.kt`（/search :14、/feed :69 mode∈subscription\|popular\|toplist）、`web/service/GalleryService.kt`（searchGallery:121，Caffeine 缓存 topList 5min/search 2min/feed 2min，缓存查询在 isBlocked 之前，DOWN 供陈旧） | 复用其 URL 构造与解析链路做定时抓取 |
| 下载引擎 | `web/service/DownloadService.kt`：addDownload:296（gid 幂等+墓碑复活）、startDownload:353（会话校验+熔断短路:372-379）、workerPool max=3、页文件 `%08d.jpg`、SHA-256 基线 writePageWithBaseline:1022 | 自动下载只需调用 add→start，幂等免费 |
| 熔断器 | `web/service/EhAvailabilityService.kt`（UNKNOWN/UP/DOWN，isBlocked:98，probeNow:124 单飞，**无 TTL 自动恢复**——用户裁决 `docs/plan-2026-08-30-eh-circuit-breaker.md` §0.3） | 任何新增定时抓取**必须**在入口查 `isBlocked()`，否则 DOWN 期间会积累失败风暴 |
| 调度先例 | 8 个 `@Scheduled`；最佳模板 `web/processing/ProcessingAutomation.kt`：60s 心跳 × KV 门控间隔（`processing.periodic_interval_minutes`≥15）× **先写 last_scan 再执行**（防重试风暴 :121）× 每轮上限 `MAX_SUBMITS_PER_SCAN=3`；`Tier2PageService.kt:101`（30min 批 10、熔断 DOWN 跳过） | 订阅刷新任务的调度/门控/限流形状直接照抄 |
| 任务中心 | `web/service/JobService.kt` submit(type,prep,worker):50，每 JobType 单活（重复 409），`JobType` 枚举 `dto/JobDto.kt:12`={IMPORT,EXPORT,RESTORE,CACHE_CLEAR,REVERIFY}，JobStore:56 内存 only（JpaJobStore 预留），STOMP `/topic/jobs/{jobId}`+all（`contracts/websocket-protocol.md` v1.3 job=1.1 已冻结） | "立即刷新""批量判定"各加一个 JobType 即得全套 REST+WS 进度 |
| 配置/密钥 | `web/service/ServerConfigService.kt` KV（60s 缓存；`enc:v1:` 加密；`isSecretKey():211` 目前只认 2 个键）、`web/service/SettingsService.kt`（secrets keep-if-empty）、`entity/UserPreferenceEntity`（per-user JSON，LWW 同步） | `llm.base_url/model/api_key/enabled` 照 `processing.entrypoint_*` 三件套抄；**api_key 必须加入 isSecretKey()** |
| 外部服务客户端模板 | `web/processing/ep/OkHttpEntryPointClient.kt` + `EntryPointProcessor.kt`（bearer URL/token 存加密 KV，任务 JPA store + STOMP 进度） | OpenAI 兼容客户端 = 同形状复刻 |
| 过滤器 | `entity/FilterEntity.kt`（text/type=FilterMode ordinal/enabled/软删，随 sync 同步），但**服务端零执行**——裁决逻辑只在 Android `client/SiteFilter.java`（模式 0标题/1上传者/2标签/3命名空间）；`black_list` 表实为评论区用户名单，惰性 | 订阅规则是全新东西：不能指望复用"过滤器"达成自动下载，需自建服务端规则引擎；但规则形态可沿用 FilterMode 四元组，天然兼容"用户在 App 里配规则" |
| 同步（行为上行） | `web/service/SyncService.kt` push:80（服务器统一盖戳 syncClock.next():102，v4 纯 LWW，ADR-0006）、8 实体集合+preferences+policy；`SyncUpdateEvent`(`SyncEvents.kt:20`) → `/topic/sync` AFTER_COMMIT | Android 行为的唯一上行通道；反馈闭环的消费者挂 `SyncUpdateEvent` 即可，零协议改动 |
| 存储 | SQLite WAL、Hibernate `ddl-auto: update` **只加不删**（README 裁定不用 Flyway；`GalleryTagsIndexInitializer.kt:15` 是启动时建索引的唯一先例）、ADR-0005 PostgreSQL 迁移**planned 未落地** | 所有新表 = 新实体类，零迁移脚本；但索引要按 GalleryTagsIndexInitializer 先例自建 |

### 1.3 Android 侧事实（决定反馈闭环的信号边界）

- 下载管理器 `app/.../download/DownloadManager.java:71`；**无远程触发口**（DownloadService intent 非导出、无 FCM/WorkManager/BOOT_COMPLETED）→ 服务器无法命令手机下载；"委托下载"是反方向（手机→服务器：`GalleryDetailScene.delegateDownloadToServer():1825` → `POST /api/v1/download/add|start`）。
- 同步引擎 `app/.../webui/WebUiSyncEngine.java`（104 KB）：周期默认 10 s（服务器 policy 下发），B9 增量 ledger（`.snapshot/.pending/.ledger`），8 实体+偏好 JSON 三节；`onWebUiSyncApplied():640` 把 pull 到的下载行镜像进内存但**强制不自动开始**。
- 阅读行为埋点全部在 `app/.../ui/GalleryActivity.java`：`persistHistoryPage:1173`（翻页即更新 history.page + time）、`flushReadingProgress:1241`、进度同步节流 60 s。**记录 = 页码+最后阅读时间；不记录 = 停留时长、完读标志、跳过/拉黑**（`dao/BlackList.java` 是评论区用户名单，纯本地不同步）。历史上限 `MAX_HISTORY_COUNT=100`。
- 既有"订阅/更新"全是人工：`SubscriptionsScene.java:65` 只展示 EH 订阅标签；`GalleryUpdateDialog.java autoDownload=false:27` 需要人点按钮。**Android 不存在任何 watchlist→自动下载逻辑。**

### 1.4 前端落点

Vue3+Vite，无 i18n（硬编码中文即可）。设置页单一事实源 `web-frontend/src/views/settings/settingsSections.ts`（加 `{path,label,icon}` + router children + 新 View 即加分区）；导航表 `NavigationDrawer.vue:120 DEFAULT_NAV_ITEMS`（订阅/热门/排行榜已共用 `/?feed=` 模式，"订阅规则"入口放这里最顺）。WS 单例 `src/composables/useWebSocket.ts`：`/topic/jobs/all`（subscribeJob）、`/topic/sync`（syncInvalidation bump→列表静默重拉）——LLM 判定进度、新候选到达提示全部有现成订阅可挂。`src/api/client.ts` 统一 axios 层加一个 `subscriptions.ts` 模块即可。

---

## 2. 功能① 设计：定期更新列表 + 规则自动下载

### 2.1 数据流

```
@Scheduled 心跳(60s, 抄 ProcessingAutomation.periodicScan)
└─ KV 门控: subscription.last_scan + subscription.refresh_interval_minutes (≥5；线上定 240=4 小时，头部追新接受最长 4 小时延迟，sweep 另行推进历史覆盖)
   └─ 单轮翻页数读 KV subscription.refresh.max_pages（默认 2，1–20 封顶；线上配 8，覆盖 4 小时间隔内的新画廊突发）
  └─ availability.isBlocked() 或 session 过期 → 跳过本轮并记账（不重试风暴）
  └─ 每个启用订阅:
       ListUrlBuilder(MODE_SUBSCRIPTION / MODE_NORMAL+关键词 / MODE_TOP_LIST)
         → SiteEngine.getGalleryList（复用现有 client + cookie jar）
         → 新 gid 去重（seen 表）→ 候选入 subscription_candidate
         → 规则引擎（服务端新建）
              ├─ 强规则命中(如语言=ZH且rating≥4.0且非manga:other) → 白名单直下
              ├─ 命中排除规则 → 记 REJECTED 行，永不复评
              └─ 模糊区 → 标记待 LLM 判定（功能②）
         → 命中且预算允许 → DownloadService.addDownload → startDownload
            （gid 幂等 :296；熔断/配额短路时留在队列等下轮，不丢）
JobService.submit(SUBSCRIPTION_REFRESH) 承接手动"立即刷新"
STOMP: 新候选/自动下载 → 复用 syncInvalidation 思路或直接 /topic/jobs
```

### 2.2 新实体（全部 `ddl-auto: update` 自动建表）

- `subscription_rule`：`id, kind(SUB_TAG|KEYWORD|TORRENT|TOPLIST|FAVORITE_PAGE), params(JSON:关键词/命名空间/分类位掩码/minRating/pageMin..同 searchGallery 18 参数), cursor(最后见 gid/posted；EX 用 next= 游标), enabled, label(下载标签), intervalOverride, lastRunAt, lastResult, username, lastModified, deleted`。形态参考 `entity/FilterEntity.kt` + quick_search（后者已含完整搜索参数集，可作 params JSON 的 schema 蓝本）。
- `subscription_seen`：`(subscriptionId, gid)` 唯一 + firstSeenAt —— 增量去重游标，语义照抄 Android B9 ledger 的 gid 集合思路。
- `triage_decision`（功能②共用）：`gid, source(rule|llm|manual), verdict(ACCEPT|REJECT|SKIP), confidence, rationale, model, costTokens, createdAt, actedOn(下载id|null)`。

命名建议落 `web/triage/` 包，与 `web/processing/` 平级。

### 2.3 必须自建的两件事

1. **服务端规则引擎**：现状 FilterEntity 只同步不执行（§1.2）。最小实现 = 对候选 GalleryInfo 跑四条谓词（标题正则/上传者/标签命名空间含与不含/分类位掩码/minRating/语言 `GalleryInfo.generateSLang()` 已有），布尔组合。规则形态**沿用 FilterMode 四元组**，将来把规则编辑器做进 App（复用 `dao/Filter` 同步链路，Android 改动几乎为零）或 WebUI。
2. **配额/频率预算器**：现有代码只有 `downloadDelay` 和 509→retry-continue（`DownloadService.kt:1471/:1358`），**无任何 GPB 记账**（熔断文档明确 509=限流但站点可达，不是熔断信号）。新建 `TriageBudgetService`：订阅刷新每小时请求数上限、每日新增自动下载数上限、LLM 每日 token/调用数上限、509 计数 → 触发延长间隔（冷却），全部状态存 server_config KV。抓取节奏保守起步：单订阅每 30–60 min 拉 1–2 页，`@Scheduled` 心跳只判到点与否，实际抓取排队串行（进程内单线程 executor 即可，别抢下载的 workerPool）。

### 2.4 EH 侧配合（已转正为常规项，2026-12-05 用户确认）

`SiteEngine.addTag:1308/getWatchedList:1279/deleteWatchedTag:1346` 可把服务端 KEYWORD 订阅同步成 EH 账号的 watched tags，让"更新列表"直接是 EH `/watched`（推送式，省轮询宽度）。**用户裁决（2026-12-05）**：Android 端与服务器端共用同一个 EH 账号与订阅（经 `eh_session` 单例 LWW 同步），服务端代管 watched tags 是预期行为——原"默认关"保守开关取消，服务器订阅规则直接读写 EH 账号的 watched tags（Android 端订阅页看到的即同一份状态），不再需要独立开关；解析路径 `noWatchedTags:80` 已在（已验证）。

---

## 3. 功能② 设计：OpenAI 兼容 LLM 甄别

### 3.1 配置面

- server_config 新键：`llm.enabled`、`llm.base_url`、`llm.model`、`llm.api_key`（**加入 `ServerConfigService.isSecretKey():211` 走 `enc:v1:` 加密**）、`llm.daily_call_budget`、`llm.confidence_threshold`、`llm.system_prompt_hash`。默认值经 `initDefaults()` @PostConstruct:74 写入。
- `SettingsService` 加 LLM 节（keep-if-empty 语义照搬 entrypoint_token）；前端 `src/views/settings/` 新增 `server/ai` 分区（settingsSections.ts 三步，见 §1.4）。
- "测试连接"按钮 → 后端 `POST /api/v1/settings/llm/test`（一次极小 completion）。

### 3.2 客户端与判定回路

**运行位置（用户 2026-12-05 确认）**：LLM 甄别只跑在本地服务器（Spring 进程内），Android 客户端零改动、零参与——配置、判定、收件箱全部在服务端与 WebUI；Android 行为信号仅经既有 sync 协议上行（§4）。

- `web/triage/LlmClient.kt`：OkHttp `POST {base_url}/chat/completions`，`Authorization: Bearer`，`response_format={"type":"json_object"}`，超时 30 s，429/5xx 退避重试 ≤2。形状照抄 `ep/OkHttpEntryPointClient.kt`。
- 判定输入（**只用列表级信号**）：title+titleJpn、simpleTags、category、rating、posted、uploader、pages、语言。
  ⚠️ 核验发现（2026-12-05 复评修正）：列表解析器 `GalleryListParser.java` 确实解析每册的标签——`:317` 调 `GalleryDetailParser.parseTagGroups(tbody.children())`、`:465` `gi.tgList = gts.eachAttr("title")` 填平铺标题列表；但 `GalleryInfo.simpleTags` 仍是逗号平铺串，**命名空间/分组结构不完整**。要喂 LLM 完整分组标签只能逐个 `getGalleryDetail`（每次一个 HTTP 请求，配额×N）。对策不变：候选先按强规则粗筛，只对进入模糊区的前 N 条（预算器配额，如 ≤20/轮）拉详情精判，其余仅用列表信号（平铺 tgList 已比简单 simpleTags 丰富，判"标签级"偏好足够）。
- 结构化输出契约（本地 `contracts/triage-schema.md` 增补，不动 openapi 也行）：
  ```json
  {"verdict":"accept|reject","confidence":0.0-1.0,
   "matched":["language:chinese","artist:xxx"],"reason":"…≤80字"}
  ```
  服务端硬校验 verdict 枚举与阈值；非法输出 = 记 SKIPPED，不猜。
- 用户需求的表达：两级——全局 `llm.system_prompt`（自然语言"我喜欢…不要…"，存 server_config，改了就整体重放无副作用因为判定不可变）+ 每订阅规则上的 `llm_hint` 短句。不存"用户画像"长向量，避免过度设计。
- 执行位置：候选判定作为第三个 JobType（`LLM_TRIAGE`，单活+WS 进度即得），或挂在 SUBSCRIPTION_REFRESH job 的尾段 stage（job 契约支持 stage 序列，`docs/plan-2026-08-06-job-progress.md` 附录 A）。
- 动作策略：`llm.auto_download_policy ∈ {suggest, auto_high_confidence, always_auto}`。**强烈建议默认 suggest**——候选列表进 WebUI"收件箱"页（新路由，卡片=封面/标题/标签/判定理由/一键下载/收藏/忽略），理由透明可复核；auto_high_confidence（如 ≥0.9 且预算内）作为二档。误下载 = 真实流量+真实磁盘，且 EH 对删库也花配额。

### 3.3 缓存与成本

- 同 gid 判定结果永久缓存（`triage_decision` 表即缓存；画廊元数据基本不变）。列表重复出现不再花 token。
- 每候选输入 ≤600 token（标题+标签截断），小模型（7B 级）足够做"标签级"判定；批量用一次请求多条（batch prompt + JSON 数组输出）摊薄。参考量级：每天 200 候选×0.5K token ≈ 10 万 token/天——本地 ollama/商用便宜档都无压力，但预算器仍要硬限额（用户 API key 花的是真钱）。

---

## 4. 功能③ 设计：行为反馈闭环

### 4.1 今天已经到服务器的信号（零改动可用）

| 信号 | 载体 | 强度 |
|---|---|---|
| 收藏（+槽位） | `history_info.favoriteSlot` / `local_favorite_info`，sync 上行 | **最强正信号** |
| 阅读进度 | `history_info.page`（服务器 maxOf 合并，ADR-0006 D3）+ `pages` → **page/pages 完读比例** | 强正信号（近似完读） |
| 主动下载（含委托服务器下载） | `download_info.state=3 FINISHED` | 强正信号 |
| 书签 | `bookmark_info.page` | 弱正 |
| 取消/失败/删除下载 | state=4/墓碑 | 弱负（可能只是网络） |
| 忽略候选超过 N 天 | `triage_decision.actedOn IS NULL`（本方案新造） | **中负信号，本方案独有的高质量数据** |
| 搜索词/过滤规则/快速搜索 | 同步上行 | 用于规则建议，不作样本 |
| 用户手动改判 | `triage_decision` 新增 MANUAL 行 | **金标准（可作回归集）** |

`SyncService.push` 成功后已有 `SyncUpdateEvent` → `SyncUpdateHandler.kt:43` AFTER_COMMIT——闭环消费者只需新增一个 `@EventListener`，协议零改动。

### 4.2 闭环分三级，按需解锁

- **L1 阈值自调（先做，纯确定性）**：按规则/订阅统计 precision 代理指标（候选→收藏/下载转化率、忽略率），周期任务把转化率回写 `subscription_rule.stats`；连续低转化的规则自动降级为仅建议、高转化规则允许 auto。审计友好，可一键关闭（KV 开关）。
- **L2 prompt 进化（中期）**：把 `triage_decision` 中"LLM 判定 vs 用户实际行为"不一致的样本（≤K 条，按时间衰减采样）拼进 system prompt 的 few-shot 区 + 定期让 LLM 自己总结一段"偏好摘要"替换 `llm.system_prompt`（人工可编辑覆盖）。判定不可变、摘要可回滚，成本几乎为零。
- **L3 学习排序（远期，默认不做）**：特征 = 表 4.1 全部信号 + LLM confidence；模型 = per-user logistic/GBDT，**权重 JSON 存 `user_preference`**（per-user、LWW 同步、天然跨设备一致）。SQLite+Jetpack AI 标签先例（`GalleryTagsEntity`）说明这层数据量 SQLite 完全扛得住。只有在候选量>数千/月且 L1+L2 不够时才值得。

### 4.3 必须承认的信号缺口（要改协议，建议二期）

现在**没有**：页面停留时长、明确完读标志、跳过/拉黑行为（BlackList 是评论用户名单且不同步）。对策（最小改动面）：
- `contracts/sync-schemas.json` SyncHistory 增可选字段 `lastPageReadTotal`（已读不同页数）与 `completed:boolean`——Android 在 `persistHistoryPage:1173` 路径顺手记一个 `maxSeenPage` 即可；WebUI 阅读器在 `ReaderView.vue` 已有翻页事件，补 history POST 的 payload。
- 可选 `triage_feedback` 轻实体（gid, action=IGNORE|HIDE_CATEGORY|NOTE, ts）进 EntityCollection，把"收件箱忽略"变成一等公民。
- 注意历史 `MAX_HISTORY_COUNT=100` 裁剪：反馈样本要在裁剪前落 `triage_decision.actedOn`，别让闭环数据被浏览历史上限带走。

---

## 5. 契约与 schema 变更清单（评审用）

新增（全部加性，SQLite `ddl-auto: update` 直接吃；破坏性变更无）：
- 表：`subscription_rule`、`subscription_seen`、`triage_decision`（二期：`triage_feedback`）。索引仿 `GalleryTagsIndexInitializer.kt:15` 启动自建。
- REST（`contracts/openapi.yaml` 新 tag `subscription`+`triage`）：`/api/v1/subscription/list|save|delete|run/{id}`、`/api/v1/subscription/candidates?state=`、`/api/v1/triage/decide/{gid}`（人工改判）、`/api/v1/settings` Settings DTO 扩 `llm` 节。
- REST（tag `Subscription`，watched tags 接线）：`GET /api/v1/subscription/watched`（整表）、`POST /api/v1/subscription/watched/add`（`{name, watch=true, hidden=false}`，可订阅可隐藏）、`POST /api/v1/subscription/watched/delete`（按名删除，名字不存在为幂等 no-op）。三者都返回操作后的整表：EH 每次提交回整页，无需补 GET。无新表（账号级共享状态，直读直写 `/mytags`）。错误域：401 `SESSION_EXPIRED`（会话过期）、503 `EH_UNAVAILABLE`（熔断 DOWN），两者都不发探测。刷新链路按 `WatchedTagService.preferWatchedSource()` 判定——它只看本地状态（已登录 + 熔断未 DOWN + 会话未过期），不发请求。
- WS：不新增 topic，复用 `/topic/jobs/all`（两个新 JobType：SUBSCRIPTION_REFRESH、LLM_TRIAGE）+ `/topic/sync`（如加 triage_feedback 实体）。
- Android：一期零改动；二期 SyncHistory 加两个可选字段（fastjson 对缺字段容忍，双端可分开发布）。

## 6. 分阶段落地路线

- **P0（1–2 周当量）规则闭环 MVP，不碰 LLM**：订阅实体+刷新任务（抄 ProcessingAutomation 全套门控）+布尔规则引擎+自动下载+预算器 + WebUI 订阅/候选两个页面。此时功能①端到端可用，功能②③有挂载点。
- **P1（+1 周）LLM 接入**：LlmClient+配置面+LLM_TRIAGE job+suggest 模式收件箱。验收：人工对照 50 条候选判定一致率。
- **P2（+1 周）反馈 L1+L2**：转化统计、阈值自调、prompt few-shot。验收：一周内候选→下载转化率环比提升、误自动下载=0。
- **P3（按需）**：auto_high_confidence 放开、SyncHistory 信号增强、L3。（EH watched-tag 接线已于 2026-12-05 用户确认转正为常规项，并入 P1 服务器侧实现——同一 EH 账号预期共享。）

## 7. 风险与对策

1. **EH 配额与反爬**（最高优先级）：轮询订阅列表是全站最"机器人"的流量。对策：间隔≥30 min、每轮页数上限、509 计数即冷却、熔断 DOWN 静默、优先 EH `/watched`（watched tags）推送式而非全网搜索式轮询（web 后端 `GET /api/v1/gallery/feed?mode=subscription` 已接线，见 §1.2）、复用现有熔断+会话健康检查（`SiteSessionManager.kt:480`）而不是绕过它。**不做**多账号/多 IP。
2. **熔断器无自动恢复**（用户裁决 §0.3，不可改）：定时任务遇 DOWN 一律跳过本轮，恢复依赖用户手动探测——自动化必须"沉默失败+记账"，不得触发探测。
3. **LLM 幻觉/提示注入**：判定是建议不是执行；执行前强规则兜底（rating/语言/黑名单谓词硬校验）；对 EH 标题/标签等外部文本做 prompt 边界包裹；判定输出严格 schema 校验。
4. **成本失控**：三处硬预算（刷新请求数、详情补拉数、LLM token/天）全存 KV 可热调；账单可见（每判定记 costTokens）。
5. **反馈闭环自我强化（回音室）**：低转化规则降级但永不自动删除；收件箱永远保留全量候选入口；每判定可溯源"为什么推荐给我"。
6. **SQLite 并发**：新任务写热表（subscription_seen 每次刷新几十行）量级极小，WAL+busy_timeout=30000 足够；别学 EhImport 开长事务（ADR-0005 触发点教训）。
7. **单用户假设**：所有新表照抄 username 列做纵深防御即可，不做多用户仲裁（ADR-0001）。

## 8. 可行性结论

- 功能①：**现在就能做**，代码量主要在新规则引擎与刷新任务，全部有形状可抄；真正的工作量在配额纪律与 WebUI 管理面。
- 功能②：**架构上零障碍**（外部服务客户端、加密配置、任务进度、设置面全有先例），风险在输入信号粒度（列表页标签不全→详情补拉要预算）与默认策略选择（建议先 suggest 后 auto）。
- 功能③：**弱闭环（L1/L2）现在就能建**——收藏/完读比例/下载终态/忽略/改判五类信号已足以驱动阈值与 prompt 进化；强闭环（L3 学习排序）数据通路存在但信号粒度不足，需要一次小的双端协议增强，建议作为二期。
- 总体建议按 P0→P3 分期，每期独立可交付可回滚；不动同步协议、不引新依赖、不碰熔断语义，与现有 ADR 全部兼容。

## 9. 复评记录（2026-12-05）

应"再评估一下"复核全部锚点与仓库现状，结论：**方案不变，三处事实修正，一条新约束**。

1. **仓库现状**：评估稿写完后无新提交（HEAD 仍 `3b2239d1`，branch `BiLi_PC_Gamer`）；工作区未提交改动仅为 Android Surface Duo 适配（18 文件 +862/−78：GalleryActivity+DuoHingeMonitor、WebUiAutoSyncScheduler ADR-0007 D4 socket/DNS 绑定+retryNow 等），与本方案正交，未推翻任何既有结论。
2. **修正一（更利好）**：EH watched 列表的 URL 是 `{host}/watched`（`SiteUrl.java:82-83`、`ListUrlBuilder.java:55/579`，原稿误写 `/subscription/`）；且 **web 后端已完整接线**——`GET /api/v1/gallery/feed?mode=subscription` → `GalleryService.feedGallery:220` / `feedMode:295` / `buildFeedUrl:300`（需登录态，未登录 `success=false`）。功能①的"更新列表"数据源比原估更近：刷新任务直接复用这条已验证链路即可。
3. **修正二（输入信号比原估好）**：列表解析器确实逐册提取标签——`GalleryListParser.java:317` 调 `GalleryDetailParser.parseTagGroups`、`:465` 填 `gi.tgList`（平铺标签标题）；缺的只是命名空间/分组结构（`simpleTags` 仍为逗号平铺）。§3.2 已改写：列表信号判定"标签级偏好"足够，仅模糊区精判才花配额拉详情。
4. **新约束（用户 2026-12-05 确认）**：功能②只在本地服务器运行，Android 客户端零改动、零参与。与既有设计一致（配置/判定/收件箱全在服务端与 WebUI），Android 行为信号仅经既有 sync 协议上行（§4），不需要任何新协议字段服务于②。
5. 其余锚点抽查（熔断无自动恢复、JobService 单活+STOMP、ProcessingAutomation 门控、ServerConfigService 加密 KV、isSecretKey 只认两键、SyncUpdateEvent 事件总线、前端 settingsSections 三步扩展、无 i18n）全部复核无变化。

复评后的可行性评级维持 §0：①★★★★★、②★★★★☆、③★★★☆☆（弱闭环 L1/L2 可建，强闭环待协议增强）。P0→P3 路线不变。

## 10. 实施状态（2026-12-05）

用户裁决："先不管 2 和 3，优先落地 1。2 和 3 看 1 的能力再评估"（m00835）。据此本轮只交付功能①，②③ 代码已落地但**默认关闭、不进验收**。

**功能① 已实施**（后端 `anotherviewer-web`，前端 WebUI）：
- 规则引擎 `service/SubscriptionRuleEngine.kt`（纯函数，先硬拒后软判，信息不足归 AMBIGUOUS）＋ 26 例测试。
- 刷新编排 `service/SubscriptionRefreshService.kt`（熔断/会话/预算三重门 → 拉列表 → seen 判重 → 判定 → ACCEPT 自动下载 / REJECT 记账 / AMBIGUOUS 留收件箱）。单规则 `intervalOverride` 只可拉长间隔，取 `max(override, 全局间隔)`。
- 预算器 `service/SubscriptionBudgetService.kt`（小时请求上限 12、日自动下载上限 30、509 冷却 30 min，全 KV 可热调）＋ 15 例测试。
- 调度 `subscription/SubscriptionScheduler.kt`（门控形状照抄 `ProcessingAutomation`：KV 开关、到期判断、先写水位防重试风暴、单线程 executor 不抢下载池、熔断静默）+ 手动触发走 `JobType.SUBSCRIPTION_REFRESH` 单活守卫。
- REST `api/SubscriptionController.kt`（list/save/delete/run/candidates）＋ `dto/SubscriptionDto.kt`；实体 `subscription_rule` / `subscription_seen` / `triage_decision`。
- **EH 原生 watched tags 双向管理**：修掉 core `Settings.isLogin()` 硬编码 `false` 的桩（改为 `volatile` 标志由 `SiteSessionManager` 单向镜像会话态），新增 `service/WatchedTagService.kt` + `api/WatchedTagController.kt`（列表/加/删，删除走 EH mass-modify 分支）＋ 23 例测试 + 6 例会话语义测试。
- 前端：`ServerSubscriptionSettings.vue`（规则 CRUD）、`ServerWatchedTags.vue`、`SubscriptionInboxView.vue`、`api/subscription.ts` / `api/subscriptionRules.ts`。
- 集成测试 `integration/AutoHarvestFlowTest.kt`（19 例，覆盖新 gid→候选、ACCEPT→add+start、REJECT 不重评、已见跳过、熔断静默）。

**已实现但本次不作为验收目标**：② `triage/`（LlmClient/LlmTriageService/TriageBudgetService/TriageScheduler + `llm.*` KV + `ServerAiSettings.vue`）、③ `feedback/`（RuleStat/FeedbackService/BehaviorEventListener）。两者默认关闭（`llm.enabled=false`、`feedback.enabled=false`），编译与测试均绿。

**验收基线**：`:anotherviewer-web:compileKotlin`/`compileTestKotlin` 绿；①②③ 相关 119 例测试全绿（6 个类：规则引擎 26 / 预算 15 / 集成 19 / watched 标签 23 / 会话 25 / 反馈 11）；前端 `typecheck` 0 错、`build` 通过、1367 例全绿；模块全量测试 1544 例中 39 例失败，与改动前基线为**同一批**未触碰文件（storage/health/integrity，Windows 路径分隔符等既有问题）。

## 11. 交付后修补（2026-12-05，commit 480a22a7）

首轮提交（33437cf0）后复核发现四处前端/后端契约不一致与一处链路缺失，已全部修掉：

1. **收件箱封面恒空白**（链路缺失）：`triage_decision` 无 thumb 列，候选 DTO 也不带图。补 `TriageDecisionEntity.thumb`（512），刷新与 LLM 判定两处落库，`CandidateDto` 与两个 `toDto()` 透出；前端本就按 `/image/proxy` 取图，补齐后自动生效。
2. **`api/triage.ts` 与后端不同形**：`inbox()` 读裸数组/`{candidates}`，后端实发 `{success,data,total}`；`decide()` 返回 `boolean`，后端返回改判后的行；`state` 缺 `skip` 档。按 `TriageController` 实际行为重写。
3. **`CandidateState` 缺 `skip`**：后端把 state 直接 uppercase 当 verdict 过滤，`skip`（模型输出不可用的服务端兜底档）本就可取，前端类型与状态过滤补齐该档。
4. **规则表单漏字段**：后端 `SubscriptionRuleParams` 早已支持 `language`/`uploader`/`titleRegex`，表单未暴露。三者作为客户端侧后置过滤补入对话框与 payload。

另补 `contracts/openapi.yaml` 的 Triage / Feedback 两个 tag、8 条路径与 12 个 schema（此前只写不清契约），并新增 `triage.spec.ts` / `feedback.spec.ts` 共 10 例 API 层测试。

## 12. 收件箱降级为「候选记录」（2026-12-06）

用户试用后的裁决（m00003）：收件箱作为**下载前的必经中转站**不成立，订阅命中的作品应当直接落地；连带的 LLM 甄别提示、页码范围、下载标签、位掩码输入框一并从规则表单里撤掉。改动如下。

**1. 收件箱不再是中转站。** 之前 AMBIGUOUS（信息不足）只记一行 `PENDING` 判定等人工在收件箱处理，实际等于"规则命中了却什么都没发生"。现改为 `SubscriptionRefreshService` 的 AMBIGUOUS 分支同样 `tryAutoDownload`，判定仍写 `PENDING`、`actedOn` 指向下载行——**verdict 保留了"这条是模糊命中"的信息**，将来 LLM 接上时 `TriageScheduler.runTriageOnPending` 捞的还是同一批行，闭环不用重做（`service/SubscriptionRefreshService.kt:192-201`）。

**2. 收件箱入口从导航移除，页面保留。** 功能②③（LLM 甄别、行为反馈）代码仍在且默认关闭，页面有留存价值，改名「候选记录」并只从设置 → 服务器一项进入（`views/settings/settingsSections.ts`）；抽屉主导航删掉该项（`components/layout/NavigationDrawer.vue`、`App.vue` 的 `routeToNav` 同步）。收件箱内的「一键下载」改「加入下载」，落到后端既有的幂等 `addDownload`（已在下载里则提示"已经在下载里了"）。

**3. 规则表单重排。** 原对话框把 12 个参数平铺在 560px 宽的单列里，无分组无说明；现改为 720px 三段式（规则 / 筛选 / 运行），每组带一句人话说明，列表行补 `describeRule()` 摘要。同时修掉两处既有错误：`SORT_OPTIONS` 把 `2` 标成"下载数"、`3` 标成"评分"（后端契约实为 `2`=评分降序、`3`=标题升序），以及 `advanceSearch: 0` 硬编码。

**4. 撤掉的四个字段及其理由。**
- **LLM 甄别提示**：`LlmTriageService` 的 systemPrompt 传的是空串，该字段全仓无消费点，等 LLM 接入再补（DTO 层保留，`llm.enabled=false`）。
- **页码起点/终点**：`ListUrlBuilder` 只在 advsearch 分支发 `f_spf`/`f_spt`，而订阅侧 `buildRuleUrl` 只在 `advanceSearch > 0` 时赋值、表单又恒传 0，两处叠加后**是个死参数**。搜索页去掉，订阅侧不填，字段保留在 DTO。
- **下载标签**：规则的 `label` 只是把命中项塞进某个下载标签页，与作品自带 Tag 重复。表单不再暴露（`label` 仍按 0 提交，下载页的标签功能原样保留，`DownloadService.moveDownloads/createLabel/deleteLabel` 未动）。
- **排除分类位掩码**：数字输入框（`0 = 不筛`）换成可点的分类网格 `CategoryTable`（搜索页同款彩色块），提交时仍换算成同一个位掩码，**后端语义零改动**。

**5. 验证。** `npm run typecheck` 0 错、`npx vitest run` 112 文件 1401 例全绿、`npm run build` 通过；后端新增 `AutoHarvestFlowTest` AMBIGUOUS 用例（断言落下载 + verdict 仍 PENDING + actedOn 非空）并通过。模块全量后端测试仍有 36 例失败，与 §10 记录的同一批 Windows 路径类既有问题同源。

## 13. 标签能用了（2026-12-06）

用户试用后又指出上一版仍办不到最普通的一件事 —— "每天下载最新的中文本子，但我不想看女同、男同、NTR、R18G"（m00951）。查下来不是表单排布问题，是**两个谓词从上线起就是失效的**，加上 AMBIGUOUS 无知觉地放行。

**1. 标签匹配根本对不上。** 列表解析器把标签拼成 `namespace:tag`（`client/parser/GalleryListParser.java:320` 的 `group.getName() + ":" + tag`），规则引擎却用 `tags.contains(it)` 做全串相等 —— 用户按界面提示填 `yuri`，实际存的是 `female:yuri`，**永远不命中**；排除标签因此形同虚设。单测全用裸标签做 fixture，把这个缺口盖住了。现在 `SubscriptionRuleEngine.matchesTag`（`:147`）接受两种写法：裸名按「任一命名空间命中即算」，带冒号则要求全串相等（`misc:ntr` 不会误吃 `misc:ntorare`）。`includeTags`/`excludeTags` 同走该谓词。

**2. 语言写可读名也不成立。** 推断结果与 `f_sl` 用的是 `GalleryInfo.S_LANG_ZH`（`ZH`），表单 placeholder 却教用户填 `english / chinese`，`uppercase()` 后变成 `CHINESE` 永不相等。现在 `normalizeLanguage`（`:163`）把可读名折成两字母码，直接填 `ZH` 也照收；表单改下拉，不用再记。

**3. 语言标签缺失时静默放行。** AMBIGUOUS（列表数据判不了）此前一律 `tryAutoDownload`，于是"只要中文"把没打语言标签的日文原版也拖进来。新增规则级 `ambiguousPolicy`（`DOWNLOAD` 默认 / `SKIP` 先不下载），SKIP 下命中仍记 `PENDING` 进候选记录，等 LLM 接上再判。

**4. 标签靠手打。** 站点有 `tagsuggest` API，测过可直接用（`POST api.php`，body `{"method":"tagsuggest","text":"futa"}`，回 `{"tags":{"1067":{"ns":"female","tn":"futanari"},…}}`，10 条）。新增 `service/TagSuggestService.kt` 代理它 —— 复用会话客户端以保证 cookie/指纹一致，异常降级空列表；前端新增 `components/form/TagInput.vue`（chip + 防抖补全，`role=combobox`，键盘全通），必含/排除两处都换掉，输入的裸名自动补成 `female:futanari`。

**5. 筛选面不再只给关键词流。** 原先 `kind === 1` 才展开筛选段，订阅标签流同样会被 NTR/女同污染，现所有类型共享该段。

**验证。** `npm run typecheck` 0 错、`npx vitest run` 114 文件 1422 例全绿；后端新增 `TagSuggestServiceTest`（10 例，MockWebServer）、`SubscriptionRuleEngineTest` 补 6 例（命名空间匹配/`character:yuri` 不误伤/可读语言名/chinese+四排除正反例）、`AutoHarvestFlowTest` 补 SKIP 用例。全量后端测试期间暴露过一次真回归：`TagSuggestService` 注入 `OkHttpClient` 而它不是 bean，`StaticAssetsServingE2ETest` 等 20 例 `Failed to load ApplicationContext`；改注 `SiteSessionManager`（沿用 `WatchedTagService` 的写法）后复跑全绿。

**线上实测（141，规则 `language=chinese, excludeTags=[yuri,yaoi,netorare,guro], ambiguousPolicy=SKIP`）。** 真跑一轮 46 条候选：14 ACCEPT / 32 REJECT，0 条被下载（SKIP 生效）。ACCEPT 的 rationale 一律是 `no excluded tags; language ZH` —— 证明可读语言名在服务端确实折成了 `ZH`、排除标签确实拦得住 `male:yaoi` 与 `female:yuri`。顺带确认 `scripts/smoke-subscription.sh` 的补全代理在线可用（`futa` → `female:futanari`，`female:yur` → `female:yuri`）。

## 14. 补全改吃本地词库，不打站点（2026-12-06）

§13 第 4 条的补全虽然能用，但每次敲键都要打一次站点 `tagsuggest`：吃会话额度、受墙与限流影响、单次往返几百毫秒，而且**只认英文前缀**——用户脑子里是「百合」，得先知道英文拼 `yuri`（用户 m01749 也问了能不能不吃站点 API）。

**词源。** 改用 [EhTagTranslation/Database](https://github.com/EhTagTranslation/Database) 的发布镜像（CC BY-NC-SA 3.0 CN）：`db.text.json` 4.28 MB、13 个命名空间、4.5 万条 `namespace:tag` → 中文译名，压缩后几百 KB。上游是单文件覆盖，`head.sha` 用来跳过无变化的重复导入。

**落地。** `entity/TagDictionaryEntity.kt` + `repository/TagDictionaryRepository.kt`（`tag_dictionary` 表，`(tag_namespace, tag)` 唯一，tag/translated 建索引）+ `service/TagDictionaryService.kt`：`refresh()` 下载 → 只取 `data[].namespace` 与 `data[].data{tag:{name}}`（`rows`/`reclass` 是元信息，跳过；无 `name` 的条目跳过）→ 单事务 `delete` + `jdbc.batchUpdate` 全量替换（4.5 万条逐条比对不值得，整替换还天然处理上游删标签）。启动 30 秒后首次、之后每 24 小时一次；**任何失败都保留旧库**——词库过期一周没人察觉，清空则补全立刻瘫。

**检索。** `suggest()` 剥掉 `namespace:` 前缀转成命名空间过滤（与站点同语义），裸名则**跨全部命名空间**——`yuri` 能出 `female:yuri`。中文走同一条路（`translated like '百合%'`），这是站点 API 给不了的能力。LIKE 里 `%`/`_` 预转义。

**接法。** `TagSuggestService.suggest` 改为本地优先：本地有结果直接返回，**一次网络都不发**；只有本地空（词库还没拉下来或确实是冷门新标签）才回退站点，站点异常仍降级空列表。`TagSuggestionDto` 加 `translated`，前端候选行右侧淡出显示中文名。设置页「更新标签词库」按钮走 `POST /subscription/tag-dictionary/refresh`（同步，回导入条数，0 表示没变化或失败）。

**坑。** JPQL 的 `escape '\'` 在三引号 Kotlin 串里只有**一个**反斜杠；写成 `'\\'` 会被 Hibernate 判成"两字符转义符"，`TagDictionaryRepository` 直接建不出 query，进而 `ApplicationContext` 加载失败、25 个 Spring 测试类连带红掉（146 例）。是这次唯一一次真回归。

**取源要过两关。** `raw.githubusercontent.com` 在国内多数线路是黑洞式超时——不报错，就挂着到超时。所以：

- 镜像与官方源**并行**发，第一条下完的胜出，不是串行排序。这条是在 141 上被现场纠正的：官方源那天并不是连不上，而是**连得上但只有 6.5 KB/s**（90 秒 591 KB / 全量 4.28 MB）；可没过十分钟，同一条 jsDelivr 也从 4 秒掉到 9.9 KB/s。线路速度随机性太大，怎么排序都会撞上慢的那条，并行才只需等最快的一条。
- 除了 `readTimeout`，每条线路另加 45 秒**总时限**在循环里掐：慢速滴流对端每次都能在 30 秒内挤出几百字节，`readTimeout` 永远不触发，靠它管不住。全失败才把各自的失败原因拼起来报，免得只看到最后一条镜像的 DNS 错就误判成"上游坏了"。
- 失败计数按**整条 url**做 key，不能按 host：`ConcurrentHashMap` 里两条同 host 的源会互相覆盖，`size` 永远差一，`CountDownLatch` 就此永远不放开（第一版就是这么挂的，jstack 看到 worker 全空转、主线程死等 latch）。
- 代理优先用应用里配的那个（`WebProxyManager.activeProxy()`，与站点流量同一处配置）；没配才读 `HTTPS_PROXY`/`HTTP_PROXY`（Windows 上大小写两种都出现过，都认），最后直连。`NO_PROXY`/本机回环跳过。**注意 `HttpURLConnection.proxy` 只能在开连接时给**（`URL.openConnection(proxy)`），事后赋值静默无效。
- 这一层不是为了家用机："词库能不能拉下来"取决于那台机器的国际出口，和用户用不用代理无关。
- 刷新加 `ReentrantLock` 串行：定时任务和设置页按钮很容易撞车，撞上时后者会因为 `lastSourceSha` 已被写而只拿到 0（看着像没生效），两次全量 delete+insert 交错还会互相锁表。

**验证。** 新增 `TagDictionaryServiceTest`（11 例：裸名跨命名空间、带冒号收窄、命名空间大小写、半截 `female:` 铺开、中文路径、通配转义、译名仅在有时下发、limit 上下界、主源死了走镜像、慢源被并行绕过、全死报原因）+ `TagDictionaryRefreshTest`（10 例，真起本地 HTTP server 喂样例 JSON：只导入有译名的条目、`rows` 整组跳过、整表替换、同 sha 跳过、非 200/坏 JSON/空解析/断网四种都保留旧库、并发刷新串行 + `TagSuggestServiceTest` 补 3 例（本地命中不发请求、本地空才回退、站点结果无译名）+ `TagInput.spec.ts` 补 3 例（显示译名、无译名不渲染、中文照样触发补全）。`vue-tsc` 0 错、`vitest` 114 文件 1425 例全绿。后端全量失败 40 例，与 `fail-after.txt` 基线逐类一致（11 个类，全是 Windows 路径类既有问题），`anotherviewer-core` 0 失败。

**实测。** 起真进程跑两轮：有系统代理时导 45108 条；**摘掉全部代理变量**时两秒内经镜像导入同样 45108 条。141 上线后：首次自动拉取在 jsDelivr 上 257 秒内完成、库内 45108 行，`百合` 与 `yuri` 都首发 `female:yuri`。`yuri`/`百合` 的排序列依次是完全相等、标签名前缀、其余中文名前缀、命名空间优先级（female/male/mixed/other/language/misc 优先）、长度、字母序。

## 15. 移动端拉黑沿用（2026-12-06）

用户提出「我在移动端做的拉黑、block 操作需要能够沿用到这套预设中」。查下来不是缺同步——是**同步早就有、服务端却从没读**。

**1. 拉黑的真实载体是 `Filter`，不是 `Black_List`。** Android 的「Block the uploader」「Block the tag」走 `SiteFilter.addFilter`（`client/SiteFilter.java`），写本地 `FILTER` 表，四个模式 `MODE_TITLE/UPLOADER/TAG/TAG_NAMESPACE`（0..3）。这张表经 `WebUiSyncEngine.fillFilters`（全量推）→ `SyncService.applyFilterFields`（`type = dto.mode`）落服务端 `filter` 实体——链路完整，`FilterRepository` 也一直有 `findByTypeAndEnabled` 之类的查询。而 `Black_List` 是评论区用户名单，纯本地、不上行、与本需求无关。

**2. 缺口在消费侧。** 服务端 `filter` 表此前**没有任何执行侧读者**：订阅刷新拉到的作品完全无视用户拉黑过的上传者/标签，「排除分类位掩码」之外的一切负向偏好都只存在于手机本地。这是本轮唯一的实质缺口。

**3. 接线（最高优先级硬拒）。** 新增 `service/BlockFilterService.kt`：每轮刷新取一次快照（只读、墓碑与停用行不参与），折成 `BlockedFilters{titles,uploaders,tags,tagNamespaces}`。`SubscriptionRuleEngine.evaluate` 增加第三个参数 `blocked`，**排在所有规则谓词之前**——拉黑是显式意图，不该被规则的正向条件翻盘（含"规则本无谓词"的纯拉取流）。四类语义逐条对齐 Android `SiteFilter`：标题按子串（`title.toLowerCase().contains`）、上传者大小写不敏感精确、标签裸名跨命名空间/带冒号全串、命名空间命中该前缀任一标签。命中即 `REJECT`，理由写进 `triage_decision.rationale`（`blocked uploader '...'` / `blocked tag '...' present` / `blocked tag namespace '...'`）。

**4. WebUI 可见。** 新增只读 `GET /api/v1/subscription/blocks`（`BlockedFilterDto`）与订阅规则页的「手机端拉黑」分区，按四模式分组展示 chips，并写明"增删请回到手机端"——`filter` 行没有时间戳，双端同时改会互相覆盖，所以服务端不提供编辑入口。

**5. 验证。** 后端 `SubscriptionRuleEngineTest` 补 8 例（上传者大小写/无谓词规则仍拦/标题子串/裸标签跨命名空间/带冒号不误伤/命名空间/拉黑优先于全部正向谓词/空快照不出现拉黑通过项）+ `AutoHarvestFlowTest` 补 5 例（上传者拦截不下载、标签拦截压过无谓词规则、命名空间拦截只拦该命名空间、标题拦截、停用与墓碑过滤器不生效），连同既有用例 66 例全绿（`JAVA_HOME=/usr/lib/jvm/java-27-openjdk`，141 上编译通过；该机只有 JDK 27，项目语言级别 21 由 `sourceCompatibility` 约束，无需 toolchain）。前端 `vue-tsc` 0 错，`ServerSubscriptionSettings.spec.ts` 新增 3 例拉黑分区用例通过。测试期间被自己写出的真 bug 拦下一次：命名空间判断最初只看第一个带冒号的标签（`firstNotNullOfOrNull` 返回首个非 null 值，`language:` 先命中就停了），已改为在谓词内部逐标签判 `in blocked.tagNamespaces`。

**仍缺（明确不做）。** 评论层用户黑名单（`Black_List`）与"跳过/完读"信号不在本轮范围。

### 15.1 升级为全局过滤（2026-12-06，同日追加）

用户裁决：「用户手动进行的 block 应当具有最高优先级且是全局性的，唯一的例外是用户手动通过链接等方式访问具体的画廊或主页」。**两处边界当场对齐**：WebUI 首页（最新列表）也是站点列表，**同样过滤**；本地库（下载/收藏/历史）里的存量条目**不隐藏**——否则列表里看不见、文件却还占着磁盘，管理入口会凭空消失。

**1. core 那个 `SiteFilter` 是恒真桩。** `anotherviewer-core/.../client/SiteFilter.java` 原本 17 行、每个谓词无条件 `return true`，而 `SiteEngine.getGalleryList` 末尾**固定**调 `fillGalleryList(..., filter = true)`，逐条调它的 `filterTitle/filterUploader/filterTag/filterTagNamespace`（`SiteEngine.java:215` 与 `:250`）。也就是说：所有站点列表早就"过了一遍过滤器"，只是那个过滤器什么都不筛。真正的实现在 `app/.../client/SiteFilter.java`（281 行），但依赖 `android.util.Log`、`SiteDB`、生成的 `dao.Filter` 三样 Android 专有物，纯 JVM 的 `anotherviewer-web` 引不到。`app` 模块**不依赖** `anotherviewer-core`（`settings.gradle` 三个平级模块），所以改写 core 那份不影响手机端。

**2. 把桩换成真实现。** `SiteFilter` 重写为可注入的规则集：`Rule{mode,text}` + `install(List<Rule>)` / `reset()`，默认空实例（= 恒真，任何未接线的调用方行为不变）。四类语义逐条对齐 Android：标题子串、上传者精确（大小写不敏感）、标签裸名跨命名空间/带冒号全串相等、命名空间前缀。`Rule` 构造器内统一归一化（上传者保留原串、其余小写），调用方传什么都行。`needTags()` 只在存在标签/命名空间规则时为真——沿用 core 既有的"要不要补拉 gdata 标签"开关。

**3. 唯一真相是 `SiteEngine.sSiteFilter`。** 列表路径读的是这个静态字段，所以 `SiteFilter.install()` 同时刷新它；`SiteEngine.initialize()` 改为**只在 null 时**播种，否则 web 启动时先装规则、后被 `GalleryLookupService.init()` 覆盖，拉黑会静默清空。

**4. 生效链路。** `BlockFilterService` 新增 `install()`：读 `filter` 表（墓碑与停用行除外）→ 整表替换注入 core。触发点三个：启动 `@PostConstruct`、`SyncUpdateEvent` 中 `counts["filters"]` 非空时（`@TransactionalEventListener(AFTER_COMMIT)`，回滚不装；回收站恢复/清除也走这条，因为它同样广播 `filters` 计数）、以及单测里手动调用。**整表替换而非增量合并**——用户在手机上删掉一条拉黑，下一次安装必须让它消失。

**5. 榜单单独处理。** `topListFeed` 走的是 `SiteEngine.getTopList`，不经过 `fillGalleryList`，因此绕开了 core 过滤。而它的行**只有标题**（`TopListParser` 只填 `value`/`href`，`gid`/`token`/`tag` 恒空），没有上传者/标签可比。所以出口处按标题类拉黑过滤（`GalleryService.topListBlocked`），缓存存未过滤结果、过滤在出口做——手机上新拉黑最多延迟一个缓存 TTL（5 min）。

**6. 详情页照旧放行。** 详情、图片页、阅读器都不经过 `fillGalleryList`，所以"通过链接直接打开某部作品"天然不受影响，无需额外例外开关。

**7. 双层判定的取舍。** core 已过滤一遍，`SubscriptionRuleEngine` 仍保留自己的拉黑谓词。原因：规则引擎是纯函数、可单测、也是"这条为什么被拒"的可追溯点（理由写进 `triage_decision.rationale`）；代价只是几个字符串比较，换来不依赖"调用方一定走过列表路径"这个隐含前提。

**验证。** 新增 `SiteFilterTest`（16 例：空规则恒真、`reset` 清空、上传者大小写/精确非子串/缺失不命中、标题子串/大小写/缺失不命中、裸标签跨命名空间、带冒号不误伤 `character:yuri`、命名空间前缀非子串、`needTags` 仅在标签类规则时、四谓词任一命中即整体拒）+ `BlockFilterServiceTest`（9 例：安装后列表拦截上传者、安装后拦截标签与命名空间、整表替换让删除生效、墓碑与停用不安装、空文本跳过、快照分组、启动失败不抛保持空）。全量后端 1691 例、core 全绿（4 个 `IntegrityControllerTest` 409 失败为会话前 `JobService` 未提交改动所致，与本次无关）；前端 `vue-tsc` 0 错、114 文件 1428 例全绿。

**实现期间被单测拦下的真 bug。** `Rule` 最初不自带归一化、只靠注释要求调用方归一化，于是 `filterTitle` 的 `contains` 对小写规则与大写标题不匹配（`UGLY` 规则匹配不到 `ugly thing`）。改为在 `Rule` 构造器里统一归一化后修复——这条正好说明为什么"注释约定"不如类型/构造器强制。

### 15.2 WebUI 右键拉黑（2026-12-06，同日追加）

用户反馈：「web 端无法通过右键（或长按）点击上传者或 tag 进入二级菜单」。查下来有两层原因：`CardContextMenu.vue` 组件其实**早就存在**且功能完整（Teleport + 视口钳制 + Escape/外部点击/滚动关闭），但**全仓零使用者**；搜索页那条「搜索无多选，menu 不接线」的注释更把入口明确关掉了。

**1. 服务端写入。** 之前 `/subscription/blocks` 是只读的，WebUI 无法拉黑。新增 `POST /subscription/blocks/add|delete`（`BlockedFilterAddRequest{type,text}`）→ `BlockFilterService.add/remove`：写同一张 `filter` 表，来源标记 `stampServerProvenance(..., PROVENANCE_FALLBACK_DEVICE="server")`（`platformOf` 归 web 侧），因此**手机端会随 sync 看到同一条**。已存在同 `(type,text)` 的行走**复活**而非新增——同步合并按业务键去重，重复行会让以后所有派生查询都要容错。写入后立刻 `install()`，`remove` 走墓碑化（与手机端删除同语义）。

**2. 前端入口（两处，同一套语义）。** 搜索结果行与详情页的**上传者 / 标签**都支持右键（桌面）= 长按（触屏，浏览器派发 `contextmenu`）→ `CardContextMenu` 弹出「拉黑上传者「x」」/「拉黑标签「ns:tag」」。左键行为保持原样（上传者 → `uploader:` 搜索，标签 → `namespace:tag` 搜索），与右键互补：左键想看更多，右键不想再看。`TagChip` 增加 `contextmenu` 事件透传（带原始事件用于定位）；`AppListRow` 行级 `preventDefault` 被内部元素的 `.stop` 拦下，不会顺带触发多选。

**3. 详情页也放行。** 详情页本身不参与过滤（用户显式打开 = 显式意图），所以详情页拉黑只影响"以后是否自动下载 / 是否出现在列表里"，不改变当前这一页——与 15.1 的例外条款一致。

**验证。** `SearchView.spec.ts` +3 例（右键上传者→菜单→`addBlock(1,'artist_x')`、右键标签→`addBlock(2,'tag one')`、左键上传者→走搜不拉黑不进详情）；`GalleryDetailView.spec.ts` +3 例（右键上传者→`addBlock(1,'someone')` 且不触发左键搜索、右键标签→`addBlock(2,'female:big breasts')`、Escape 关闭不写任何行）；`BlockFilterServiceTest` +5 例（写入归一化并立刻生效、标题/标签小写、墓碑复活不新增重复、删除墓碑化后立刻不再拦、未命中幂等）。前端 `vue-tsc` 0 错、114 文件 1434 例全绿；后端 1696 例（4 个 `IntegrityControllerTest` 409 仍为会话前 `JobService` 未提交改动所致）。

**测试替身的选择。** `BlockFilterServiceTest` 第一版用 Mockito 打桩仓储，被 `any()` 在 Kotlin 重载上的 null 行为绊住（`NullPointerException: any(...) must not be null` + `InvalidUseOfMatchersException` 连锁）。改用内存 `FilterRepository` 替身后反而更准——被测的正是「同键去重 / 墓碑复活 / 整表替换」这些仓储语义，打桩等于把待验证行为自己写一遍。





