# 迭代记录 R74 · 网络诊断探针：图片级 Range 双 Referer（v0.14.38 · 三参考仓清单 P2 B-05）

## 参考与现状（通读实现后）
- 清单 B-05（参考 EasyCopy `lib/services/network_diagnostics.dart:16-69`：分层诊断 网络 → DNS → 站点 → 图片 URL，图片层用 HEAD / Range 探测区分防盗链与 404）。
- 喵阅改前（`SourceEngine.kt` 的 `probe` / `healthCheck`、`FailureLog.kt`、`OnlineActivity.kt`）：
  - 现有「体检」只做搜一次 / 探目录 / 真取第一张图（`SourceEngine.probe` 走完整取图流程，拿到整张图才算过），失败只给一句原因，**不区分**「防盗链（必须带 Referer）」「图片 404」「403 / 需 Cookie」「返回 HTML 验证码页」「网络不可达」；
  - 排查防盗链一直靠猜（改 Referer 重试整条链路），没有「只读首包几十字节」的轻探针；
  - `FailureLog` 无图片诊断类目。
- 结论：新增一个**图片级网络诊断探针**：解析出源的首图地址与真实取图头后，发 `Range: bytes=0-31` 双探（带 Referer / 去掉 Referer 各一次），只读前 32 字节即断开，按两次结果对比出总判定；结果弹窗展示 + 写 `FailureLog`（area=`probe`）。

## 实现
### 1. `source/ImageProbe.kt`（新增文件，`source/` 子包整体归区域，无需改 `check_areas.py`）
- `object ImageProbe`：
  - 常量 `RANGE_HEADER = "bytes=0-31"`、`HEAD_BYTES = 16`（报告展示首包 hex 字节数）、`MAX_READ = 32`、`AREA = "probe"`；
  - `enum class Verdict { OK, REFERER_REQUIRED, NO_REFERER_ONLY, BLOCKED, NETWORK_ERROR }`；
  - `data class Attempt(withReferer, code, error?, contentType?, contentRange?, acceptRanges?, headHex, headLen, ms)`（`ok` = 无 error 且 2xx）；
  - `data class Report(url, withReferer, withoutReferer?, verdict, rangeNote, text, logLine)`；
  - 纯函数（单测不碰网络）：
    - `hexHead(bytes, max)` 小写两位 hex 按上限截断；`looksLikeImage(ct, headHex)`：`image/` 前缀或魔数（JPEG / PNG / GIF / RIFF·WebP / BMP / WebM·AVIF）；
    - `rangeHonored(code, contentRange)`：仅 206 且 `Content-Range` 以 `bytes ` 开头算真按 Range 返回；
    - `rangeNote(code, contentRange)`：416 →「服务端不支持 Range，已退化整取首包」；200 →「服务端忽略 Range，整份返回（仅读首 32 字节即断开，未下载整图）」；2xx 缺 Content-Range →「Range 状态不明」；
    - `classify(a)`：403 →「被拒（疑似防盗链 / 需 Cookie）」、404/410 →「图片不存在」、416 →「Range 被拒」、非 2xx → HTTP 码、读到 0 字节 →「响应为空」、不像图 →「返回了非图片内容（Content-Type）」、其余 →「可访问」；`usable(a)` = 2xx + 有字节 + 像图；
    - `verdict(withRef, noRef?)`：带可用且（不带可用 或 无第二次）→ OK；带可用不带不可用 → REFERER_REQUIRED；带不可用不带可用 → NO_REFERER_ONLY；两次都没拿到 HTTP 响应 → NETWORK_ERROR；否则 BLOCKED；
    - `verdictLabel(v)` 中文判定；`describe(url, withRef, noRef?)` 多行报告（判定 / 地址 / 两次明细：结论 · 耗时 · Content-Type · Content-Range · Accept-Ranges · 首字节 hex · Range 退化说明；无第二次时写明「未探测」）；
    - `logLine(url, withRef, noRef?)` 给 `FailureLog` 的单行留痕（`[VERDICT] 带Ref=code/ms 无Ref=code/ms · 判定 · url`，≤200 字不含换行）；
    - `refererOf(headers)` / `stripReferer(headers)`（大小写不敏感）。
  - `suspend fun run(url, headers, client = defaultClient()): Report`：OkHttp 8s 连接 / 读取超时、`Range: bytes=0-31`、只读前 32 字节即关连接；先带正常取图头探一次；头里有 Referer 才去掉 Referer 再探一次；不抛异常（IO / 非法地址都落成 `Attempt.error`）。

