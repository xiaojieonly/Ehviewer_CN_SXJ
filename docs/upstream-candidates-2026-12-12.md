# 上游基础层新修复扫描（2026-12-12）

- 上游：<https://github.com/xiaojieonly/Ehviewer_CN_SXJ>，默认分支 `BiLi_PC_Gamer`
- 扫描窗口：`2026-12-10T00:00:00Z` 之后 → 扫描时刻 `2026-12-12T13:28Z`（本地 21:28 +08:00）
- 采集方式：GitHub REST API 直连（HTTP 200，未用代理）+ `git ls-remote` 校验分支头
- **结论：窗口内上游只有 1 个提交，且是 2.0.2.11「下载超时 / DNS 查找」重构的整段回滚；基础层可导入修复 0 个，本仓无需任何改动。**

## 1. 采集与核查

| 核查项 | 结果 |
| --- | --- |
| 提交列表 API | `GET /repos/xiaojieonly/Ehviewer_CN_SXJ/commits?sha=BiLi_PC_Gamer&since=2026-12-10T00:00:00Z&per_page=100` → HTTP 200，返回 **1 条** |
| 分支头 | `git ls-remote` → `c43c866bc179c81f6af9629640b15e603664dc8a`，与 API 一致 |
| 其他分支抽查 | `master`、`BiLi_PC_Gamer_Test_pr`、`BiLi_PC_Gamer_libwebp`、`BiLi_PC_Gamer_newDownloader`、`BiLi_PC_Gamer_old`：`since=2026-12-10` 均 **0 条** |
| 新 tag / release | 无；最新 tag 仍是 `2.0.2.11`（指向被回滚的提交，见下） |
| 未覆盖 | 其余约 24 个历史版本维护分支（1.9.x、`Ehviewer_1.x` 等）未逐个核查，判定与 backport 基线无关 |

## 2. 窗口内提交清单（1 条）

| SHA | 日期（UTC） | 标题 | 规模 | 层归属 |
| --- | --- | --- | --- | --- |
| `c43c866b` | 2026-12-10 07:42:52 | 回滚提交：14528362 | 16 文件，+120 / −435（555 行） | 基础层 + Android 清单 + 文案 + 测试 |

- 父提交 `dfab53c4`（2026-12-09 15:38:33Z，`更新文本`）。
- 被回滚的 `14528362f260`（2026-12-09 08:14:05Z，`重构：优化下载超时处理与 DNS 查找逻辑`）正是 **tag `2.0.2.11`** 指向的提交；该 release 发布于 2026-12-09 15:32:19Z。回滚发生在其后约 16 小时。
- 性质：**不是新修复，而是撤回 2.0.2.11 的超时 / DNS 尝试**。2.0.2.11 release note 里对应的是「下载超时默认改为 10 秒；DNS 查询增加超时，避免请求卡死」。

## 3. 改动文件分类（16 个）

| 分组 | 文件 | 增 / 删 | 层 | 说明 |
| --- | --- | --- | --- | --- |
| 基础层-网络 | `app/src/main/java/com/hippo/ehviewer/client/EhHosts.java` | +7 / −86 | 基础层 | 删除 DNS 有界线程池与查询超时 |
| 基础层-配置 | `app/src/main/java/com/hippo/ehviewer/Settings.java` | +0 / −8 | 基础层 | 删除 `getEffectiveDownloadTimeout()` |
| 基础层-下载 | `app/src/main/java/com/hippo/ehviewer/spider/SpiderQueen.java` | +101 / −269 | 基础层 | 删除 idle 超时监听/重试判定，恢复 `readTimeout` 客户端与 Timer/`TimeCount` |
| Android 清单 | `app/src/main/AndroidManifest.xml` | +1 / −1 | Android-only | 注释停用 `REQUEST_INSTALL_PACKAGES` 权限（与 14528362 无关的附带改动） |
| UI 文案 | `app/src/main/res/values*/strings.xml`（11 个 locale：values、de、en、es、fr、ja、ko、th、zh-rCN、zh-rHK、zh-rTW） | 各 +1 / −1 | UI-only | `download_timeout_unlimited` 由「默认（10 秒）」改回「无上限」 |
| 测试 | `app/src/test/java/com/hippo/ehviewer/spider/SpiderQueenImageRetryTest.java` | +0 / −60 | 测试 | 整文件删除 |

