# 站点评论抓取与落库

状态：**已实施**（管线闭环：抓取/解析/存储/巡检/手动全量刷新/前端设置面全部落地；后端新增
31 例与改动用例全绿，前端 vitest 1374 例与 `vue-tsc --noEmit` 全绿）。
日期：2026-12-06。分支 `BiLi_PC_Gamer`。

需求来源（用户原话摘意，m02627）：

> 我们不需要现在完整跑通，确保管线可用就行。评论的抓取和存储呢

---

## 0. 结论速览

**评论此前只有一条去路：入 DTO、随响应投给前端、然后丢掉。** 详情页一刷新就没了，本地条目
（下载/收藏/历史）则从头到尾都拿不到评论。三处断点：

| 断点 | 位置 | 后果 |
| --- | --- | --- |
| `CommentService` 是内存留言板 | `CommentService.kt`（81 行，`ConcurrentHashMap`，`MAX_COMMENTS=500`，LRU 驱逐） | 重启即空，与站点评论无关 |
| 站点评论只过一遍 DTO | `GalleryService.toDetailDto` 里 `comments = comments?.comments?.toList().orEmpty()…` | 不落库，响应结束即丢 |
| 下载/收藏 DTO 结构上就不带评论 | `GalleryService.downloadDetailDto`、`favoriteDetailDto` | 本地条目永远「No comments」 |

而 `GET /api/v1/comment/list/{gid}` 只读那个内存表，所以详情页看到的评论**既不是真的、也不持久**。

上游能力其实齐备：`SiteUrl.getGalleryDetailUrl(gid, token, 0, allComment=true)` 追加 `?hc=1`，
`GalleryDetailParser.parseComments` 解析 `#cdiv .c1`，`SiteEngine.getGalleryDetail` 已自动调用。

修复做成**抓取 → 解析 → 落库 → 巡检**的闭环，评论成为和元数据一样可修复、可巡检的本地数据。

---

## 1. 数据模型

两张新表（`docs` 里其余表名风格一致，全小写下划线）：

### 1.1 `gallery_comment`（`GalleryCommentEntity`）

| 列 | 类型 | 说明 |
| --- | --- | --- |
| `id` | bigint PK | 行 id，**这是 `POST /comment/vote` 要的句柄** |
| `gid` | bigint | 画廊 |
| `comment_id` | bigint | 上游评论 id；本地留言为负数 |
| `owner_comment` | boolean | 是否上传者评论 |
| `user` / `comment` / `posted_at` / `score` / `last_edited` | | 正文内容 |
| `fetched_at` | bigint | 本条抓取时刻 |

唯一索引 `uk_gallery_comment_gid_cid` on `(gid, comment_id)`。所有 bigint 非空列都带
`columnDefinition = "bigint default 0"`——SQLite 上 `ddl-auto=update` 加 NOT NULL 列不带默认值会建不出来。

**所有者评论为什么单开一列**：上游所有者评论的 id 也是 `0`，与「解析失败/无 id 的评论」撞键。
`keyOf(owner, id)` 把所有者映成 `"owner"`、其余映成 id 字符串，二者不再相撞；同一画像里的两条
0 号评论仍然只留先到的一条（唯一索引决定的硬约束，不是 bug）。

### 1.2 `gallery_comment_fetch`（`GalleryCommentFetchEntity`）

主键 `gid`，`fetched_at` / `failed_at` 两道水位。零评论的画廊没有评论行，只能靠这张表的成功戳
退出巡检候选——所以它必须独立存在，不能靠 `count(gallery_comment)` 推断。

---

## 2. 抓取

`CommentFetchService.fetchAndStore(gid, token, allComments = true)`：

1. 空 token / 熔断中直接返回 `null`（零请求）；
2. `SiteUrl.getGalleryDetailUrl(gid, token, 0, true)` → `?hc=1`；
3. `SiteEngine.getGalleryDetail` 内部已调 `GalleryDetailParser.parseComments`；
4. `replace(gid, comments)` 落库，成功打 `touchSuccess`，异常打 `touchFailure`。

**详情页取不到（5xx/验证码 → `detail == null`）必须算失败，不能当零评论。** 这是实施中真被测试
抓出来的：最初写成 `?: emptyList()`，一次 500 就会把已存的整组评论删干净。现在抛异常走
`touchFailure`，库里的评论原样留着。

### 2.1 `replace` 的 upsert 语义

按 `(gid, comment_id)` 对齐：上游仍有的就地更新正文/分数/时间（行 id 稳定，前端投票句柄不漂移）、
上游消失的删掉、新增的插入。不整体 delete-all 再 insert，是为了保住行 id。

删除过滤写 `it.id != 0L && it.id !in keep && it.commentId >= 0`——**本地留言（负 id）不来自上游，
整组替换时不能跟着删**。

---

## 3. 三条采集入口

| 入口 | 触发 | 请求成本 | 备注 |
| --- | --- | --- | --- |
| 详情页顺带捕获 | `GalleryService.siteCommentsOf` / gid 直取分支 → `captureFromDetail` | **0**（详情已在手） | 受 `isDue` 节流 |
| 下载完成 | `DownloadService.runDownload` 成功收尾 → `captureByGid` | 1 次详情页 | 独立单线程 `comment-capture`，吞异常，不拖慢下载 |
| 巡检 / 手动全量 | `CommentRefreshScheduler` → `refreshBatch` | 1 次/画廊 | 见 §4 |

