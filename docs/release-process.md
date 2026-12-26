# 发布流程（Release Process）

本仓库的正式发行由 `.github/workflows/release.yml` 自动化流水线产出；浏览器扩展另有
`.github/workflows/extension-check.yml` 做轻量自检。本文说明版本/标签约定、各 job 产物、
所需凭据（secrets）、与手工（NAS）构建的关系以及回滚方法。

## 1. 版本与标签约定

- 发布 tag 格式：`v<VERSION>`（例如 `v1.2.0`），推送到 `origin` 即触发发布工作流。
- `<VERSION>` 必须与 `gradle.properties` 的 `webVersion`（当前 `1.2.0`）一致：
  服务端 jar 名（`anotherviewer-web-<webVersion>.jar`）、deb/rpm 包版本、zip 包文件名
  全部由 `webVersion` 派生。zip job 内置一致性校验——tag 与 `webVersion` 不一致会直接报错。
- 正确顺序：**先**在提交中 bump `webVersion`（如确有 App 变更，同步维护 app 侧
  `versionName`/`versionCode`）→ 合入 `BiLi_PC_Gamer` → **再**打 tag：
  `git tag v1.2.0 && git push origin v1.2.0`。
- 历史说明：仓库既有的约 180 个 tag 为旧 Android 版本号（如 `2.0.2.3`，无 `v` 前缀，
  对应 app `versionName` 时代），与新的 `v` 前缀发布 tag 并存互不干扰
  （发布工作流只匹配 `v*`）。
- Android 的 `versionName`（当前 `2.0.2.3`）与 `versionCode` 独立于 `webVersion` 维护；
  单纯 bump `webVersion` 不要求改 app 版本号（除非 app 本身有变更）。

## 2. 触发方式

1. **推送 tag（主要方式）**：`git tag v1.2.0 && git push origin v1.2.0`。
2. **手动触发**：Actions → Release → Run workflow，可填 tag（留空则自动取
   `v` + `webVersion`）。手动运行可用于重跑、补传资产；若 tag 尚不存在，
   release job 会在当前提交上创建它。

## 3. Job 与产物对照

| Job | 产物 | 说明 |
| --- | --- | --- |
| android | `anotherviewer-android-appRelease-debug.apk` | debug 变体（AGP 内置 debug keystore 签名）。app 模块未配置 signingConfig，release 构建为 unsigned，故默认产出 debug APK；正式签名见 §4 与 workflow 注释块 |
| server | `server-jar` / `server-deb` / `server-rpm` | 复现 `build.sh` 构建链：web-frontend npm 构建 → bootJar → nebula.ospackage 打包 deb/rpm |
| zip | `anotherviewer-<ver>-linux-x86_64.zip` | 运行 `scripts/package.sh`，复用 server job 的同一 fat jar |
| docker | `ghcr.io/pegionfish/anotherviewer:<tag>` 与 `:latest` | 根 `Dockerfile`，使用内置 `GITHUB_TOKEN` 推送 |
| release | GitHub Release（tag 页面） | 聚合以上全部文件资产；镜像以 ghcr 拉取地址形式说明 |

任务名与构建细节均以仓库实际构建文件为准（`app/build.gradle`、`build.gradle`、
`anotherviewer-web/build.gradle.kts`、`packaging/ospackage.gradle`、`scripts/package.sh`）。

## 4. 凭据（Secrets）

- **必需新建的 secret：无。**
  - GHCR 推送使用工作流内置 `GITHUB_TOKEN`（顶层已声明 `packages: write`）。
  - GitHub Release 创建使用 `contents: write`。
- **可选**（仅签名 Release APK 时需要，默认关闭）：
  `ARTIFACT_KEYSTORE_BASE64`、`ARTIFACT_KEYSTORE_PASSWORD`、`ARTIFACT_KEY_ALIAS`。
  `release.yml` 的 android job 中有完整注释块说明启用步骤；注意仓库
  `app/build.gradle` 目前没有 signingConfig，需要按注释里的模板自行添加，
  并把构建任务换成 `:app:assembleAppReleaseRelease`。未创建 secret 时相关步骤
  因空值自动跳过，不会影响默认 debug 产物。

## 5. CI 对 deb/rpm 的「临时注入」（重要）

