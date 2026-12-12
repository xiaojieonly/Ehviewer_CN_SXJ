# 双端基础层语义漂移审计（app vs anotherviewer-core）

- 日期：2026-12-12
- 范围：`app/src/main/java` 与 `anotherviewer-core/src/main/java` 下的同名副本；聚焦 `com/hippo/anotherviewer/client/parser`、`client/data`、`client/exception`、`anotherviewer/util`，另附 `com/hippo/util`。`client` 根包（SiteEngine/SiteConfig 等）只记规模，不在本次逐文件判定。
- 基线：`master`，审计起点 `305b7a03`（docs: upstream backport 评估结论）；工作树现有两处未提交改动（`app/.../GalleryListParser.java`、`anotherviewer-core/.../GalleryDetailParser.java`）属已知修复，本次不重复报告。
- 方法：`./scripts/base-parity-report.sh`（忽略行尾 CR）统计规模 → 逐文件 `diff` 并过滤 import/注解/日志/注释噪声 → 用 `git log`（最近 40 个提交及单文件历史）判定哪端更新 → 按「平台适配 / 一端有语义修复缺失」分类。
- 判定规则：可接受的平台差异仅限 logger/slf4j、`TextUtil` vs `TextUtils`、`@Nullable/@NonNull`、Android/Java 标准库替换、Parcelable 样板、Kotlin 重写、Settings/资源 stub；凡影响解析结果、URL 契约、模型字段语义、异常语义的差异一律记为需同步或需记录债务。
- 行尾：app 侧 Java/Kotlin 为 CRLF，core 侧为 LF；下表的行号与差异均已按「忽略 CR」比较。

## 1. 漂移规模

`./scripts/base-parity-report.sh` 输出：core 侧 76 个 `.java` 中 20 个逐字一致、48 个有差异、8 个 app 侧无同名 `.java`（均为 Kotlin/Android 替身或 core 独有类）。

| 包 | core 文件数 | 一致 | 有差异 | app 缺同名 |
| --- | ---: | ---: | ---: | ---: |
| `client/parser` | 23 | 11 | 12 | 0 |
| `client/data`（含 topList/userTag/wifi） | 27 | 0 | 26 | 1（`SiteTopListInfo`） |
| `client/exception` | 9 | 9 | 0 | 0 |
| `anotherviewer/util` | 3 | 0 | 1 | 2（`Pair`、`TextUtil`） |
| `com/hippo/util` | 5 | 0 | 1（`DataUtils`） | 4（Kotlin 替身） |
| `client` 根包（越界观察） | 9 | 0 | 8 | 1（`SiteUtils` → app 为 `.kt`） |

app 侧另有 4 个 core 无同名文件（`ClipboardUtil.java`、`GZIPUtils.java`、`MiuiOptimizationHelper.kt`、`VGate.java`），均为 Android 专用，未计入上表。

越界观察的根包漂移量（行）：`SiteConfig` 863、`SiteEngine` 590、`SiteTagDatabase` 462、`SiteFilter` 421、`SiteClient` 256、`SiteRequestBuilder` 92、`SiteCacheKeyFactory` 42、`SiteUrl` 23；`SiteUtils` 在 core 为 `.java`、app 为 `SiteUtils.kt`（Kotlin object + Android Color/Context）。该组是 app 端 Android 化与 web 端服务化的结构性分叉，不做逐文件同步建议。

## 2. 需同步 / 需记录的语义差异

