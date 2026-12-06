# 存量条目元数据补全与定期巡检

状态：**已实施**（P0/P1/P2 全部落地；评论管线已于同日并入本方案，见 §3 与
`docs/plan-2026-12-06-comment-capture.md`）。日期：2026-12-06。分支 `BiLi_PC_Gamer`。

需求来源（用户原话摘意，m00003）：

> 现在过往已下载的条目的元数据不够完善，你需要检查：1. 数据库中这些参数如何存档记录
> 2. 是否有办法可以定期爬取/刷新现有记录

用户在 m00684 选定「P0 + P1 + P2 全套落地」，巡检节奏自定「先做每七天一次吧」。
m03630 追加：评论是元数据的一部分，不该单独一个逻辑；用户在下载页面点开条目要自动同步最新数据。

---

## 0. 结论速览

**旧条目的元数据不是"没存"，是"某些写入路径根本没写、某些字段上游从来不给"。** 三处断点：

| 断点 | 位置 | 后果（库内实测 2026-12-06） |
| --- | --- | --- |
| 新下载行只写 4 列 | `DownloadService.kt:307-330`（`titleJpn=""`、`category=0`、posted/uploader/rating/simpleTags 全不写） | 8161 条下载行里 `titleJpn` 空 517、`titleJpn==title` 195 |
| 历史行同族 | `HistoryService.kt:114-181` 的 existing 分支只更新 time/mode/page | 15782 条历史行里 `titleJpn` 空 1911、thumb 空 585、`category=0` 598 |
| 详情 DTO 只在内存里补 | `GalleryService.kt:558-607` `enrichHistoryDetail` 用 `dto.copy()`，**从不回写** | 打开一次详情不改善任何库值 |

上游侧：HTML 详情只给 title/titleJpn/thumb/category/posted/uploader/rating/pages，**不给 tags**；
`gallery_tags` 表除旧库导入外零写入；core 的 `SiteUtils.getCategory` 是返回 0 的桩，`SiteFilter.needTags()`
恒 false，于是列表/详情两条路径的 category 与 tags 都恒空。

修复分三层：**先把写入路径补全（P0）**，避免修完又被写空；**再用 gdata 批量回填存量（P1）**；
**最后挂 7 天巡检（P2）**，同时顺带修好 category/tags 的解析。

补不上字段的行（上游本就没有 `title_jpn`、token 已失效）永远满足「缺字段」条件，因此每行带一个
`metadataCheckedAt` 巡检戳做重试退避（§3.2、§5）；否则每一轮都会把同一批必然失败的请求再打一遍。

---

## 1. 背景与实测

### 1.1 字段落库位置

元数据字段全在 `GalleryInfoBase.kt:12-67`（`download_info` / `history_info` / `local_favorite_info`
三张表共用）：`title`(:15)、`titleJpn`(:18)、`category`(:24)、`posted`(:27)、`uploader`(:30)、
`rating`(:33)、`simpleLanguage`(:39)、`simpleTags`(:42)、`pages`(:66)。
`gallery_tags`(`GalleryTagsEntity.kt`) 独立成表（gid/tag/tagNamespace）。

写入点只有三处（§0 表），其余全是读路径。App 侧 `WebUiSyncEngine.java:2024-2050` 其实会原样上送
titleJpn/uploader/rating/simpleTags——同步过来的空值是"App 本地就没有"，不是服务器丢字段。

### 1.2 现有"刷新"通道

`GalleryLookupService.getDetailCached`（10min Caffeine）、`bestEffortDetail`、`DownloadService.kt:863-870`
的标题回填，全部只服务当次读/下载；订阅 `refreshRule` 对已见 gid 一律 `continue`，不能直接复用。
`@Scheduled` 清单里没有元数据补抓。**结论：需要新建通道。**

### 1.3 gdata 是唯一可行来源（实测）

`POST https://exhentai.org/api.php`，`{"method":"gdata","gidlist":[[gid,token],...],"namespace":1}`：

- 25 条/请求；25→200，**50 与 51 都返回 `too many gidlist requests`**；25 条耗时 1355ms，5 连发无 429。
- **不带 cookie 也能满分返回**（ex 与 e 均可），但 token 必须有效——伪造 token 只让那一条回
  `Key missing, or incorrect key provided.`，不毒化同批其它条。
