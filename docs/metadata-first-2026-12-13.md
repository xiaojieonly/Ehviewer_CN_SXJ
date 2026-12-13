# 元数据优先：抓取与判断解耦（2026-12-13）

## 目标

用户要求：**先把元数据完整抓下来存盘，再在元数据基础上做判断**。

现状（改造前）是「边爬边判」：列表页元数据一到手，规则引擎立刻 accept/reject；
详情级字段（体积、收藏数、种子数、完整标签）只有真正下载某个画廊时才顺手抓。
这套结构的两个问题：

1. 列表页标签只是**预览子集**，规则看到的标签可能不全，判定证据不足；
2. 换规则试错要重新打上游——EH 风控下这是最贵的部分。

## 分层

| 层 | 表 / 服务 | 内容 | 谁写 |
| --- | --- | --- | --- |
| 列表级事实 | `subscription_meta`（`meta_level = list`） | gid/token/标题/分类/评分/页数/上传者/发布时间/列表标签/语言 | 刷新与追补的 `cache()` |
| 详情级事实 | `subscription_meta`（`meta_level = detail`）+ `gallery_tags` | 体积/收藏数/种子数/完整标签（`namespace:tag`） | 详情补全 sweep |
| 判定记录 | `triage_decision`（按 gid 缓存，复用） | verdict/rationale/来源规则 | 判定时写 |
| 原始证据 | `logs/crawl-audit-*.jsonl` + `logs/crawl-raw/<date>/` | 每条列表项/详情解析结果/原始 HTML | 抓取时落 |

旧库升级：新增列全部可空（SQLite `ALTER TABLE ADD COLUMN` 不能加 NOT NULL 列），
`meta_level IS NULL` 语义等同 `list`。

## 详情补全 sweep（本层新增）

- 服务：`anotherviewer-web/.../service/SubscriptionMetaHydrationService.kt`
- 心跳：`@Scheduled(fixedDelayString = "${anotherviewer.subscription.detail.scan-interval-ms:60000}")`
- 执行：独立单线程 `subscription-detail`，与订阅刷新/追补互不阻塞
- 候选：`meta_level` 为空或 `list`、token 非空，按 first_seen 新的优先
- 单条流程：`GalleryLookupService.fetchDetailFresh`（经共享 client + 3-5s 页节拍）
  → 合并字段 → `gallery_tags` 整组替换 → `meta_level = detail`
- 失败：累计 `detail_attempts`，达上限（默认 3）标 `failed` 不再重试；
  EH DOWN 时整轮跳过
- 开关/批量（KV）：
  - `subscription.detail.enabled`（默认 false）
  - `subscription.detail.batch_size`（默认 20/轮）
  - `subscription.detail.max_attempts`（默认 3）

## 观察

- `GET /api/v1/subscription/meta-cache/stats` → `rows/pendingDetail/detail/failed`
- `POST /api/v1/subscription/meta-cache/hydrate/run` → 手动触发一轮（异步受理）
- 日志：`元数据补全：本轮完成 N 条，剩余待补 M 条`；
  失败：`元数据补全失败达上限，标记 failed：gid=... attempts=...`

## 上线顺序

1. 部署本版本（新列自动迁移，默认开关关闭）；
2. 观察 `pendingDetail` 规模（≈ 存量缓存行数）；
3. 设 `subscription.detail.enabled=true`、`batch_size=20~30`；
4. 观察 `detail` 增长与 `failed` 占比；异常 gid 会被自动标 `failed`；
5. 补全完成后，离线筛选/换规则重判即为零额外请求（`meta-cache/evaluate`）。

## 未做（后续）

- 判定下沉：刷新时只收集与缓存，不立即 accept/reject；由独立的离线批筛按
  「新规则」反复评估同一批元数据（用户提到的两阶段重构）。
- 详情补全与追补/刷新共用预算的显式配额（当前靠各自节拍与批量约束）。