| 文件 | 漂移类型 | 证据（行号 + 一句话） | 建议动作 |
| --- | --- | --- | --- |
| `client/parser/GalleryApiParser.java` | core 有语义修复、app 缺失 | core:41 `if (g.has("error")) continue;` 跳过单条 `{"gid":…,"error":…}` 坏 entry，core:49-64 全部 `optString/optJSONArray` 容错；app:42-57 仍用 `getString`/`getJSONArray`（app:50），一条坏结果抛 `JSONException` 毒化整批。core 侧由 `175c88e8`（2026-12-06，web 元数据巡检/回填）引入，app 侧最后触碰仅 `bb36ed39`。 | **同步到 app**（补 `has("error")` 跳过 + `optString/optJSONArray`），并补 app 侧「批内单条 error 不丢整批」单测。 |
| `client/data/ListUrlBuilder.java` | 一端新契约/新特性 | core `0673a0cc`（2026-08-03）引入 `f_order`（core:83、192/196、517/525、607-608）并把 `f_sp` 改为「缺的一边整键省略」（core:631-639：`f_spf`/`f_spt` 仅在有值时 `addQuery`）；app:605-607 仍发 `f_spf=""`/`f_spt=""`，且全仓无 `mOrder`/`getOrder`/`f_order`。web `GallerySearchUrlTest` 依赖该契约。 | `f_sp` 单边界属正确性修复，**同步到 app**（低风险，仅 build 分支）；`f_order` 属 web 搜索排序新特性、app 无 UI 消费，本次**保持差异**，如 app 要暴露排序另立任务。 |
| `client/data/TorrentInfo.java` | 模型分叉（字段集不同） | app:21-28 `final url/name/posted` 三字段，供 `TorrentDownloadController` 与 `SiteEngine:873-874` 使用；core:4-11 换成 `gid/token/title/subtitle/downloads/size/hash`，core:14-17 构造器接收 `url` 却丢弃（无 url 字段），core `TorrentParser:57` 仍 `new TorrentInfo(url, name, posted)`。web `TorrentService.kt:17-20` 已显式记录该坑，并用 `.torrent` href 正则**按序号**补配（页面条目顺序一变即错配）。core `SiteEngine.getTorrentList`（core:936）无调用者。 | **保持平台差异**，但记债务：给 core `TorrentInfo` 补 `url` 字段（或让 web 直接消费解析结果），去掉按序配对的脆弱实现；若确认 core 不走该路径，可删除 core 侧死代码并在此文件注明。 |
| `client/data/SiteNewsDetail.java` | 模型分叉（字段/职责不同） | app:11 `webData` + app:56 `getEventPane()`（Jsoup 解析 `#eventpane`）+ app:69 `getHtmlData()`；core:4 仅 `String news`。core/web 全仓无 `.news` 读取者；app 由 `SiteApplication.java:794-796` 消费。 | **保持平台差异**（core 只存原始页面，无 UI 层）；在 core 字段注释标注「无消费者」，若 web 需要公告面板再实现解析。 |
| `client/data/userTag/TagPushParam.java` | core 为编译 stub | core:7 `addTagParam(){ return ""; }`，字段仅 `tagId/tagColor/tagWeight`；app:5-11 七字段 + app:18 起拼 `usertag_action=add&tagname_new=…` 表单。`WatchedTagService.kt:32-35` 已注明 core 为空壳并自建等价表单；core `SiteEngine.addTag`（core:1483-1490）无调用者。 | **保持平台差异**，但在 core 类上注明「stub，仅供编译；禁止直接启用 `SiteEngine.addTag`」；若启用须同步 app 实现。 |
| `anotherviewer/util/TagTranslationUtil.java` | core 为降级 stub | core:4-7 `getTagCN(parts, ehTags)` 恒返回 `parts[1]`（英文原文），签名与 app 不同；app:11/55/81 三个重载基于 `SiteTagDatabase` 翻译 namespace/标签名。core 唯一调用点 `userTag/UserTag.java:27` 传 `ehTags.toString()`（参数实际被忽略）。 | **保持平台差异**（翻译数据是 app 资产）；在 core stub 注释「不得用于 web 展示」，避免 web 误以为已翻译。 |
| `client/data/userTag/UserTagList.java` | 容器/API 差异 | core:6 `ArrayList<UserTag>` 仅字段；app:12-13 `List<UserTag> + stageId`、app:44-49 `get/size`、app:22-42 Parcelable。web 用 `list.userTags.orEmpty()`，不需要 `get/size`。 | **保持平台差异**（低优先）。 |
| `client/data/ArchiverData.java` | 模型扩展未使用 | core:4-5 多 `name/size` 两字段，但两端 `ArchiveParser` 逐字节一致且不写这两个字段（core 侧无消费者）。 | **保持平台差异**；core 这两个字段可删或补齐写入，避免误读。 |
| `client/data/wifi/WiFiDataHand.java` | 异常处理语义差异 | app:42-47 `catch (Throwable)` + `Analytics.recordException` + `messageType=ERROR` + `errorMessage`；core:40-42 `catch (Exception)` 静默并 `data = new JSONObject()`（丢 `errorMessage`）。该类型只被 app 的 WiFi 客户端/服务端 Activity 使用。 | **保持平台差异**（Android 遥测）；若 core 将来复用，需保留 `errorMessage/messageType=ERROR` 语义。 |

