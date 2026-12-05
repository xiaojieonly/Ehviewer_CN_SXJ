# 站点评论抓取与落库

状态：**已实施并已并入元数据巡检**（第二版，2026-12-06）。评论不再有独立的排程器、独立的
设置页和独立的端点，它就是元数据的一种；候选窗口与重抓节流留在行内的 `commentsCheckedAt`。
日期：2026-12-06。分支 `BiLi_PC_Gamer`。

需求来源（用户原话摘意）：

> m02627：我们不需要现在完整跑通，确保管线可用就行。评论的抓取和存储呢

> m03630：理论上评论应当被视为元数据的一部分，不应该单独出一个逻辑。同时，如果用户在下载
> 页面里点开具体的条目，则应该自动触发同步，从 EH 服务器下载最新的数据并更新

---

## 0. 结论速览

**评论此前只有一条去路：入 DTO、随响应投给前端、然后丢掉。** 详情页一刷新就没了，本地条目
（下载/收藏/历史）则从头到尾都拿不到评论。三处断点：

| 断点 | 位置 | 后果 |
| --- | --- | --- |
| `CommentService` 是内存留言板 | `CommentService.kt`（`ConcurrentHashMap`，`MAX_COMMENTS=500`，LRU 驱逐） | 重启即空，与站点评论无关 |
| 站点评论只过一遍 DTO | `GalleryService.toDetailDto` 里 `comments = comments?.comments?.toList().orEmpty()…` | 不落库，响应结束即丢 |
| 下载/收藏 DTO 结构上就不带评论 | `GalleryService.downloadDetailDto`、`favoriteDetailDto` | 本地条目永远「No comments」 |

上游能力其实齐备：`SiteUrl.getGalleryDetailUrl(gid, token, 0, allComment=true)` 追加 `?hc=1`，
`GalleryDetailParser.parseComments` 解析 `#cdiv .c1`，`SiteEngine.getGalleryDetail` 已自动调用。

第一版把评论做成了与元数据平行的第二套管线（独立表 `gallery_comment_fetch`、独立调度器
`CommentRefreshScheduler`、独立开关、独立端点、独立设置页）。第二版按上面第二句需求把它
**收进元数据管线**，只保留「重抓节奏更快」这一个差异，具体见 §4 与 §6。

---

## 1. 数据模型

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

### 1.2 水位列 `gallery_info_base.comments_checked_at`

第一版为「零评论也要能退出候选」专门建了 `gallery_comment_fetch` 表（gid 主键 + 成功/失败双戳）。
第二版删掉它：`GalleryInfoBase` 上已有的 `metadata_checked_at` 就是同一形状的东西，评论再挂一张
平行表等于把「哪些行查过」拆成两处维护。

于是加 `comments_checked_at`（`bigint default 0`，与 `metadata_checked_at` 完全同构）。
**两个戳分开的理由只有一个：评论和字段的刷新节奏不同**（见 §6），共用一戳会让 7 天节的字段
巡检被 1 天节的评论拖着跑。除节奏外的所有语义都与字段戳一致——成功打、失败也打（防重试风暴）。

---

## 2. 抓取

`replace(gid, comments)` 由 `MetadataRepairService.fetchDetailPage` 调用：

1. 熔断中直接跳过（零请求）；空 token 的行在候选阶段就按 `missingToken` 剔除；
2. `SiteUrl.getGalleryDetailUrl(gid, token, 0, true)` → `?hc=1`；
3. `SiteEngine.getGalleryDetail` 内部已调 `GalleryDetailParser.parseComments`；
4. 字段与评论**同一趟**应用（`applyDetail` + `replace`），随后打两个戳。

**详情页取不到（5xx/验证码 → `detail == null`）必须算失败，不能当零评论。** 这是实施中真被测试
抓出来的：最初写成 `?: emptyList()`，一次 500 就会把已存的整组评论删干净。现在 `detail == null`
时**不清库**，只打戳后退回本地 DTO。

### 2.1 `replace` 的 upsert 语义