- 返回 title/title_jpn/category/uploader/posted/filecount/rating/tags[]/expunged。
  抽样 25 条残缺行：uploader 25/25、tags 25/25、title_jpn 9/25、filecount 与库内 `total` 25/25 一致。
- **title 是罗马字，本地常是日文/中文原文**（25 条里 22 条不一致），所以 title 只补空位、
  只覆盖打码标题，不覆盖原文。

### 1.4 缺口量化（UTF-8 正确解码后）

下载 8161 行：`titleJpn` 空 517 + `titleJpn==title` 195 = **712 条残缺**；`category=0` 仅 1 条
（历史行写过 category，只有新下载行不写）；uploader 空 2；pages 全 0。
历史 15782 行：titleJpn 空 1911、thumb 空 585、category=0 598。
全库 712 条残缺按 25 条/请求 ≈ 29 个请求，一次跑完在 1 分钟内。

> 注意：PowerShell 的 `Invoke-WebRequest.Content` 按 ISO-8859-1 解码中文会全乱码，必须用
> `[Text.Encoding]::UTF8.GetString($r.RawContentStream.ToArray())`；数据库本身是 UTF-8 无损的。

---

## 2. 范围与语义（用户已定，实施时不得变更）

- 只补缺，不动已有值：`title` 仅当空或打码（`^#\d+$`）才替换；`titleJpn` 仅当空或与 title 重复才写；
  其余字段只在空/0/`<=0` 时填。
- tags **随抓随写**：拿到就整体重写 `gallery_tags`（有 namespace 原样保留，用于 simpleLanguage）。
- 巡检节奏：**7 天一次**（10080 分钟），下限 6 小时；默认关闭，开关在设置页。
- 一键全量：设置页「立即巡检」直接提交**全量**任务（不传 `limit`，异步 + 进度条），
  不再先跑 100 条抽样预览。预览端点保留给脚本/排查。2026-12-06 改：回看窗口已把候选
  夹到「最近 N 天改过的行」，再抽 100 条只省几秒却看不出真实规模；全量本就是异步任务，
  进度条顶掉了抽样「先看看量级」的作用。

---

## 3. 架构

```
设置页「元数据巡检」
  ├─ GET  /api/v1/metadata/status     开关/节奏/水位/候选量（含评论两项）
  ├─ GET  /api/v1/metadata/preview    同步 dry-run，最多 1000 条（页面已不用，留作脚本/排查）
  └─ POST /api/v1/metadata/repair     → JobService(METADATA_REPAIR) → 202 jobId
                                          ↓
                                    MetadataRepairScheduler（四门控）
                                          ↓
                                    MetadataRepairService（25 条/批 + 断点 + dry-run）
                                          ↓
                    ┌─────────────────────┴─────────────────────┐
              缺字段但评论不过期                          有行缺评论
                    ↓                                          ↓
     SiteEngine.fetchGalleryMetadata（gdata，25 条/请求）   SiteEngine.getGalleryDetail（?hc=1，1 条/请求）
                    ↓                                          ↓
                applyEntry（只补缺）                  applyDetail（只补缺）+ replace（评论整组）
                    └─────────────────────┬─────────────────────┘
                                          ↓
                    download_info / history_info / gallery_tags / gallery_comment
```

**评论并在这条管线里**（2026-12-06，见 `docs/plan-2026-12-06-comment-capture.md`）：评论是元数据
的一种，同一次详情页就能拿全，因此不再有独立调度器、独立开关、独立端点。唯一保留的差异是
候选窗口——评论按 `comment.refresh_days`（默认 7 天，下限 1 天）单独节流，靠行内另一列
`commentsCheckedAt`，与字段的 `metadataCheckedAt` 互不影响。批内只要有一行评论到期，整批改走
详情页（字段顺带补全）；全都只缺字段时才用便宜的 gdata。

评论戳为什么不能复用字段戳：字段巡检 7 天、重试退避 14 天，评论要 1~7 天；共用一个戳等于让
字段的慢节流把评论拖住。两张戳同构、语义相同（成功打、失败也打，防重试风暴），只是期限不同。

### 3.1 P0 写入路径（不改行为语义，只补全字段）