## 3. 平台适配（可接受，不动作）

| 文件 | 漂移类型 | 证据（行号 + 一句话） | 建议动作 |
| --- | --- | --- | --- |
| `client/parser/GalleryDetailParser.java` | 注解/注释（雪碧图已双端对齐） | 差异仅 `@Nullable` 与注释，`f4812852` 的雪碧图双坐标逻辑两侧同等；已由 `5b94139e` 补测。 | 保持平台差异；**已知项，勿再报**。 |
| `client/parser/GalleryListParser.java` | 日志/注解/注释（itg-null 已双端对齐） | core 多 `logger`（slf4j）与 `@NonNull` 移除；`itg == null → ParseException` 两侧同等；升级后的 `parse(Document, body, mode)` 重载两侧都有（app:103 / core:104），调用方 `FavoritesParser.java:91` 两侧一致。 | 保持平台差异；**已知项，勿再报**。 |
| `client/parser/TorrentParser.java` | 已对齐（差 5 行注释） | 两侧正则同为 `<td\s+colspan="5">…<a\s+href=…`（app:30 / core:34）；core:30-33 仅多「对齐 app 提交 ff894f77」的说明注释。 | **已同步，无需动作**；保留注释作为对齐锚点。 |
| `client/parser/ProfileParser.java` | 日志 + TextUtil | app:49/80 的 `Log.i(TAG,"No avatar")` 在 core 改为 slf4j `logger.info`，app:42/73 的 `TextUtils.isEmpty` 改 `TextUtil.isEmpty`。 | 保持平台差异。 |
| `client/parser/SiteHomeParser.java` | 日志 | `Log.e(TAG,"数据结构错误")` → `logger.error`。 | 保持平台差异。 |
| `client/parser/GalleryListUrlParser.java` | TextUtil/日志 | `TextUtils.isEmpty`→`TextUtil.isEmpty`（app:96/125）。 | 保持平台差异。 |
| `client/parser/GalleryDetailUrlParser.java` | 注解/import | 仅 `@Nullable` 与 import。 | 保持平台差异。 |
| `client/parser/GalleryPageUrlParser.java` | 注解/import | 仅 `@Nullable` 与 import。 | 保持平台差异。 |
| `client/parser/GalleryPageApiParser.java` | 日志/TextUtil | app:71 `TextUtils.isEmpty`→`TextUtil.isEmpty`，日志同步替换。 | 保持平台差异。 |
| `client/parser/GalleryPageParser.java` | 日志/TextUtil | app:53 `TextUtils.isEmpty`→`TextUtil.isEmpty`，日志同步替换。 | 保持平台差异。 |
| `client/parser/ArchiveParser.java` | 依赖替换 | `android.util.Pair` → `com.hippo.anotherviewer.util.Pair`（app 侧无 `Pair`）。 | 保持平台差异。 |
| `client/data/FavListUrlBuilder.java` | TextUtil/日志/Parcelable | `TextUtils`→`TextUtil`、`Log.e`→`Logger.severe`，其余为 Parcelable 样板。 | 保持平台差异。 |
| `client/data/HomeDetail.java` | 资源/本地化 | app:91 `getImageLimits(Context)` 用 `R.string.ip_base_limits` 本地化；core:34-38 `getImageLimits()` 硬编码 `"IP base limits"`。其余字段/getter 两侧一致。 | 保持平台差异。 |
| `client/data/Tag.java` | 标准库替换 | app:5/16 `android.util.Base64`；core:3/14 `java.util.Base64`。 | 保持平台差异。 |
| `client/data/SiteTopListDetail.java` | Parcelable | app:8/10 `implements Parcelable`（class 与 enum）、含 `get(int)`；core:5/15 普通类与 enum。两侧 `TopListParser` 只用 `ListType` 常量。 | 保持平台差异。 |
| `client/data/PreviewSet.java` | 修饰符 | core 多 `abstract`（`public abstract class PreviewSet`），app 为非抽象基类。 | 保持平台差异（不影响调用方）。 |
| `client/data/GalleryApiInfo.java` | Parcelable | 字段集逐项一致（app:25-37 / core:21-33），差异为 `implements Parcelable` 与读写样板。 | 保持平台差异。 |
| `client/data/GalleryComment.java` | Parcelable | 仅 `implements Parcelable` + `CREATOR/writeToParcel`。 | 保持平台差异。 |
| `client/data/GalleryCommentList.java` | Parcelable | 同上；数组复制逻辑只出现在 Parcelable 读入分支。 | 保持平台差异。 |
| `client/data/GalleryDetail.java` | Parcelable | 差异为 Parcelable 与注释；`getNewGalleryDetail`（app:141 / core:59）两侧代码一致，见 §5 风险。 | 保持平台差异。 |
| `client/data/GalleryInfo.java` | Parcelable/注解 | `implements Parcelable`、`@Nullable` 移除；`simpleTags/tgList/getDownloadInfo` 两侧一致。 | 保持平台差异。 |
| `client/data/GalleryPreview.java` | Parcelable | 仅 Parcelable 样板。 | 保持平台差异。 |
| `client/data/GalleryTagGroup.java` | Parcelable | 仅 Parcelable 样板与 `mTagList` 读写。 | 保持平台差异。 |
| `client/data/LargePreviewSet.java` | Parcelable | 仅 Parcelable 样板（`mImageUrlList/mPageUrlList`）。 | 保持平台差异。 |
| `client/data/NewVersion.java` | Parcelable | 仅 Parcelable 样板。 | 保持平台差异。 |
| `client/data/NormalPreviewSet.java` | Parcelable | 仅 Parcelable 样板（`mImageKeyList/mImageUrlList/mPageUrlList`）。 | 保持平台差异。 |
| `client/data/topList/TopListInfo.java` | Parcelable | 仅 Parcelable 样板。 | 保持平台差异。 |
| `client/data/topList/TopListItem.java` | Parcelable | 仅 Parcelable 样板。 | 保持平台差异。 |
| `client/data/topList/TopListItemArray.java` | Parcelable | 仅 Parcelable 样板。 | 保持平台差异。 |
| `client/data/userTag/UserTag.java` | Parcelable + 数据依赖 | app:10 `implements Parcelable`、app:58 `getName(SiteTagDatabase)`、app:77 `deleteParam()`；core 无 Parcelable，`getName` 走降级 stub（core:27），`deleteParam` 两侧表单体一致（core:37）。 | 保持平台差异（翻译数据依赖 app 资产）。 |
| `com/hippo/util/DataUtils.java` | 标准库/Parcelable 拷贝 | core:4-10 `java.util.Base64`，core:12-14 `copy(T){return obj;}` 恒等；app:9 起 `copy(Parcelable)` 用 `Parcel` 深拷。 | 保持平台差异；见 §5 恒等拷贝风险。 |
| `anotherviewer/util/Pair.java`、`anotherviewer/util/TextUtil.java` | app 无同名（Kotlin/Android 替身） | app 侧用 `androidx.core.util.Pair`/`TextUtils`（`TextUtil` 方法集在 core 为新写工具类）。 | 保持平台差异。 |
| `com/hippo/util/ExceptionUtils/FileUtils/JsoupUtils/MutableBoolean.java` | app 为 Kotlin 重写 | app 侧对应 `ExceptionUtils.kt`（R.string 可读错误）、`FileUtils.kt`（UniFile/Uri）、`JsoupUtils.kt`（object）、`MutableBoolean.kt`（`@JvmField var value`）。 | 保持平台差异。 |
| `client/SiteUtils.java` | app 为 Kotlin 重写 | core 的 `getCategory`（core:44/59）、`handleThumbUrlResolution`（core:71）与 app `SiteUtils.kt:87/103/182` 语义等价；core:69 `getDefaultGalleryDetailUrl` 返回 `""` 为服务端占位。 | 保持平台差异（越界观察，不逐行比对）。 |