按 `(gid, comment_id)` 对齐：上游仍有的就地更新正文/分数/时间（行 id 稳定，前端投票句柄不漂移）、
上游消失的删掉、新增的插入。不整体 delete-all 再 insert，是为了保住行 id。

删除过滤写 `it.id != 0L && it.id !in keep && it.commentId >= 0`——**本地留言（负 id）不来自上游，
整组替换时不能跟着删**。

---

## 3. 三条采集入口

| 入口 | 触发 | 请求成本 | 备注 |
| --- | --- | --- | --- |
| 用户点开下载条目 | `GalleryService.openDownloadDetail` → `GalleryLookupService.fetchDetailFresh` → `syncDownloadFromDetail` | 1 次详情页 | **绕开 10 分钟缓存**，见 §3.1 |
| 详情页顺带捕获 | `GalleryService.siteCommentsOf`（历史富化 / 站点详情） | **0**（详情已在手） | 只 `replace`，不额外请求 |
| 下载完成 | `DownloadService.scheduleCommentCapture` | 1 次详情页 | 独立单线程 `comment-capture`，吞异常，不拖慢下载 |
| 巡检 / 手动全量 | `MetadataRepairScheduler` → `MetadataRepairService` | 1 次/画廊 | 见 §4 |

### 3.1 点开即同步

用户的明确要求是「点开具体条目就该拿到最新数据」。此前 `getGalleryDetail` 走
`GalleryLookupService.getDetailCached`，10 分钟内命中缓存就原样返回旧值——点开等于没点。

`openDownloadDetail` 因此改走新的 `fetchDetailFresh(gid, token, allComments = true)`：不读缓存、
强制打详情页（带 `hc=1` 一次拿全量评论），成功后再 `detailCache.put` 回填供翻页/预览复用。
熔断或 token 为空时**不打网络**，直接返回本地 DTO（用户仍能看到条目）。

`syncDownloadFromDetail` 的写回是「只补空位」：本地已有的非空字段不被覆盖，空位才填；
评论是整组替换（上游就是全量）；`changed` 时才 `bump lastModified`，避免每次点开都把整库的
同步水位推一遍。

---

## 4. 巡检

**没有独立调度器。** `MetadataRepairScheduler` 一条通道同时负责字段与评论，候选查询在一句
JPQL 里用 `or` 合成：

```sql
( (缺字段) and (metadataCheckedAt 到期 / 窗口命中) )
or ( commentsCheckedAt = 0 or commentsCheckedAt < :commentsRetryBefore )
```

批内按「这一批有没有行还缺评论」二选一：有就走详情页（一趟既补字段又补评论），全都只缺字段时
才用便宜的 gdata 批量（25 条/请求）。一个 gid 的多行（下载库 + 历史库各一行）只发一次请求、
只 `replace` 一次评论，但每行各写自己的字段与戳。

`commentsRetryBefore = now - commentRefreshDays * 86_400_000`，`commentRefreshDays` 取
`comment.refresh_days`（默认 7，下限 1，上限 365）。字段侧另有自己的 `retryBefore`（14 天）与
窗口，两者互不节流——**这是两个戳必须分开的全部原因**。

---

## 5. 读写接口

- `GET /comment/list/{gid}`：读库直出。列表路径不阻塞在网络上，也不再自己触发后台补抓——
  补抓统一交给巡检。
- `POST /comment/post`：只落库（`appendLocal` 取同作者最小负序号递减）；作者取 principal，缺省
  `anonymous`。
- `POST /comment/vote`：按库行改分；行不存在时回落内存表（兼容老客户端）。

评论不再有 `POST /comment/refresh` 与 `GET /comment/status`：前者由 `POST /metadata/repair`
取代，后者并入 `GET /metadata/status` 的 `commentRefreshDays` / `commentCandidates` 两个字段。

`GalleryService` 侧：download/favorite/history 三种 DTO 全部带 `comments = galleryCommentService.list(gid)`，
`enrichHistoryDetail` 的富化分支走 `siteCommentsOf`（先落库再重读，库空用本次响应兜底，再空才用
调用方旧值）。`toDetailDto` 收 `gid`，评论读库。