- `SiteUtils.getCategory(String)` 由桩改为大小写不敏感的映射（`Doujinshi`→2、`Artist CG`→8、
  `Image Set`→32、`Misc`→1…），`getCategory(int)` 反查；`SiteFilter.needTags()` → true。
- `SiteEngine.fillGalleryList` 的 `needApi` 因此对缺 tags 的列表项生效，走回 `fillGalleryListByApi`
  （25 条分批，原先只有 `hasRated` 才会触发）。
- `GalleryApiParser` 单条 `error` 不再让整批抛异常（`if (g.has("error")) continue;` + `optString`）。
- `DownloadService.addDownload` 新行写全 titleJpn/category/posted/uploader/rating；
  `runDownload` 的 `needsMeta` 分支逐字段补空（末尾写 tags）。
- `HistoryService.addHistory` 的 existing 分支补空；`GalleryService.persistHistoryEnrichment`
  让详情增强真正落库（changed 才 `stamp()`+save）。
- `GalleryTagService`（新）统一 `replaceTags(gid, tags)`：先 `deleteByGid` 再按 `namespace:tag` 落行。

### 3.2 P1 回填服务

`MetadataRepairService.repair(scope, dryRun, sinceMillis, limit, onProgress, isCancelled)`：

- 候选走仓库 `findMetadataGapsAfter`（存活 + 到点重试 + 任一字段残缺），键集分页 25 条。
- 命中一律 `findById` 重取（防并发删行），按 §2 语义只补缺；dry-run 用字段快照回滚，
  **不 save、不写标签、不推水位**——否则受管实体会被事务刷库，等于真写。
- 单条 error 分类计数（notFound / keyRejected），跳过继续。
- 完成写 `RepairStats`（含 per-field 计数）作 job result。

**每个处理过的行都打 `metadataCheckedAt` 巡检戳**（真写时，dry-run 不打）。上游本来就没有
`title_jpn`、或 token 已失效的行补不上任何字段，永远满足「缺字段」条件；不打戳它们每轮都会
重新进候选、反复打同一个必然落空的请求——实测 seed 里那 3 条 token 失效/上游无译名的行，
第二轮仍然全被重新取出。重试间隔见 §5 的 `metadata.repair_retry_days`。

`lastModified` 只在真改了字段时才推，另起一列 `metadataCheckedAt` 而不是复用 `lastModified`：
后者是同步水位，空转巡检若推它会平白刷新整库在 pull 里的位置。

### 3.3 P2 巡检

`MetadataRepairScheduler` 照抄 `SubscriptionScheduler` 的门控形状：开关 → 到期 → 熔断沉默跳过
（不推水位）→ 先写水位再执行 → 单线程 executor。`runNow` 走 `JobService.submit`，同 type 单活。

### 3.4 前端

`ServerMetadataSettings.vue`：开关 / 间隔下拉（6h、1d、2d、7d、30d，默认 7d）/ 回看天数 /
评论重抓窗口 / 候选量 / 上一轮结果 / 「立即巡检」（全量，异步）→ 进度 → 轮询 job。
600ms 防抖 PUT + 失败回滚。

---

## 4. 覆盖策略（最易写错的地方）

| 情形 | 处理 |
| --- | --- |
| 本地是日文/中文原文 title，gdata 给罗马字 | 保留本地 |
| 本地 title 是 `#gid`（打码） | 用 gdata 覆盖 |
| titleJpn 空 | 填 gdata 的 title_jpn |
| titleJpn 与 title 相同 | 视为噪声：有值就换、无值就清成 null |
| 已有 titleJpn / uploader / posted / rating / category / pages | 一律不动 |
| 无 token | 跳过计数，不发请求 |
| 熔断中 | 整轮不发请求，回 `blocked` |
| dry-run | 只统计，不落库不写标签 |
| 上游无 title_jpn / token 失效（补不到任何字段） | 打巡检戳，`metadata.repair_retry_days` 天内不再取 |
| 评论到期但详情页取不到（5xx/验证码） | 不清库，照打评论戳，退回本地 DTO |
| 上游返回零评论 | 清掉上游评论行，本地留言（负 id）保留 |
| 同一 gid 同时在下载库与历史库 | 只发一次请求、评论只 `replace` 一次，两行各写各的字段与戳 |

标签命名空间（`language:chinese`）必须保留冒号前缀，`simpleLanguage` 由 `language:` 项提取——
`GalleryInfo.S_LANG_TAGS` 是精确等值匹配，丢了前缀语言就废了。