## 4. 语义拆解：14528362 加了什么、回滚拿走了什么

| 模块 | `14528362` 的做法（被回滚内容） | 回滚后（`c43c866b`） | 性质 |
| --- | --- | --- | --- |
| `Settings.java` | 新增 `getEffectiveDownloadTimeout()`：`getDownloadTimeout() <= 0` 时返回 `DEFAULT_DOWNLOAD_TIMEOUT`（10 秒），避免 OkHttp 把 0 当不限时 | 删除该方法；调用方回到 `getDownloadTimeout()` | 语义 |
| `EhHosts.java` | 静态 `DNS_LOOKUP_EXECUTOR`（core 1 / max 4、`SynchronousQueue`、`AbortPolicy`、daemon 线程 `EhHosts-dns`、`allowCoreThreadTimeOut`）+ `lookupWithTimeout()`：DoH 与系统 DNS 都提交到池里 `future.get(timeout)`；超时抛 `UnknownHostException("DNS lookup timed out")`，池满抛 `"DNS lookup pool is full"` | 整段删除；恢复 `dnsOverHttps.lookup(hostname)` 与 `InetAddress.getAllByName(hostname)` 直调 | 语义 |
| `SpiderQueen.java` | 新增 `IdleTimeoutClient` / `IdleTimeoutInterceptor` / `IdleWatch` / `IdleTimeoutResponseBody` / `isIdleTimeoutFailure()`；`advanceImageByteRetry(fetch, idleTimeout)` 按 idle 超时决定重试原地址或换源；同时移除 Timer(3s) 零速检测与 `TimeCount` | 删除 idle 机制；恢复 `newImageDownloadClient()`（`readTimeout` + HTTP/1.1 `SO_TIMEOUT` 网络拦截器）、`advanceImageByteRetry(fetch)`、Timer / `TimeCount` | 语义 |
| `SpiderQueenImageRetryTest` | 60 行单测，覆盖「先重试原地址、超时再换源」 | 删除 | 测试 |

补充核实：把 `62510974`（14528362 的父提交，即本仓已导入过的 `ContentLayout` 修复提交）与 `c43c866b` 的 3 个 Java 文件逐字节对比，**diff 为空**——回滚就是完整还原 14528362 之前的实现，未夹带其他语义改动（Manifest 那 1 行是额外附带）。

## 5. 本仓核对（为什么无需导入）

| 检查 | 位置 / 命令 | 结果 |
| --- | --- | --- |
| 被回滚符号是否存在 | `grep -rn 'IdleTimeout\|ImageByteNext\|nextAfterImageByteFailure\|getEffectiveDownloadTimeout\|isIdleTimeoutFailure\|DNS_LOOKUP_EXECUTOR' app/src anotherviewer-core/src` | **0 命中**（两处源码根都查过） |
| DNS 查找实现 | `app/src/main/java/com/hippo/anotherviewer/client/SiteHosts.java:144-175` | 无线程池、无查询超时；内置表命中直接返回，DoH → 系统 DNS 兜底，结构等于回滚后的上游 `EhHosts` |
| 下载超时取值 | `app/src/main/java/com/hippo/anotherviewer/Settings.java:1566-1569`（`DEFAULT_DOWNLOAD_TIMEOUT = 0`） | `Math.max(size, 0)`，与回滚后上游 `timeout < 0 ? DEFAULT : timeout` 在默认值 0 下等价 |
| 图片下载客户端 | `app/src/main/java/com/hippo/anotherviewer/spider/SpiderQueen.java:1405` | `.callTimeout(downloadTimeout, TimeUnit.SECONDS)`，与上游 `5e923ed7` 的父提交 `fcbd07d5` 同写法（差异见 §7.1） |
| 全局读超时 | `app/src/main/java/com/hippo/anotherviewer/SiteApplication.java:414` | `readTimeout(10, SECONDS)`（`mHttpClient` 默认 10 秒） |
| 清单权限 | `app/src/main/AndroidManifest.xml:21` | `REQUEST_INSTALL_PACKAGES` 仍在；Java 侧无自动安装用法（grep 0），与基础层无关 |
| 文案 | `app/src/main/res/values/strings.xml:1109-1110`、`values-zh-rCN/strings.xml:963-964` | 「Unlimited / 无上限」「下载一张图片的最大可用时长」，与回滚后上游文案一致 |