`captureFromDetail` 只在 `isDue` 为真时落库，避免每次翻页都写一遍。

---

## 4. 巡检

`CommentRefreshScheduler` 照抄元数据巡检的门控形状：开关 → 到期 → 熔断沉默跳过（不推水位）→
**先写水位再执行**；单线程 executor，批间 `comment.batch-delay-ms`（默认 800ms）串行。

`refreshBatch` 按 DOWNLOADS 优先、其次 HISTORY 取候选，去重后逐条抓；熔断后立刻整批停下并回
`cancelled = true`。`runNow` 走 `JobService.submit`（`COMMENT_REFRESH` 单活，重复提交 409），
用 `retryBefore = Long.MAX_VALUE` —— 手动是全量，不看节流。

---

## 5. 读写接口

- `GET /comment/list/{gid}`：读库直出；库空先回空列表（前端照常渲染「No comments」）并在后台
  补抓一次。列表路径不阻塞在网络上。
- `POST /comment/post`：内存表 + 落库双写（`appendLocal` 取同作者最小负序号递减）；作者取
  principal，缺省 `anonymous`。
- `POST /comment/vote`：先按库行改分，行不存在（老客户端/纯内存）再回落内存表。
- `POST /comment/refresh`（202 + jobId）、`GET /comment/status`（状态卡快照）。

`GalleryService` 侧：download/favorite/history 三种 DTO 全部带 `comments = commentFetchService.list(gid)`，
`enrichHistoryDetail` 的富化分支走 `siteCommentsOf`（先捕获再重读库，库空用本次响应兜底，再空才用
调用方旧值）。`toDetailDto` 改签名收 `gid`，评论读库。

---

## 6. 配置项（`ServerConfigService` KV）

| 键 | 默认 | 含义 |
| --- | --- | --- |
| `comment.refresh_enabled` | `false` | 巡检开关（默认关——比 gdata 贵一个数量级） |
| `comment.refresh_days` | `7` | 间隔，下限 1 天 |
| `comment.last_scan` | — | 上次自动巡检水位 |
| `comment.last_result` | — | 上次自动巡检摘要 |
| `comment.scan-interval-ms` | `60000` | 心跳周期（配置项，非 KV） |
| `comment.batch-delay-ms` | `800` | 批间间隔（配置项，非 KV） |

开关与节奏走既有 `PUT /api/v1/settings` 的 `comment` 段，不另开端点。前端
`ServerCommentSettings.vue`（开关 / 间隔 1/3/7/30 天 / 到期数 / 上一轮 / 立即刷新），600ms 防抖 PUT。

---

## 7. 覆盖策略

| 情形 | 处理 |
| --- | --- |
| 详情页取不到（5xx/验证码） | 记失败，**不清库** |
| 上游返回零评论 | 清掉上游评论（真删了），本地留言保留 |
| 空 uploader 行 | 丢弃（隐藏评论残留） |
| 重复 comment_id | 只留先到的一条 |
| 本地留言 | 负序号，整组替换不删 |
| 无 token / 熔断 | 跳过计数，零请求 |
| 手动刷新 | 忽略间隔水位，仍受开关与熔断约束 |

---

## 8. 验证

- 后端 `CommentFetchServiceTest`（26 例，MockWebServer 回放 `?hc=1` 真实页面形状）：插入/就地更新
  （行 id 稳定）/上游消失删除/重复 id 去重/空上游清空/所有者与 0 号不撞键/空 uploader 丢弃、
  本地留言负序号且存活过整组替换、投票与跨 gid 拒绝、水位进出候选、hc=1 抓取解析、失败留库不动 +
  失败戳、blocked/空 token 零请求、`refreshBatch` 的 skipped/cancel/熔断提前停、`tokenOf` 三级回落。
- `CommentControllerTest`（13 例）：post 转发/落库/内存拒绝不落库/匿名回落/空白与超长 400 信封、
  vote 优先库行与回落、list 有货直出与空库触发后台抓、refresh 202、status 概览。
- `GalleryServiceTest` 补 `history enrichment uses the cached detail with comments` 等断言。
- 前端 `vue-tsc --noEmit` 与 vitest 1374 例全绿（`SettingsLayout.spec.ts` 计数 21→22）。

### 8.1 平台范围

**只以 Linux 为目标。** 新增代码无平台判断，与平台有关的只有 `bigint default 0` 列类型。
本机 Windows 全量 1618 例中 39 例失败，全部落在既有的 `DownloadDirs` / `StorageProfile` /
目录快照 / `IntegrityController` 并发用例（与 2026-12-06 元数据那轮同源、同因），与本次改动无交集。

---

## 9. 风险与已知边界

- **请求成本**：评论要逐条打详情页，比 gdata（25 条/请求）贵一个数量级，因此默认关闭、下限 1 天。
- **拿不到全部历史评论**：`?hc=1` 只展开当页已显示的评论；上游另有分页，本轮不翻。
- **`/list` 首次为空**：先回空再后台补，第二次打开才有内容（有意为之，换列表路径不阻塞）。
- **不发评论到上游**：`POST /post` 只落本地，向站点发帖需要 API key，本轮不做。
- **投票是本地分**：改的是库里的 `score`，上游不认。
- **本地留言与上游评论同表**：靠负 id 区分；若将来要区分来源，需要再加一列 `origin`。
