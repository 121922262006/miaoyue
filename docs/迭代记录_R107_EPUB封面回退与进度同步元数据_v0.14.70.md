# R107 / v0.14.70 · EPUB 封面回退与进度同步元数据（开源参考清单）

## 参考
- 开源参考清单 P0：`roxycon-dev/Ciallo-Reader`（MIT，本地 EPUB/小说解析方向，只借「本地 EPUB 要能容错走通不同打包器产出」的思路，独立实现、不复制代码、不引入依赖）。
  - R106 落地记录明确留了「EPUB `<guide>` 封面回退」未做。对照 `novel/EpubNovelParser.kt` 的 `findCover`：旧实现只有三级回退（`properties="cover-image"` → `<meta name="cover">` → 文件名含 `cover` 的图片）。大量 EPUB2（老 Calibre / Sigil / 自制合集）只写 `<guide><reference type="cover" href="text/cover.xhtml"/></guide>`，封面图文件名还是 `images/p001.jpg` 这类流水名 —— 三级回退全部落空，封面退成文字封面；而且 `properties` 原来只按单个空格 `split(' ')`，多空格 / 换行分隔时会漏认 `cover-image`。
  - 本轮补上「guide 封面回退」（直指图片项直接用；指向 XHTML 封面页时取页内首张本地图，支持 `<img src>` 与 SVG `<image xlink:href>`，按页面路径解析相对路径并跳过外链），并抽成纯逻辑便于单测。
- 开源参考清单 P2：`gotson/komga`（MIT）与 `Suwayomi/Suwayomi-Server`（MPL-2.0，只借行为口径、不看代码搬实现）多端进度 / 书库元数据模型方向。
  - 对照喵阅 `ProgressSync.merge` / `SyncEngine.applyLocal`：合并规则是「每本书按最后阅读时间取新」，但**本地较新（或同时间）时整条直接保留本地** —— 本机缺标题 / 总页数（`total=0`）而远端有有效值时，远端的元信息被直接丢弃；且 `applyLocal` 只在时间更新时写盘，本机「只缺总量」的条目即使合并结果补齐了也不会回写。结果是一边只读过、一边有总量的书，总量永远合不回来（书架进度显示「12 / 0」）。
  - 本轮落成「页码 / 时间按最后阅读时间归属，标题 / 总页数等元信息跨端互补；只缺总量时回写只补 `total_pages_<key>`、不改页码与时间戳」（进度与元信息分离，Komga 等库管理模型同此口径）。

## 改动
- 新增 `novel/EpubCover.kt`（library 区域，纯 Kotlin，无 Android 依赖）：
  - `EpubCover.Item`（清单项：id / href / mediaType / properties），`EpubNovelParser` 复用同一类型，去掉重复私有 `Item`；
  - `isCoverImage`：`properties` 按空格 / 制表 / 换行等任意空白分词后判断是否含 `cover-image`（修正多空格 / 换行分隔漏认）；
  - `directCandidates(items, manifestCoverId, guideHref)`：清单内可直接当封面的候选，顺序 `cover-image` → `<meta name="cover">` 指向项 → guide 指向的图片项（去重保序）；
  - `nameCandidates` / `isGuideImage`：文件名为 `image/*` 且含 `cover` 的旧回退与 guide 是否直指图片项；
  - `firstImageSrc(html)` / `pageImageHref(pageHref, html)`：封面页取首张图（`<img src>` 或 SVG `<image xlink:href>` / `href`，空 src 跳过），外链（`data:` / `http(s)` / `//`）拒绝，相对路径按 `NovelXml.resolvePath`（R106 的 `EpubPath`）解析。
- `novel/EpubNovelParser.kt`：
  - 解析 OPF 时读取 `<guide><reference type="cover" href="..."/></guide>` 并按 OPF 目录解析成包内路径；
  - `findCover` 改为四级：清单直指图片（`cover-image` → meta → guide 图片项）→ guide 指向 XHTML 封面页时读页取首图 → 文件名含 cover 回退；任一级读到非空字节即返回，原有前两级优先级不变。
