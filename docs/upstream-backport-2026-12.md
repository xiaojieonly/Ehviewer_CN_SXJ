# 上游 Ehviewer_CN_SXJ 改动评估与 backport 记录（2026-12）

- 上游仓库：<https://github.com/xiaojieonly/Ehviewer_CN_SXJ>
- 上游基线：`upstream/BiLi_PC_Gamer`（2.0.2.11，2026-12-09 发布；评估时 2026-12-10 仍有提交）
- 本仓基线：`master`，`versionName 2.0.2.3` / `versionCode 112`，targetSdk 34
- 最后一次上游同步：`402c4e9c`（2026-08-05，合入 `7f343951`）
- 分叉现实：git merge-base 停在 2020 年（`fd24ad20`），上游有 1094 个提交 / 547 个动 app 源码的提交；454 个文件两边同名存在。整体 merge 不可行，采用**文件级语义移植**。
- 命名差异：本仓 `com.hippo.anotherviewer` / `com.pf.anotherviewer` / `SiteApplication` / `SiteUrl` / `SiteDB`；上游为 `com.hippo.ehviewer` / `EhApplication` / `EhUrl` / `EhDB` / `EhHosts`。移植时统一保留本仓命名，不整体换名。
- 工作树行尾：Java/Kotlin 为 CRLF（`i/lf w/crlf`），所有脚本化替换均按字节级 CRLF 保持。

## 移植原则

1. 只移植语义，不搬文件结构；每项改动保留可独立 revert 的边界。
2. 每项改动单独 commit，message 标注上游 SHA 与动机。
3. 验证顺序：`./gradlew --offline :app:compileAppReleaseKotlin`（编译）→ 相关单测 → `assembleRelease`（产物构建）。
4. 无法在本仓验证的项（如 EGL 真机初始化）在文档中标注风险与回退方式。

## 候选与实施矩阵

| 优先级 | 上游提交 | 上游模块 | 评估结论 | 本仓落地 | 验证 |
| --- | --- | --- | --- | --- | --- |
| P0 | `62510974` `616e61da` | `ContentLayout` 分页窗口 | 纯语义小改动，与本仓无冲突 | 移植 | 编译 + 回归检查 |
| P0 | `1c92ca6f` | `GalleryDetailParser` 缩略图雪碧图 | 新站点输出双坐标，旧解析器会错位/取错偏移 | 移植（7 组正则 + abs 偏移） | 编译 + 解析路径检查 |
| P0 | `1c92ca6f` | `Image.kt` 雪碧图采样与空解码兜底 | 修 OOM/`NullPointerException` 崩溃面 | 移植 | 编译 |
| P0 | `49dec247` | `AppConfig` 空判 | 防 `sContext` 未初始化时 NPE | 移植 | 编译 |
| P0 | `90e5856a` | `SpiderQueen` `NoSuchElementException` | 原图链接缺失时崩溃未捕获 | 移植（并入 catch 联合） | 编译 |
| P1 | `95f54b29` | `GLRootView` EGL 初始化/错误处理 | 与本仓 renderLock 修复冲突，需人工裁剪 | 评估/裁剪移植 | 编译 + 代码走查 |
| P1 | `ad3cf8b2` | `EhHosts` 表站图床 IP | 本仓无 `EhHosts` 类，DNS 路径不同 | 结论见下 | 代码核实 |

## 实施记录

### 1. ContentLayout 分页窗口修复

- 上游：`62510974`、`616e61da`。
- 问题：增量追加页时页边界窗口（`mStartPage`/`mEndPage`/`mNextPage`）只在最后整体推进一次，连续翻页/恢复后页边界与实际数据错位，出现页码错、白页或分页线错位。
- 落地（`app/src/main/java/com/hippo/widget/ContentLayout.java`）：
  - `onTypeNextPage` 每写一条页边界即推进 `mEndPage`，`mPages` 仅在 `pages > -1` 时取 max，否则不足时补到 `mEndPage`；
  - 新增 `pageDividerCovers(int)`、`pageDividerMatchesWindow()`、`alignPageDividerToLoadedData()`、`copyPageDivider()`；
  - 滚动/选页分支改用 `pageDividerCovers(page)`；
  - `saveInstance` 写入 `copyPageDivider()`；`restoreInstance` 增加 `mPageDivider == null` 兜底，并在数据为空时清空页边界并 `firstRefresh()`，否则校齐页边界后再 `notifyDataSetChanged()`。