### 2. `SourceEngine.kt`
- 新增 `suspend fun firstImageTarget(src, keyword): FirstImageTarget?`：运行时 `rt.search(keyword).items.firstOrNull()` → `rt.detail(bookUrl)` 取第一章 → `rt.images(ch.url, maxPages = 1).firstOrNull()` → `rebase` + `ImageHeaders.merge(rt.headers, rt.imageRequestHeaders, pageRef)` 合并出与真实取图一致的请求头；任何一步拿不到 / 抛错返回 null。
- 新增 `data class FirstImageTarget(url, headers, bookName, chapterTitle)`，插在 `isTransportFailure` 前。

### 3. `FailureLog.kt`
- `areaLabel` 增 `"probe" -> "图片诊断"`（记录页可读）。

### 4. `OnlineActivity.kt`
- `healthCheck()` 体检菜单加第 4 项「诊断某源首图（Range 探针：带 / 不带 Referer 各探一次）」；原 `else -> askHealthKeyword()` 改为 `2 ->`，`else` 走新流程；
- `pickSourceForImageProbe(srcs, key)`：列表选源；
- `runImageProbe(s, key)`：有任务在跑先提示；`withContext(Dispatchers.IO)` + `withTimeout(PROBE_TIMEOUT_MS)` 调 `SourceEngine.firstImageTarget` → `ImageProbe.run`；拿不到首图 / 探测超时分别给明示文案；成功则 `FailureLog.record(ctx, "probe", report.logLine)` 留痕（可访问与防盗链也记，便于对照）并弹「首图诊断 · 源名」显示「书：… · 章节」+ 报告正文；Activity 已结束则不弹。

## 验收对照
- 只读首包不整取：请求头 `Range: bytes=0-31`，读满 32 字节即 stop；服务端忽略 Range 时也只读 32 字节就关并标注「未下载整图」；
- 区分防盗链：带 Referer 可访问 + 不带不可用 → `REFERER_REQUIRED`「防盗链：仅带 Referer 能取到」；反向 → `NO_REFERER_ONLY`（提示检查 Referer 是否写错）；两次都不可用按是否拿到 HTTP 响应区分 `BLOCKED` / `NETWORK_ERROR`；
- 错误也留痕：超时 / DNS / TLS / 403 / 404 / 非图片都进报告与 `FailureLog`（area=`probe` → 「图片诊断」）。

## 测试
- 新增 `source/ImageProbeTest.kt`（纯 JUnit，15 项）：`hexHead` 截断与无符号字节；`looksLikeImage` 的 Content-Type 判定 / 魔数兜底 / 非图片；`rangeHonored` 与 `rangeNote`（206 正常、416、200 忽略 Range、206 缺 Content-Range）；`classify` 全分支（可访问 / 403 / 404·410 / 416 / 500 / 非图片 / 响应为空 / 请求失败）；`usable`；`verdict` 各组合（含无第二次探测、带 Referer 被拒不带可用、超时 + 403 归 BLOCKED）；`refererOf` / `stripReferer` 大小写不敏感；`describe` 两例与 Range 标注；`logLine` 单行 ≤200 字。

## 门禁
- 公开仓 / 个人仓：见 rounds_progress.md R74 条目。

## 已知边界
- 探针不落 Cookie / 不清缓存：若站点是「首次 403 + Set-Cookie 后放行」，结论会落在 BLOCKED（403），报告里已提示「疑似防盗链 / 需 Cookie」；
- 第二次探测只在「原请求头里有 Referer」时才做；没有 Referer 可对比时单次可用即 OK，报告注明「未探测」；
- 「首图」取自搜索首个结果的第一本书第一章第 1 页（`maxPages = 1`），不跟随源的自定义翻页；
- 探针只诊断不修改任何源配置 / 不改 Referer 规则；结果仅展示与写 FailureLog；
- 超时固定 8s / 次（`OkHttpClient` 连接与读取），外层 `PROBE_TIMEOUT_MS` 兜底整个首图解析 + 探测。
