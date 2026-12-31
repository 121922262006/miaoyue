# 评估 · B-04 后台 WebView / 网页登录混合架构 + 站点会话模型（v0.14.25 / R61）

- 日期：2026-12-31
- 清单来源：`喵阅优化清单-三参考仓-2026-12-27.md` B-04（218-225 行）
- 结论：**先做评估 + 站点会话纯模型落地；单站点 WebView 试点暂不并入本轮**（建议下一阶段单独评估立项，试点工作量 L）。

## 1. 现状基线（带行号）

| 能力 | 现状 | 位置 |
| --- | --- | --- |
| 规则书源引擎 | Kotlin 纯引擎：`SourceRuntime`（搜索 / 发现 / 详情目录 / 取图 / JS 取图钩子）+ `RhinoJs`；`SourceRequest` 支持 GET/POST/头；无登录态字段、无 cookie 持久化 | `source/SourceRuntime.kt`、`source/SourceRequest.kt`、`RhinoJs.kt` |
| 规则书源镜像 / 代理 / 重试 | R60 已支持单站多域名 failover；R46 代理；R46(B-02) 有界退避重试 | `source/MirrorFailover.kt`、`source/ProxyConfig.kt`、`source/RetryPolicy.kt` |
| Mihon 扩展宿主 | 独立宿主 + `Injekt` 注入 `OkHttpClient` 的 `CookieJar`；扩展以 `ChildFirstPathClassLoader` 隔离加载；cookie 只在宿主 OkHttp 内，不共享给规则源 | `mihon/MihonHost.kt:32` |
| WebView 使用 | 唯一用途：RSS 文章正文渲染（`ArticleActivity.kt:37-69`，`loadDataWithBaseURL` + 阅读模式 CSS + `shouldOverrideUrlLoading` 拦外链） | `ArticleActivity.kt:10-69` |
| 加密底座 | `SecretStore`：Android Keystore AES-GCM，`enc:v1:` 信封，设备绑定；已存 WebDAV 密码 / 彩云 token / 云端 LLM key；`SecretEnvelope` 纯逻辑可单测 | `SecretStore.kt:29-221` |
| 备份 | `Backup` 整库导出 SharedPreferences（凭据类需排除）；源 JSON 快照 `sources.json` | `Backup.kt`、`SourceStore.kt` |

## 2. 覆盖矩阵：哪些站点类型已有解，哪些必须 WebView

| 站点类型 | 规则引擎 | Mihon 扩展宿主 | 结论 |
| --- | --- | --- | --- |
| 静态 HTML / 列表页 + 分页 | ✅ `RuleAnalyzer` / `RuleEvaluator` + 目录翻页 | ✅ | 不需要 WebView |
| JSON API 型源（含 POST / 签名头） | ✅ `@PostJson` / `@Header` / 算术页码（`SourceRuntimeTest` 覆盖） | ✅ | 不需要 WebView |
| 需 JS 计算图片列表 | ✅ `JsHook`（Rhino）回退，配合 `@js:` 规则 | ✅ | 不需要 WebView |
| 防盗链（Referer / UA / Cookie 头） | ✅ `ImageHeaders.merge` + 源自定义 `headers` | ✅ | 不需要 WebView |
| 主域不可达 / 多域名 | ✅ R60 `MirrorFailover` | 部分 | 不需要 WebView |
| 需登录（表单 / cookie 会话）才能看目录或图片 | ⚠ 目前仅能由用户手填 Cookie 头（明文进 `headers`，有泄露风险） | ✅ 宿主 `CookieJar` 自行管理 | 规则源侧**缺会话模型** → 本轮先落纯模型 |
| 登录墙 + 强制 JS 渲染 / 滑块验证 / 动态签名 | ❌ 规则引擎无法执行完整页面 JS | ⚠ 扩展可跑 JS，但依赖第三方扩展维护 | **只有这类必须后台 WebView** |
| 纯 App 接口（加密参数 / 设备指纹） | ❌ | ⚠ 依赖扩展 | 不建议 WebView 试点（成本高、易失效） |

**结论**：规则引擎 + 扩展宿主已覆盖绝大多数漫画站抓取形态；需要后台 WebView 的只剩「强制 JS 登录墙 / 动态签名」少数站点。因此值得做**站点会话模型**（让登录态可安全保存并在请求里复用），但 WebView 自动抽取应保持**可选试点**、默认关闭、仅单站点。

## 3. 后台 WebView 抽取代价与隔离边界评估