- `ProgressSync.kt`：`merge` 的「本地保留」分支（本地更新或同时间）在保持本地页码 / 时间戳的同时，从远端补齐缺失的标题（本地为空时）与有效总量（本地 `total <= 0` 时）；本地已有标题 / 总量时不被远端旧值覆盖。`remoteWon` 分支原已互补，现两侧对称。
- `SyncEngine.kt`：`applyLocal` 在原有「时间更新才写进度」之外新增「本地保留但本机该条总量缺失或 ≤ 0，而合并结果有有效总量」分支：只写 `total_pages_<key>`，不动 `last_page_` 与 `opened_at_`；本机已有总量（> 0）不覆盖。
- 单测：
  - 新增 `novel/EpubCoverTest.kt`（8 项纯 JVM 单测：`cover-image` 优先且容忍混合空白、无 prop 时用 meta cover id、guide 图片项排在 meta 后且去重、guide 指向 XHTML 不算直指图片、文件名回退只收 image 且含 cover、`<img>` 与 SVG `<image xlink:href>` 首图提取、封面页相对路径与百分号 / 字面 `+` 解析、外链与空 src 拒绝）；
  - `novel/NovelParsersTest.kt` 补 1 项 EPUB 端到端：`epubGuideCoverPageFallbackWhenNoCoverPropertyMetaOrCoverName`（只有 `<guide type="cover">` + XHTML 封面页 + SVG 图 + 流水名 `images/p001.jpg`，旧实现 `coverBytes=null`，新实现拿到图片字节）；
  - `ProgressSyncTest.kt` 补 4 项：本地较新补齐缺失标题 / 总量、本地已有标题 / 总量不被覆盖、同时间戳页码不抖动但补元信息、远端也无总量时保持未知；
  - `SyncEngineTotalTest.kt` 补 2 项 Robolectric：本地保留条目只回填总量且不改页码 / 时间戳、本机已有总量不被同时间回填覆盖。
- 区域登记：两仓 `scripts/check_areas.py` 的 `TEST_FILE_AREA` 补 `EpubCoverTest: library`（`novel/EpubCover.kt` 由 `novel/` 前缀规则归 library）；两仓 `docs/区域划分.md` 小说数据层解析器列表、新增测试清单与纯逻辑清单同步补 `EpubCover.kt` / `EpubCoverTest.kt`。
- 文档：两仓新增本迭代记录 + `CHANGELOG.md` 顶部段；个人仓 `docs/参考调研_开源漫画软件清单_2027-01-01.md` 落地记录追加 R107，并在 Ciallo-Reader 行与 P2 其余（Suwayomi/Komga）行备注补部分落地（状态列保持「待排期」/「按需」）。

## 未照搬项（为何不做）
- 未照搬 Ciallo-Reader 的完整 EPUB 解析器、EPUB3 nav 嵌套目录树、内嵌字体/样式渲染与混合书架统一分类（R106 已列，本轮同样不做）。
- EPUB 封面仍只取「一张图片」：不解析封面页的版式 / 文字封面排版，也不识别 `<guide type="title-page">` 等其它 guide 类型；guide 页内只取首张 `<img>` / SVG `<image>`（不处理 CSS `background-image`）。
- 未照搬 Komga / Suwayomi 的完整进度数据模型（页内比例 / 阅读时长 / 系列级进度 / 书签同步）：喵阅 `ProgressSync` 协议保持 v1，仍按「书 key + 页 + 时间 + 总量 + 标题」演进，不改备份与远端快照 schema。
- 未对「本地保留且总量被远端补齐」的条目改写 `opened_at_` 或 `last_page_`（避免两台设备同时读时互相触发来回覆盖）；本机已有总量时也不拿远端不同总量覆盖（总量以本机实际页数为准）。
- 未引入任何第三方依赖、未复制上游代码；未新增 / 修改全局偏好键（`Prefs.kt` / `Backup.ALL_GLOBAL_PREFS_KEYS` / 书级播种均未动）。

## 验证
- `python scripts/check_areas.py`、`python scripts/check_debt.py` 两仓通过（0 漏归、0 重归、0 处无主 TODO）。
- 定向单测（公开仓）`EpubCoverTest` + `NovelParsersTest` + `ProgressSyncTest` + `SyncEngineTotalTest` 全绿（`targeted_r107_public.log`）。
- 全量门禁（PowerShell 工具直接执行 `scripts/gate.ps1`，两仓串行，均首跑全绿）：
  - 公开：3356 项单测全绿，用时 172s（`gate_r107_public.log`）；
  - 个人：3417 项单测全绿，用时 216s（`gate_r107_personal.log`）。
- 按用户 2027-01-02 02:02 指令，本轮本地不构建个人 APK / 旧钥匙兼容包（公开 APK 由 GitHub Release workflow 构建），versionCode 预计 616。

## 已知边界
- EPUB 封面回退只看 OPF `<guide>` 的 `reference type="cover"`；不处理 `type="title-page"` / `type="other.ms-coverimage"` 等旧私有写法，也不解析封面页的 CSS 背景图。
- `<meta name="cover">` 指向 XHTML（而非图片）时保持旧行为按图片字节尝试读取；guide 指向的 XHTML 里若无任何 `<img>` / SVG `<image>` 或首图是外链 / 缺失条目，则继续回退到文件名含 `cover`。
- 进度合并的标题 / 总量互补只在「本机该字段为空 / 0」时生效；两端总量都有效但不一致时以本机为准，不做取大或校验。
- `applyLocal` 的总量回填仅在合并结果时间戳不晚于本机时触发（即本地保留分支）；远端更新时间仍走原路径写页码 + 时间 + 总量。
- 未改远端快照文件名 / 版本协议；老版本设备仍按原规则读取，只是新设备合并后能保留并回填总量。