---

## 6. 配置项（`ServerConfigService` KV）

| 键 | 默认 | 含义 |
| --- | --- | --- |
| `comment.refresh_days` | `7` | 评论重抓间隔，下限 1 天、上限 365 |

第一版的 `comment.refresh_enabled` / `comment.last_scan` / `comment.last_result` 三个键**删除**：
开关、巡检水位、上一轮摘要都由元数据那一组（`metadata.enabled` / `metadata.last_scan` /
`metadata.last_result`）承担，评论跟着总开关走。

节奏走既有 `PUT /api/v1/settings` 的 `metadata` 段（`metadata.commentRefreshDays`），不另开端点。
前端没有独立评论页了：`ServerMetadataSettings.vue` 里多一行「评论重抓窗口」（数字框，1–365 天，
失焦即 clamp 落库），外加一行「待重抓评论」只读状态。

---

## 7. 覆盖策略

| 情形 | 处理 |
| --- | --- |
| 详情页取不到（5xx/验证码） | 记失败，**不清库**，照打评论戳 |
| 上游返回零评论 | 清掉上游评论（真删了），本地留言保留 |
| 空 uploader 行 | 丢弃（隐藏评论残留） |
| 重复 comment_id | 只留先到的一条 |
| 本地留言 | 负序号，整组替换不删 |
| 无 token / 熔断 | 跳过计数，零请求 |
| 手动刷新 | 忽略间隔水位，仍受熔断约束 |

---

## 8. 验证

- `GalleryServiceTest` 补 6 例（点开必走 `fetchDetailFresh` 且从不读缓存、字段与评论回写、
  只补空位、上游 null 回落本地 DTO 且不写库、熔断与空 token 零请求）。
- `MetadataRepairServiceTest` 的评论通道 4 例（评论到期改走详情页并断言 `hc=1`、500 不清库但
  要打戳、戳新鲜时仍走 gdata、同 gid 两行只 `replace` 一次）。
- `MetadataGapQueryTest` 两例（字段齐但评论戳过期仍入选、无 token 行不计入评论缺口），
  走真实 SQLite 验 JPQL 条件本身。
- `CommentControllerTest` 重写为 11 例，`refresh`/`status` 两例删除。
- 前端 `vue-tsc --noEmit` 与 vitest 1376 例全绿（`SettingsLayout.spec.ts` 侧栏计数 22→21，
  `ServerMetadataSettings.spec.ts` 补评论窗口落库与 clamp 两例）。
- 后端全量：本次涉及的所有用例通过（`GalleryServiceTest` 52、`MetadataRepairServiceTest` 22、
  `CommentControllerTest` 11、`MetadataControllerTest` 10、`MetadataGapQueryTest` 8）。
  全量里剩下的失败项见 §8.1。

### 8.1 平台范围

**服务器端只以 Linux 为目标，不再在 Windows 上跑服务器端测试**（m03630）。新增代码无平台判断，
与平台有关的只有 `bigint default 0` 列类型。本机 Windows 上最后一次全量仍有 39 例失败，全部落在
既有的 `DownloadDirs` / `StorageProfile` / 目录快照 / `IntegrityController` 并发用例，与本次改动
无交集。

---

## 9. 风险与已知边界

- **请求成本**：评论要逐条打详情页，比 gdata（25 条/请求）贵一个数量级——这是它默认 7 天、
  下限 1 天的原因，也是它必须跟字段巡检共批（同 gid 只发一次）的原因。
- **点开会变慢**：`fetchDetailFresh` 是同步打上游，慢网下详情页要等一个 RTT；换来的是数据新鲜。
- **拿不到全部历史评论**：`?hc=1` 只展开当页已显示的评论；上游另有分页，本轮不翻。
- **不发评论到上游**：`POST /post` 只落本地，向站点发帖需要 API key，本轮不做。
- **投票是本地分**：改的是库里的 `score`，上游不认。
- **本地留言与上游评论同表**：靠负 id 区分；若将来要区分来源，需要再加一列 `origin`。