### 2. 缩略图雪碧图解析

- 上游：`1c92ca6f`。
- 问题：站点把详情页缩略图改成雪碧图后，旧正则只抓一个 `-(\d+)px` 且 `yOffset` 恒 0，缩略图裁切错位。
- 落地（`GalleryDetailParser.java`）：
  - `PATTERN_SMALL_PREVIEW` / `PATTERN_SMALL_PREVIEW_WITH_LABEL` 改为双坐标：`(-?\d+)px\s+(-?\d+)(?:px)?`；
  - `parserNewPreview` 读取 group(6)/(7)，取绝对值作为 `xOffset`/`yOffset`，旧单图分组缺失时保持 0。

### 3. 图片解码兜底

- 上游：`1c92ca6f` 同波次。
- 问题：雪碧图尺寸大，旧逻辑按「文件大小/10MB」粗暴采样，小图被误采样而模糊、`decodeStream` 返回 null 时后续 NPE。
- 落地（`app/src/main/java/com/hippo/lib/image/Image.kt`）：
  - `>10MB` 时先 `inJustDecodeBounds` 取宽高，仅当 `outHeight > screenHeight` 才按文件大小抽样，矮图保持 1:1；
  - `ImageDecoder` 用 `safeScreenWidth/Height` 与 `fileSample` 取 `max(screenSize, fileSample)`；
  - 所有 `decodeStream` / `createFromStream` 空结果抛 `IllegalArgumentException`，final drawable 为空同样抛错。

### 4. AppConfig 空判断

- 上游：`49dec247`。
- 问题：`sContext` 尚未初始化时取目录直接 NPE。
- 落地（`AppConfig.java`）：`getTempDir()` / `getArchiverDir()` / `getFilesDir(String)` 开头加 `sContext == null` 返回 `null`；`APP_DIRNAME` 保持 `AnotherViewer`。

### 5. SpiderQueen 异常兜底

- 上游：`90e5856a`。
- 问题：`fetchImageUrl` 取原图链接时 `it.next()` 可抛 `NoSuchElementException`，旧代码只 catch `IOException`，崩溃。
- 落地（`SpiderQueen.java`）：两处 `catch (IOException e)` 改为 `catch (IOException | NoSuchElementException e)`。

### 6. GLRootView EGL（P1）

- 上游：`95f54b29`。
- 现状：本仓同文件已有 renderLock/原子切换修复，上游版本另起重写 EGL 初始化，直接覆盖会丢本仓修复。
- 结论：**已移植**，拆成两处最小改动：
  1. `GLRootView.ConfigChooser` 区域（约 628–825 行）整段替换为上游版本（`mLastEglError` 在失败点当场记录、`countMatchingConfigs()` 返回 -1、`chooseConfig` 在 `EGL_NOT_INITIALIZED` 时条件重试、删除多余的 `ensureDisplayInitialized` 预检）。该区域与上游 95f54b29 的父提交逐字节一致，补丁 hunk 与上游提交逐字相同（73+/92−），不涉及 `setContentPane`/renderLock。
  2. `GalleryActivity.isEglAvailable()` 简化为只 `eglGetDisplay` 判空，不再在主线程 `eglInitialize`/`eglTerminate`。原实现会在主线程 `eglTerminate` 进程级 `EGL_DEFAULT_DISPLAY`，把 GL 线程正在使用的 display 拆掉，随后 `eglChooseConfig` 返回 `0x3001`（EGL_NOT_INITIALIZED）——这正是 95f54b29 同时改 Activity 的原因。
- 风险：EGL 行为未在真机验证；回退方式为 revert 这两个文件的改动。

### 7. 表站图床 DNS（P1）

