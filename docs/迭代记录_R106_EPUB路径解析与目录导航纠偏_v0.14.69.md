# R106 / v0.14.69 · EPUB 路径解析与目录导航纠偏（开源参考清单）

## 参考
- 开源参考清单 P0：`roxycon-dev/Ciallo-Reader`（MIT，本地 EPUB/小说解析方向，只借「本地 EPUB 要能容错走通不同打包器产出」的思路，独立实现、不复制代码、不引入依赖）。
  - 对照喵阅现有 `novel/EpubNovelParser.kt` 与 `novel/NovelXml.kt`（R65 系列元数据、R102 TXT 规则均已有，EPUB 解析此前未专项复核），逐条核对 OPF/nav/NCX 资源定位，发现两处会静默丢章 / 章名被覆盖的问题：
    1. 路径解析用 `URLDecoder.decode` 解整个 href —— 它按表单编码语义把**字面 `+`** 解成空格，`text/ch+1.xhtml` 这类文件名带 `+` 的章节解出 `text/ch 1.xhtml`，与 ZIP 条目对不上，整章被 `continue` 静默跳过；
    2. EPUB3 导航文档常同时含 `<nav epub:type="toc">` 与 `<nav epub:type="landmarks">`，旧实现把所有 `nav a[href]` 都写进目录表，landmarks 里指向同一章的「正文开始」会覆盖 toc 的真正章节标题。
  - 本轮落成「EPUB 资源路径按 path 语义解析 + EPUB3 目录 nav 只取目录型」，并抽成独立纯逻辑便于单测。
- 未照搬 Ciallo-Reader 的完整 EPUB 解析器、EPUB 内嵌字体/样式渲染、阅读进度与书架混合分类（喵阅已有自己的 `NovelZip` 随机读与解析器体系，另评）。

## 改动
- 新增 `novel/EpubStructure.kt`（library 区域，纯 Kotlin，无 Android 依赖）：
  - `EpubPath.decode(s)`：按 URL path 语义只解 `%XX`（连续字节按 UTF-8 解码），**字面 `+` 原样保留**，畸形 `%`（如 `%ZZ`、结尾 `%2`）原样保留，不再使用 `URLDecoder`；
  - `EpubPath.resolve(baseDir, href)`：去 `#frag` / `?query` → 百分号解码 → 拼基准目录 → 归约 `.` / `..` → 去前导 `/`，反斜杠按 `/` 处理（Windows 打包器）；
  - `EpubToc.isTocNav(nav)`：`epub:type` 词表含 `toc`，或 `role` 为 `doc-toc` / `toc`；
  - `EpubToc.tocNav(doc)`：多个 `<nav>` 时优先目录型（忽略 landmarks / page-list / lot 等辅助导航），无任何目录标记时退回第一个 nav（兼容不规范 EPUB3）；
  - `EpubToc.links(doc)`：目录链接 `(href, label)` 保序、去首尾空白、跳过空 href / 空标签。
- `novel/NovelXml.kt`：`resolvePath` 改为委托 `EpubPath.resolve`（EPUB / DOCX relationship target 共用同一口径，旧的 `URLDecoder` 实现移除）。
- `novel/EpubNovelParser.kt`：EPUB3 nav 分支改用 `EpubToc.links(doc)` 取代 `doc.select("nav a[href]")`；NCX / 封面 / spine 逻辑不变。
- 单测：
  - 新增 `novel/EpubStructureTest.kt`（8 项纯 JVM 单测：字面 `+` 与百分号解码、畸形 `%` 保留、基准目录拼接、片段/查询剥离与 `.`/`..`/反斜杠归一、多个 nav 优先 `epub:type=toc`、`role=doc-toc` 与回退首个 nav、链接去空白与跳过空项、XML 解析器文档下识别 `epub:type`）；
  - `novel/NovelParsersTest.kt` 补 2 项端到端：`epubHrefWithLiteralPlusResolvesMatchingZipEntry`（manifest/nav href 带 `+` 能找到 ZIP 条目并解析章节）、`epub3NavIgnoresLandmarksWhenTocNavPresent`（landmarks 不再覆盖 toc 章节标题）。
- 区域登记：两仓 `scripts/check_areas.py` 的 `TEST_FILE_AREA` 补 `EpubStructureTest: library`（`novel/EpubStructure.kt` 由 `novel/` 前缀规则归 library）；两仓 `docs/区域划分.md` 小说数据层解析器列表与新增测试清单同步补 `EpubStructure.kt` / `EpubStructureTest.kt`。
- 文档：两仓新增本迭代记录 + `CHANGELOG.md` 顶部段；个人仓 `docs/参考调研_开源漫画软件清单_2027-01-01.md` 落地记录追加 R106，并在 Ciallo-Reader 行备注补部分落地（状态列保持「待排期」）。

## 未照搬项（为何不做）
- 未改 NCX 解析：NCX 为纯 XML 导航点，`NovelXml.allByLocal` 按文档序已稳定，不存在多 nav 覆盖问题。
- 未做 EPUB `<guide>` 封面回退与 EPUB3 nav 嵌套层级目录树：现有封面三级回退（`cover-image` → `<meta name="cover">` → 文件名含 cover）与扁平章节目录已满足分章阅读，复杂目录树会牵动 `ChapterToc` 模型（另评）。
- 未照搬 Ciallo-Reader 的跨格式图书统一模型与扩展名/内容双识别注册表（喵阅 `NovelParsers` 扩展名 + 魔数二级判定已在 R7 体系内自洽）。
- 未引入任何第三方依赖、未复制上游代码。

## 验证
- `python scripts/check_areas.py`、`python scripts/check_debt.py` 两仓通过（0 漏归、0 重归、0 处无主 TODO）。
- 定向单测（个人仓）`EpubStructureTest` + `NovelParsersTest` 54 项全绿（`targeted_r106_personal.log`，修复前旧实现下两条端到端用例会分别丢章 / 标题变成「正文开始」）。
- 全量门禁（PowerShell 工具直接执行 `scripts/gate.ps1`，两仓串行，均首跑全绿）：
  - 个人：3402 项单测全绿，用时 80s（`gate_r106_personal.log`）；
  - 公开：3341 项单测全绿，用时 91s（`gate_r106_public.log`）。
- 按用户 2027-01-02 02:02 指令，本轮本地不构建个人 APK / 旧钥匙兼容包（公开 APK 由 GitHub Release workflow 构建），versionCode 预计 615。

## 已知边界
- 路径解码只处理 `%XX` 与反斜杠归一，不做 Unicode NFC/NFD 归一（极少数把文件名存成分解形式的 ZIP 仍可能对不上）。
- `EpubToc` 只按 `epub:type` 的 `toc` 词与 `role=doc-toc/toc` 识别目录型 nav；两者都缺且首个 nav 不是目录（如把 page-list 放最前）时会退回首个 nav，与传统不规范 EPUB 行为一致。
- EPUB3 nav 仍映射为「一个文件一个章名」扁平结构（同文件多锚点只保留最后一个链接的标签）；不解析嵌套目录树。
- 本次只修正 EPUB/DOCX 共用路径解析与 EPUB3 nav 选取；EPUB `<guide>` 封面回退、多 rootfile 选择、DRM/字体嵌入与 Ciallo-Reader 的混合书架分类仍未做。