---

## 5. 配置项（`ServerConfigService` KV）

| 键 | 默认 | 含义 |
| --- | --- | --- |
| `metadata.repair_enabled` | `false` | 巡检开关 |
| `metadata.repair_interval_minutes` | `10080` | 间隔（下限 360） |
| `metadata.repair_lookback_days` | `7` | 只处理最近 N 天改过的行 |
| `metadata.last_scan` | — | 上次自动巡检水位 |
| `metadata.last_result` | — | 上次自动巡检摘要 |
| `metadata.repair_retry_days` | `14` | 补不上的行多久后才重新进候选（无 UI） |
| `comment.refresh_days` | `7` | 评论戳多久后重新进候选（下限 1、上限 365，UI 在元数据页） |

评论那条是**戳的期限**，不是排程间隔：评论没有独立排程器，跟着上面这条巡检一起跑，
只是自己那一列 `commentsCheckedAt` 到期更慢或更快都不影响字段。

开关与节奏走既有 `PUT /api/v1/settings` 的 `metadata` 段，不另开端点。

---

## 6. 验证

- 后端：`MetadataRepairServiceTest`（22 例，MockWebServer 回放 gdata/详情页真实形状）覆盖只补缺、
  打码替换、去重/清空、完整行不动、上游无值/密钥失效打戳退出候选、dry-run 不落库、熔断零请求、
  单条错误隔离、缺 token 跳过、25 条分批、范围隔离、取消、计数；另有评论通道 4 例（评论到期
  改走详情页并断言 `hc=1`、500 不清库但要打戳、戳新鲜时仍走 gdata、同 gid 两行只 replace 一次）。
  `MetadataControllerTest`（10 例）覆盖状态卡（含评论两项）、默认参数、clamp、400 SCOPE_INVALID、
  409 单活、校验。`MetadataGapQueryTest`（8 例，真实 SQLite）验 JPQL 候选条件含评论分支。
- 前端：`ServerMetadataSettings.spec.ts`（9 例，含评论窗口落库与 clamp、一键全量提交、评论到期旁注）
  + `SettingsLayout.spec.ts`（侧栏计数 21），vitest 1401 例全绿。
- `:anotherviewer-web:compileKotlin`、`compileTestKotlin`、`vue-tsc --noEmit` 全绿。

### 6.1 平台范围

**服务器端只以 Linux 为目标，不再在 Windows 上跑服务器端测试**（m03630）。新增代码不含任何平台
判断（无盘符、无 `File.separator`、无 `os.name`），唯一与平台有关的列类型写成 `bigint default 0`，
SQLite / PostgreSQL 都接受。
本机 Windows 上最后一次全量仍有 39 例失败，全部落在既有的 `DownloadDirs` / `StorageProfile` /
目录快照 / `IntegrityController` 并发用例上（例：`expected: <C:\Users\PEGION~1\Temp\junit-...\downloads\1>
but was: <\some\other\nas\share\1>`、`override='banana' ==> expected: <SSD> but was: <HDD>`），
与本次改动无交集——这些用例在 Linux 上路径本身就是 POSIX 形态。本次涉及的所有用例
（`MetadataRepairServiceTest` 22、`MetadataControllerTest` 10、`MetadataGapQueryTest` 8、
`CommentControllerTest` 11、`GalleryServiceTest` 52）**全部通过**。

## 7. 风险

- **gdata 配额**：25 条/请求，巡检一次最多约 29 请求（712 条）。7 天一次远低于订阅预算的 12 次/小时。
- **详情页配额**：评论要逐条打详情页（1 条/请求），比 gdata 贵一个数量级；这是它默认 7 天、
  下限 1 天、且必须与字段共批（同 gid 只发一次）的原因。
- **token 失效**：`keyRejected` 单独计数；靠巡检戳按 `repair_retry_days` 退避，不再每轮必打。
- **title 罗马字**：已由"只补空位"规避；唯一风险是打码行被填成罗马字，可接受（打码本就无原文）。
- **JobType 单活**：与订阅共用调度线程池语义，重复提交 409 而非排队。
- **点开变慢**：`openDownloadDetail` 现在同步打一次详情页（绕开缓存），慢网下要等一个 RTT。