- 上游：`ad3cf8b2`。
- 现状：本仓无 `EhHosts` 类，等价物是 `client/SiteHosts.java`（`implements Dns`），地址表结构与上游 EhHosts 相同。
- 落地：`SiteHosts.java:69-78` 的 ehgt.org 内置 IPv4 换为 `185.132.132.79`、`62.112.8.152`、`185.132.132.76`（旧值注释保留，IPv6 未动）。
- 实测（2026-12-12，本机直连，`curl --resolve` 固定 IP）：新 3 个 IP 全部 TCP/TLS 可达（HTTP 403 是 nginx 目录拒绝，TLS 证书对 ehgt.org 有效，`/favicon.ico` 返回 200）；旧 3 个 IP 全部连接超时，且经代理出口同样超时，说明旧 IP 已全局下线。系统 DNS 当前解析结果与新内置 IPv4 完全一致。
- 注意：`SiteHosts.lookup()` 在 `Settings.getBuiltInHosts()`（默认 true）命中内置表时**直接返回，不回退 DoH/系统 DNS**；因此内置 IP 一旦整体失效会表现为多次连接超时而非快速失败。内置 IPv6（`:123::3a85` 等）已过期（系统 AAAA 为 `:2c0::ce3d` 等），本次未改，列为后续改进。
- 结论：保留新 IP；"系统 DNS 兜底"需要另改 `lookup()`，不在本批范围。

## 验证记录

- 环境：Windows，JDK 21（`C:\Users\dev\jdk\jdk-21.0.12.1+1`），离线 Gradle；MSYS bash 下 `./gradlew` 因 CRLF 不可用，统一用 `cmd /c` 调 `gradlew.bat`。
- 移植前基线：`:app:compileAppReleaseReleaseKotlin` 任务名可用（`compileAppReleaseKotlin` 有歧义），编译链路正常。
- 资源阻塞修复：`strings.xml` 等 8 个 locale 的 `settings_about_author_summary` 原为 `PegionFish &lt;<email>&gt;`（`<email>` 未转义，aapt2 报 XML 结构错误，属既有问题）。统一改为 `PegionFish &lt;PegionFish$users.noreply.github.com&gt;`（沿用上游用 `$` 代替 `@` 的反爬写法）。
- 编译（移植后 + 资源修复）：`:app:compileAppReleaseReleaseKotlin` **BUILD SUCCESSFUL（55s）**。
- 单测：新增 `GalleryDetailParserSpriteTest`（Robolectric，3 个用例：上游真实 fixture 20 条雪碧图、第二行纵向位移、WITH_LABEL 正则）**3/3 通过**。
- 既有测试修复：`GalleryListParserTest` 三处断言用了 JUnit5 参数顺序而 import 是 JUnit4，导致 `:app:compileAppReleaseDebugUnitTestJavaWithJavac` 直接编译失败（`f275f65b` 起遗留）；已改为 JUnit4 顺序（message 在前）。
- 产物：`:app:assembleAppReleaseRelease` **BUILD SUCCESSFUL**，产出 `app/build/outputs/apk/appRelease/release/app-appRelease-release-unsigned.apk`（29,491,976 B，未签名；release 构建未配置签名）。注意：默认 `assemble` 会先跑 `lintVital`，离线环境缺少 `com.android.tools.lint:lint-gradle:32.2.1`，需 `-x lintVitalAnalyzeAppReleaseRelease -x lintVitalReportAppReleaseRelease -x lintVitalAppReleaseRelease`。
- 既有单测债务（非本批引入）：`:app:testAppReleaseDebugUnitTest` 全量 469 个用例中 20 个失败，全部集中在本批未触碰的文件——`GalleryListParserTest`（10 个，列表行 simpleTags 为 null）、`SimpleTagsBackfillTest`（3 个，fixture 解析 0 行）、`WebUiConfigTest`/`WebUiSettingsTest`/`WebUiNetworkGateTest`（7 个，偏好隔离/校验行为不符）。这些用例自 `f275f65b` 起就因 JUnit5 断言顺序无法编译，等于从未执行过；本次修正断言顺序后它们才开始跑，失败属既有测试/实现债务，另行处理。
