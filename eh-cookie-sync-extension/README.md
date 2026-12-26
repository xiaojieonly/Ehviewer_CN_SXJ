# EH Cookie Sync（AnotherViewer 伴生扩展）

一个**零构建**的 Chrome MV3 扩展：自动把浏览器里 e-hentai.org / exhentai.org 的登录 Cookie
同步到你自建的 AnotherViewer 服务器（`POST /api/v1/auth/eh-cookies`），让服务器端的 EH 会话
始终保持新鲜。

## 为什么需要扩展？

服务器的 `igneous` 会话 Cookie 是 **HttpOnly** 的，页面 JS 读不到；`ipb_member_id` /
`ipb_pass_hash` 同样如此。只有浏览器扩展的 `chrome.cookies` API 能读到它们。当服务器持有的
`igneous` 过期后，exhentai 源会对服务器**软封锁**（HTTP 200 + 空 body），手动流程是去
DevTools 复制 Cookie 再粘贴进 WebUI；本扩展把这个流程自动化了。

## 安装

1. 打开 Chrome，地址栏输入 `chrome://extensions` 并回车。
2. 打开右上角的「**开发者模式**」开关。
3. 点击左上角「**加载已解压的扩展程序**」。
4. 选择本目录 `eh-cookie-sync-extension/`（即包含 `manifest.json` 的目录）。
5. 安装后工具栏会出现饼干图标；建议点击拼图图标把它固定到工具栏。

> 安装时会提示读取 e-hentai.org / exhentai.org 数据——这是扩展读取登录 Cookie 所必需的，
> 也是唯一会读取 Cookie 的范围。扩展**没有任何遥测**，除你配置的服务器外不会访问任何地址。

## 配置

点击扩展图标打开弹窗：

| 项目 | 说明 |
| --- | --- |
| **服务器地址** | AnotherViewer 的地址，例如 `http://192.168.1.100:8081`。必须是从**运行 Chrome 的这台机器**能访问到的地址（服务器在你的局域网/NAS 上）。可省略 `http://`。 |
| **WebUI 用户名 / 密码** | 仅当服务器开启了登录（`require_auth=true`）时需要。服务器未开启登录时留空即可。密码保存在浏览器本地（见「安全说明」），弹窗中不会回显。 |
| **自动同步** | 开启后按下列规则自动推送；关闭后仍可用「立即同步」手动推送。 |
| **保存配置** | 点击后会弹出**权限确认框**（询问是否允许访问你填写的服务器地址），请选择「允许」；随后扩展会测试连接（并在需要时登录）并显示结果。 |
| **立即同步** | 立刻推送一次当前浏览器里的 EH Cookie（忽略"值未变化/间隔未到"的自动同步限制）。 |

弹窗下方会显示：上次同步时间与导入条数、错误信息（如有）、浏览器中 EH 登录状态
（是否检测到 `ipb_member_id` / `ipb_pass_hash` / `igneous`，以及将要同步的 Cookie 名单）。

## 自动同步是如何工作的

- **触发**：
  - `chrome.cookies.onChanged` 监听到 e-hentai.org / exhentai.org 的 Cookie 变化（例如
    `igneous` 轮换）时立即检查；
  - 每 **15 分钟**一次的定时闹钟作为兜底（浏览器关闭期间错过的检查不会补跑）。
- **防抖**：只有当身份 Cookie（`ipb_member_id` / `ipb_pass_hash`）或 `igneous` 的**值**
  发生变化（用 SHA-256 指纹比较，不存储原值），且距离上次成功推送至少 **10 分钟**时才会真正
  推送。其他 Cookie（广告、主题偏好等）变化不会触发推送。
- **内容**：读取两个 EH 域名下的全部 Cookie（含子域名），过滤掉 `cf_clearance`（绑定
  UA+IP，服务器也会丢弃）后拼成 `name=value; name2=value2` 文本发送。若文本超过服务器
  上限 **16384 字符**，按 `ipb_member_id` → `ipb_pass_hash` → `igneous` → 其余按字母序的
  优先级保留，丢弃低优先级项并在弹窗备注中列出被丢弃的**名字**。
- **认证**：与 WebUI 前端一致——`POST /api/v1/auth/login` 换取 Bearer Token 后调用
  `/api/v1/auth/eh-cookies`；收到 401 时自动用已存凭据重新登录并重试一次。若服务器未开启
  登录（`require_auth=false`，默认值），扩展会通过 `GET /api/v1/auth/status` 探测并直接
  免 Token 推送。