- **内存与进程**：Android WebView 首次初始化在应用进程内拉起 Chromium 渲染进程（数十 MB 级常驻）；后台不可见 WebView 仍受系统内存回收（LMK 可能直接杀渲染进程），需要 `onRenderProcessGone` 兜底重建。
- **生命周期**：双隐藏 WebView + `loadId` 代数守卫（参考 EasyCopy 思路）避免过期回调串页；提取超时（30s）与闲置 detach 必须做；Activity 销毁要 `destroy()` 释放。
- **与 `ChildFirstPathClassLoader` 的关系**：Mihon 扩展通过独立 `DexClassLoader` 加载，扩展代码不接触宿主 WebView；若新增 `webview/` 包，必须**只依赖 Android SDK + 宿主自身的 `source/` 纯模型**，不得反向依赖 `mihon/` 的类加载器或扩展 API，避免边界混层；Cookie 同步只能经宿主显式导出 `CookieManager.getCookie(url)` 文本，再由会话模型解析为 `Map`，不共享 `CookieJar` 实例。
- **站点会话**：WebView 拿到的 `token` / `cookies` / `userId` 必须走 `SiteSession` + `SecretStore` 加密落盘；明文不入 SharedPreferences、不入 `Backup` 导出、日志走 `SiteSessionGuard.redact`。
- **工作量**：单站点试点 = 登录 WebView 页面 + cookie 提取 + 会话存储 + 请求注入 + 401 重登提示 + 测试，预估 L；评估本身 S。

## 4. 本轮落地（纯模型，可单测）

新增 `source/SiteSession.kt`（纯 JVM）：

- `SiteSession(sourceId, token, cookies, userId, savedAt, generation)`：`hasAuth()` / `isExpired(now, ttlMs)`（默认 7 天本地兜底）/ `withGeneration`；
- `SiteSessionCodec.encode/decode`：JSON 往返，容错坏数据与错型字段；空 / 缺 `sourceId` 返回 null；
- `SiteSessionGuard`：`storageKey(sourceId)` = `site_session_<id>`（值交给 `SecretStore.encrypt`）；`accept(current, incoming)` 只接受更大 `generation`（防并发迟到回调覆盖新会话）；`onHttp401(code)`；`redact(s)` 脱敏摘要（不输出 token / cookie 值）。
- 单测 `SiteSessionTest` 10 项。

**未做（明确留到试点）**：真实 WebView 登录页、隐藏 WebView 抽章表、请求自动注入会话、401 自动清会话 UI 流程、`webview/` 包与 `check_areas.py` 新区域登记。

## 5. 风险清单

| 风险 | 等级 | 缓解 |
| --- | --- | --- |
| 后台 WebView 内存占用 / 被系统回收 | 高 | 仅试点单站点、闲置 detach、`onRenderProcessGone` 重建、默认关闭开关 |
| 凭据泄露（明文 SP / 备份 / 日志） | 高 | 只存 `SecretStore` 密文；备份排除 `site_session_*`；日志只用 `redact` |
| 并发回调串号（旧 WebView 迟到覆盖新会话） | 中 | `generation` 严格递增，`SiteSessionGuard.accept` 丢弃旧代/同代 |
| Cookie 同步与 OkHttp 口径不一致（domain/path/Secure） | 中 | 试点仅按 `CookieManager.getCookie(url)` 取单域文本、统一按 source 域注入；不跨域共享 |
| 与 Mihon 扩展宿主边界混层 | 中 | `webview/` 只依赖 SDK + `source/` 纯模型；Cookie 文本显式传递，不复用 `CookieJar` |
| 站点改版 / 风控升级导致 WebView 抽取失效 | 中 | 登录态失效（401）明确提示重登；抽取失败回退规则引擎；不做自动登录重试风暴 |
| 合规（自动登录 / 绕验证码） | 高 | 试点只做**用户手动在 WebView 登录**后提取会话，不做自动填表 / 绕过验证码 |
| 规则源会话注入影响镜像 failover | 低 | 会话按 `sourceId` 与域名绑定，镜像切换时只对同站点 origin 注入（复用 `MirrorFailover.rebase` 口径） |

## 6. 后续建议（下一阶段立项时）

1. 单站点试点开关（设置页隐藏项），只在用户主动点击「登录此源」时创建 WebView；
2. 复用 `SiteSession` / `Codec` / `Guard` 直接落 `SecretStore`；
3. `SourceRequest` 增加可选会话头注入（仅当源 `needsSession=true` 且存在会话）；
4. 试点通过后再考虑把 `webview/` 作为 source 区域子目录登记进 `docs/区域划分.md`。