`packaging/ospackage.gradle` 在仓库中**默认不激活**（预留骨架，见
[packaging/README.md](../packaging/README.md)）。release 工作流的 server job 在 CI
检出上做以下临时注入——**全部只存在于本次 CI 运行，不回写仓库**：

1. 运行时从 Gradle Plugin Portal 解析 `nebula.ospackage` 插件版本（按 wrapper 的
   Gradle 版本过滤；解析失败会显式报错而非猜测），注入根 `build.gradle` 的
   plugins 块（`apply false`，只进 classpath 不应用）。
2. 根 `build.gradle` 末尾追加激活片段：对 `:anotherviewer-web` 应用
   `packaging/ospackage.gradle`（接入方式与 packaging/README.md 一致）。
3. 两处兼容性修补（仓库侧已根治，CI 保留对应步骤作为失效保险）：
   - `ospackage.gradle` jar 路径已由弃用的 `Project.buildDir` 改为
     `layout.buildDirectory` API（Gradle 8/9 通吃）。
   - systemd 模板路径已由 `project.file(...)`（相对 `:anotherviewer-web` 解析、
     会静默漏掉 unit 文件）改为 `rootProject.file('packaging/systemd/anotherviewer.service.tpl')`。
   若未来这两处被回退，CI 的 sed/复制步骤会凭校验守卫自动重新生效。
4. Gradle 两阶段调用（先 `bootJar`，再 `buildDeb`/`buildRpm`）：nebula 任务不声明
   依赖 bootJar，且 CopySpec 对不存在的文件会静默跳过——顺序反了会得到空 deb/rpm。
   构建前还有 `--dry-run` 预检，激活失败会立刻报错。

deb/rpm 若失败，按以上四点排查。

## 6. 与手工/NAS 构建的关系

- NAS/手工侧用 `build.sh`（core → web-frontend npm 构建 → bootJar）+
  `scripts/deploy-push.sh` 部署到 `~/av-build`。CI server job 复现同一条链
  （`:anotherviewer-core` 由 bootJar 的 project 依赖按需编译，等价于
  `build.sh` 首步；CI 每次全新 npm 构建，无缓存陈旧问题）。
- CI 产物与手工产物同源：同一 fat jar（内嵌 web-frontend 静态资源），zip/deb/rpm 内容一致。
- 手工也可以用 `scripts/package.sh` 出 zip；正式发布的 zip 一律由 CI 产出以保证可复现。
- 前端版本号常量 `__APP_VERSION__`：`build.sh` 与 CI 都未设置 `WEB_VERSION` 环境变量，
  构建期显示值为 `dev`；运行时版本以 jar 内 `version.properties`
  （`anotherviewer.version=<webVersion>`）为准。

## 7. 回滚

1. **GitHub Release + tag**：在 tag 页面删除 Release（或 `gh release delete v<VER> --cleanup-tag`），
   再用 workflow_dispatch 以正确版本重跑。
2. **GHCR 镜像**：在 ghcr.io 包页面删除对应 tag；`:latest` 不会随 tag 删除自动回退——
   回滚后需重跑 docker job（或本地拉取旧版本重新推送 `:latest`）。
3. **数据兼容**：jar/镜像回滚只涉及程序文件；若新版本执行过数据库 schema 升级，
   降级可能不兼容——按 [deployment.md](./deployment.md) 的备份/恢复流程先还原 `.db` 备份。

## 8. 排障速查

- **首次运行慢**：NDK/前端依赖首次下载无缓存（之后 setup-gradle / npm 缓存生效）。
- **`Plugin with id 'nebula.ospackage' not found`**：检查 Plugin Portal 可达性与解析出的
  版本（看“解析 nebula.ospackage 插件版本”步骤日志）；备选方案见 workflow 内注释。
- **zip job 报 tag/webVersion 不一致**：按 §1 顺序先 bump `webVersion` 再重新打 tag。
- **docker job COPY 失败**：确认 `.dockerignore` 临时修补生效（docker job 内有验证步骤）；
  根治见 §5 建议与 workflow 注释。
- **扩展检查失败**：本地 `node eh-cookie-sync-extension/test/selftest.mjs` 复现；
  `node --check` 只报语法问题。