- **限流保护**：服务器登录/导入接口连续失败 5 次会锁定 60 秒（指数退避最长 8 分钟）。
  扩展收到 429 后会暂停自动同步 10 分钟；登录失败（凭据错误）后暂停 30 分钟，避免把
  你自己的 WebUI 登录也锁在外面。手动「立即同步」不受登录退避限制（但受 429 退避限制）。

## 安全说明

- Cookie 的**值**永远不会被写入日志或本地存储（变化检测只用 SHA-256 指纹）；日志与状态里
  只出现 Cookie **名字**、数量和服务器消息。
- 扩展无遥测、无第三方请求；网络行为只有两类：读取 EH 域名的 Cookie、向你配置的服务器
  地址发请求。
- **WebUI 密码会以明文保存在 `chrome.storage.local`**（仅本机、仅本扩展可读）。原因：服务器
  Token 默认 24 小时过期且没有刷新接口，无人值守的自动重登录必须持有凭据。在私有局域网
  环境中该风险可接受；若服务器暴露到公网，请改用 HTTPS 并考虑下面的后续建议。
- 更换服务器地址时，扩展会自动移除旧地址的站点权限。

## 故障排查

| 现象 | 处理 |
| --- | --- |
| 点「保存配置」没反应/提示未获得权限 | Chrome 的权限确认框被拒绝或未弹出。重新点击保存并在提示中选择「允许」。也可在 `chrome://extensions` → 扩展详情 →「网站访问权限」中检查。 |
| 状态栏提示 401 / 「登录失败」 | Token 失效或凭据不对。打开弹窗重新填写用户名/密码并保存。 |
| 状态栏提示 429 / 「服务器正在限流」 | 等待约 10 分钟后再试（服务器锁定窗口最长 8 分钟）。不要连续点「立即同步」。 |
| 「无法连接服务器」 | 确认服务器在运行、地址端口正确，且**从运行 Chrome 的这台机器**可以访问（服务器在局域网/NAS 上时，不要用 `localhost`，用局域网 IP）。 |
| 「未检测到 EH 身份 Cookie」 | 浏览器里还没有登录 e-hentai.org / exhentai.org。先登录再同步。 |
| 服务器仍报 EH 软封锁（200 + 空 body） | 说明服务器持有的 `igneous` 又过期了。在浏览器里打开一次 exhentai.org 画廊页（触发 `igneous` 轮换），等自动同步推送即可。 |
| 无痕窗口里登录的 EH 账号不同步 | 扩展默认不能访问无痕模式 Cookie。如需支持：`chrome://extensions` → 扩展详情 → 打开「允许在无痕模式中运行」。 |
| 弹窗里「将同步的 Cookie」名单很长 | 正常：包含两个 EH 域名下的所有 Cookie（已排除 `cf_clearance`）。服务器会原样导入。 |

## 开发

- 纯 vanilla JS + ESM，无依赖、无构建步骤；`package.json` 仅用于 node 的 ESM 解析与脚本入口
  （Chrome 忽略它）。
- 单元测试：`node test/selftest.mjs`（或 `npm test`）——覆盖 Cookie 文本构建、16384 截断、
  指纹、自动同步决策表、响应解释、地址规范化。
- 图标生成：`node tools/gen-icons.mjs`（或 `npm run icons`），纯 node 写 PNG，无依赖。
- 语法检查：`node --check background.js popup/popup.js lib/core.js`。
- 代码结构：
  - `lib/core.js` — 纯函数（SW / 弹窗 / node 三端共用，可单测）；
  - `background.js` — MV3 Service Worker：Cookie 监听、定时兜底、推送引擎、认证与退避；
  - `popup/` — 弹窗 UI（简体中文）；
  - `test/selftest.mjs`、`tools/gen-icons.mjs` — 开发与验证脚本。

## 后续建议（服务器侧，非本扩展范围）

- 服务器 Token 默认 24 小时过期且无刷新接口，扩展因此需要保存 WebUI 密码。建议服务器增加
  **专用长效 API Token**（可在 WebUI 设置中签发、可单独吊销、可限定权限），届时扩展可改为
  只存 Token、不再存密码。
- `/api/v1/auth/eh-cookies` 的 400（文本中无可导入 Cookie）也计入限流失败桶，客户端 bug 可能
  把自己锁在 60 秒~8 分钟的窗口外；建议将"客户端格式错误"与"认证失败"分桶计数。