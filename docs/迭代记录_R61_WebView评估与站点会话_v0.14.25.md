# R61 / v0.14.25 —— 后台 WebView / 网页登录混合架构评估 + 站点会话模型（三参考仓清单 P1 · B-04）

- 日期：2026-12-31
- 版本：公开 `v0.14.25` / 个人 `v0.14.25-personal.77`（versionCode 570）
- 目标：按清单「先评估」要求给出覆盖矩阵 + 风险清单，并把不依赖 WebView 的站点会话纯模型先落地（加密落盘接口、代数守卫、401 清会话判定、脱敏摘要）。

## 改动清单

1. 新增 `docs/评估_B04_WebView与站点会话_v0.14.25.md`：现状基线（带行号）、站点类型覆盖矩阵（规则引擎 / Mihon 扩展宿主 / 必须 WebView）、后台 WebView 抽取代价与 `ChildFirstPathClassLoader` 隔离边界、单站点试点方案、8 条风险清单与缓解、后续立项建议。
2. 新 `source/SiteSession.kt`（纯 JVM）：
   - `SiteSession(sourceId, token, cookies, userId, savedAt, generation)`：`hasAuth()`、`isExpired(now, ttlMs=7 天默认)`、`withGeneration()`、`STORAGE_KEY_PREFIX="site_session_"`；
   - `SiteSessionCodec.encode/decode`：JSON 往返、容错坏数据 / 错型字段、空 sourceId 返回 null；
   - `SiteSessionGuard`：`storageKey`、`accept(current, incoming)`（只接受更大 generation，旧代/同代丢弃，防并发迟到回调覆盖）、`onHttp401(code)`、`redact(s)`（不泄露 token / cookie / userId 原值）。
3. `docs/区域划分.md` 登记 `SiteSession.kt` / `SiteSessionTest`（source 子包前缀规则覆盖，`check_areas.py` 无需新增根映射）。
4. 新 `SiteSessionTest.kt`（纯 JVM）10 项：hasAuth、TTL 过期与 savedAt=0 / ttl=0 容忍、编解码往返、坏数据与缺 sourceId、错型字段容错、代数守卫（新代接受/同代旧代丢弃）、首会话与跨源接受、存储键、401 判定、脱敏不泄露。

## 验证

- 公开 gate 2952 项（2942+10）全绿；个人 gate 3011 项（3001+10）全绿；`check_areas` 0 漏归 0 重归。
- 本轮不做真实 WebView 登录试点（清单要求先评估，试点为 L 级单独立项）；评估文档已明确试点范围、隔离边界、合规红线（只做用户手动登录后提取，不做自动填表 / 绕验证码）。