## 4. 已对齐 / 不重复报告项

| 文件 | 结论 | 依据 |
| --- | --- | --- |
| `client/parser/GalleryDetailParser.java` | 雪碧图双坐标修复双端同等 | 本仓 `f4812852`（上游 `1c92ca6f`）；core `GalleryDetailParser` 与 app 仅剩注解差异。 |
| `client/parser/GalleryListParser.java` | `itg == null → ParseException` 双端同等 | 本仓最近提交与 core 同步；差异仅日志/注解/注释。 |
| `client/parser/TorrentParser.java` | 空白容错双端同等 | core:30-34 已含 `ff894f77` 的 `\s+` 正则并在注释中说明。 |
| `client/exception/*.java`（9 个） | 忽略 CR 后逐字节一致 | `CancelledException`、`EmptyGalleryException`、`GalleryUnavailableException`、`Image509Exception`、`NoHAtHClientException`、`OffensiveException`、`ParseException`、`PiningException`、`SiteException`。 |

## 5. 风险与债务（不实施）

| 项 | 说明 | 建议 |
| --- | --- | --- |
| `DataUtils.copy` 恒等 + `GalleryDetail.getNewGalleryDetail` | core `DataUtils.copy(T){return obj;}`（core:12-14）使 core `GalleryDetail.getNewGalleryDetail`（core:59）在 `DataUtils.copy(this)` 后直接改 `n.token/n.gid/n.newVersions`，`n == this` 会就地污染原对象；app 侧因 Parcel 深拷而无此问题。当前全仓无活跃调用（app `GalleryUpdateDialog.java:42` 已注释），故未触发。 | 若 core 启用该 API，先给 core 的 `copy` 做真实深拷贝（或改调用点为显式复制）；否则保持无调用并在方法上注明。 |
| web 侧两处 workaround 依赖本次分叉 | `TorrentService.kt:17-20` 按序号配 href；`WatchedTagService.kt:32-35` 自建标签表单。两者都建立在上表「保持平台差异」的 core 空壳之上。 | 视为已知契约：core 侧修改 `TorrentInfo/TagPushParam` 时必须同步检查这两个 service，避免静默错配。 |
| `SiteTopListInfo`（core 独有） | core:6 类声明，全仓无引用。 | 可删除（本次不实施）。 |
| `ListUrlBuilder` 的 `f_order` | core 独有特性，web 搜索排序在用、app 未消费。 | 若产品要在 app 暴露排序，另立任务：同步 `mOrder` + `setQuery` 解析 + build 输出。 |
| 校验缺口 | 目前 `scripts/base-parity-report.sh` 只统计行数，不区分平台噪声；parser 层的语义漂移（如本次 `GalleryApiParser`）不会自动报警。 | 后续可在脚本中对 `client/parser` 增加白名单过滤（logger/TextUtil/@Nullable/注释）后以非零退出报警，纳入 CI。 |