## 6. 为什么不建议导入

1. **回滚没有「修复」可移植**：净效果是删除代码，而本仓从未包含这些符号（§5 全部 0 命中）。导入等于无事可做。
2. **上游自己撤回**：2.0.2.11 发布约 16 小时后整体回滚。提交说明只有标题，仓库内未找到解释该回滚的 issue/PR，因此**不能**断言根因（可能是 DNS 池拒绝/超时误杀、下载中断、或体验回退）；但「不要照搬 14528362」这一点是明确的。
3. **回滚后上游与本仓基线接近**：3 个 Java 文件等于 `62510974`（本仓已导入的基线），本仓对应实现语义等价，不存在「落后于上游」而需要补的缺口。

## 7. 窗口外观察（不计入本轮候选）

1. **下载超时语义差异**：上游 `5e923ed7`（2026-11-30，`更新下载超时设置并改进相关界面处理`）引入 `newImageDownloadClient()`——超时 > 0 时用 `readTimeout`（「连续 N 秒没有新字节」）+ HTTP/1.1 `SO_TIMEOUT` 拦截器；0 时沿用 `mHttpClient` 默认。本仓 `SpiderQueen.java:1405` 仍是 `callTimeout`（总时长语义，`mHttpClient` 默认 `readTimeout` 10 秒），与上游 `fcbd07d5`（11-30 之前）一致。若要跟进，需同时改设置语义与文案（本仓文案是「最大可用时长」），属独立任务，收益未证。
2. **DNS 超时**：14528362 的「有界池 + 超时」对应本仓已知风险（内置 hosts 命中后不回退 DoH/系统 DNS，见 `docs/HANDOFF-2026-12-12.md` §4 第 3 条），但上游已撤回该实现；若要处理，建议在本仓 `SiteHosts.lookup()` 上单独设计，而不是回搬这段代码。
3. 14528362 的 `SpiderQueenImageRetryTest` 随回滚删除，上游当前无对应测试可参考。

## 8. 建议导入清单（按优先级）

| 优先级 | 项 | 建议 | 依据 |
| --- | --- | --- | --- |
| P0 | 窗口内基础层修复 | **无** | 唯一提交是回滚（§2） |
| P1 | `c43c866b` 回滚 | 不导入、无需动作 | 本仓无被回滚代码（§5） |
| P2 | `14528362`（2.0.2.11 超时/DNS 重构） | 不导入 | 上游 16 小时后自行撤回 |
| P3 | 窗口外 `5e923ed7` 读超时机制 | 观察，必要时单独立项 | 语义差异真实，但涉及设置语义与文案 |
| P4 | 后续 `2.0.2.12` | 重新扫描 | 若重新落地 DNS / 下载超时再评估 |

## 9. 复现命令

```bash
curl -sS -H 'User-Agent: upstream-scan' \
  'https://api.github.com/repos/xiaojieonly/Ehviewer_CN_SXJ/commits?sha=BiLi_PC_Gamer&since=2026-12-10T00:00:00Z&per_page=100'
curl -sS -H 'User-Agent: upstream-scan' \
  'https://api.github.com/repos/xiaojieonly/Ehviewer_CN_SXJ/commits/c43c866bc179c81f6af9629640b15e603664dc8a'
git ls-remote https://github.com/xiaojieonly/Ehviewer_CN_SXJ.git refs/heads/BiLi_PC_Gamer
```

## 10. 证据强度与限制

- API 未认证（60 次/小时额度）；分支只抽查了默认分支 + `master` + 4 个 `BiLi_PC_Gamer_*` 分支，其余历史分支未查，判定与 backport 基线无关。
- 时间均为 UTC（API 原值），本地时区 +08:00。
- 回滚原因无公开说明；「问题在哪」属推断，不影响「窗口内无可导入基础层修复」的结论。
- 本文件只做调研：未修改源码、未 commit。