## 6. Top 结论

1. **唯一必须同步的语义修复是 `client/parser/GalleryApiParser.java`**：core 自 `175c88e8` 起用 `has("error")` 跳过坏 entry 并对全部键改 `optString/optJSONArray`；app 仍 `getString`，单条坏结果会毒化整批（25 条），与 web 元数据批量抓取同构。建议同步到 app 并补单测。
2. **parser 层其余差异均为平台适配**：11 个文件只差 slf4j/`TextUtil`/`@Nullable`/注释/import；`TorrentParser` 空白容错已双端对齐（core 仅多 5 行说明注释），雪碧图与 itg-null 两项已知修复也已对齐，无需再报。
3. **`ListUrlBuilder` 存在真实行为分叉**：core `0673a0cc` 引入 `f_order` 与 `f_sp` 单边界，app 仍发空的 `f_spf/f_spt`。建议把 `f_sp` 单边界同步到 app（正确性、低风险），`f_order` 视 app 搜索 UI 需求另立任务。
4. **`client/data` 的 26 处漂移中 19 处是 Parcelable/Android 化，可接受**；真正的模型分叉只有 `TorrentInfo`（url 丢失，web 靠按序配对兜底）、`SiteNewsDetail`（news vs webData+Jsoup）、`TagPushParam`（core 空壳）、`TagTranslationUtil`（core 恒返回英文）四处，均属「core 为服务端精简」的有意差异，保持并标注 stub/债务即可。
5. **`client/exception` 9 文件与 `HomeDetail`/`Tag`/`SiteTopListDetail` 等仅行尾或平台差异**；需警惕的是 core 的两个降级 stub——`DataUtils.copy` 恒等复制与 `TagTranslationUtil` 恒返回原文——当前无调用者/无 UI 消费，但一旦在 core 启用相关 API 即变成语义 bug，报告已记录但不实施改动。

## 7. 复现

```bash
./scripts/base-parity-report.sh
# 单文件逐字比对（忽略行尾）：
diff <(sed 's/\r$//' app/src/main/java/<path>) \
     <(sed 's/\r$//' anotherviewer-core/src/main/java/<path>)
# 判定更新侧：
git log --oneline -40
git log --oneline -5 -- <path>
```
