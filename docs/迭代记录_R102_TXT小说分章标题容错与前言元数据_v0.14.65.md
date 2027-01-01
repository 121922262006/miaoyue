# R102 / v0.14.65 · TXT 小说分章标题容错与前言书名作者提取（开源参考清单）

## 参考
- 开源参考清单 P0：`roxycon-dev/Ciallo-Reader`（MIT，https://github.com/roxycon-dev/Ciallo-Reader ，只借规则口径与流程、不复制代码、不引入依赖）。R95 已落地本地归档魔数识别；本轮对照其 `app/src/main/java/com/example/data/NovelTextImporter.kt` 的 TXT 分章标题识别口径（全角数字、汉字与序号间空白、繁体/异体序号、卷首与「终章/外传」等标记、`Chapter` / `Part` / `Vol.` 英文序号），落到喵阅 `novel/` 的 TXT/MOBI 共用章节标题判定。
- 读源码核实的缺口（两仓 `novel/` 实现一致）：
  - `ChapterTitleRule` 只认 `第[0-9零一二...两]+[章回节卷]`、`chapter\s+\d+` 与少量固定词（序章/楔子/引子/前言/后记/尾声/番外）：`第 1 章`（数字两侧带空格，非常常见）、全角数字 `第１２章`、繁体 `第一節/第二話`、`卷一/卷 12`、`终章/外传/序言/後記`、`Part IV/Vol. 3` 等均无法识别，整本会退化成「前言/正文」单章；
  - `TxtNovelParser` 产出的 `NovelMeta.title/author` 恒为空串，导入端只能拿文件名当书名、作者留空；大量 TXT 正文前本就有「书名：xxx / 作者：xxx」显式标注行。

## 改动
- 新增纯 Kotlin 对象 `novel/ChapterTitleRule.kt`（从 `Novel.kt` 独立出来，TXT/MOBI 共用，无 Android 依赖，归 library 区域）：
  - `normalize(line)`：去行首 BOM、全角数字/拉丁字母转半角、全角空格与不换行空格转普通空格（只用于判定，不改目录展示标题原文）；
  - `isTitle(line)`：在原有 `第...章/回/节/卷`、`chapter N`、序章/楔子/引子/前言/后记/尾声/番外基础上，容忍序号两侧空白、全角数字与繁体/异体序号（節/話、壹贰叁…/廿卅/萬兩），新增 `卷N`、`篇/部/集`、`序言/终章/外传/後記/尾聲` 与 `chapter/part/book/volume/ch./vol.` + 数字/罗马数字（带词边界）；保留行首锚定与 40 字长度上限，防正文误判。
- 新增纯 Kotlin 对象 `novel/TxtHeaderMeta.kt`：只在前言区最多 `MAX_SCAN_LINES = 40` 行内识别带显式标签与半/全角冒号的 `书名/书籍名/书籍名称/小说名/小说名称/作品名称/Title` 与 `作者/著者/Author` 行；书名去外层 `《》「」“”`，作者去末尾「 著」，长度超限/空值忽略。
- `novel/Novel.kt`：移除原内联 `ChapterTitleRule`（迁至独立文件）。
- `novel/TxtNovelParser.kt`：解析时在第一个章节标题前收集有限行前言，结束后用 `TxtHeaderMeta.parse` 写入 `NovelMeta.title/author`（无标注仍为空，由 `NovelImporter` 照旧用文件名兜底）；章节切分/偏移/字数口径不变。
- 新增 `NovelTxtStructureTest.kt`（8 项 JUnit 单测）：空白/全角/繁体标题、卷首与英文序号、正文与超长行拒绝、归一化不改变展示文本、前言标注多种写法、超长/超行数忽略、TXT 解析端到端（前言成章 + 元数据）、正文内「作者：」不误判。
- 区域登记：两仓 `scripts/check_areas.py` 的 `TEST_FILE_AREA` 补 `"NovelTxtStructureTest": "library"`（主代码在 `novel/` 由 `SUBPACKAGE_RULES` 前缀整体归 library）；两仓 `docs/区域划分.md` 小说数据层与测试清单同步补 `ChapterTitleRule.kt`、`TxtHeaderMeta.kt`、`NovelTxtStructureTest.kt`。
- 偏好键：本轮**不新增全局偏好键**，未改 `Prefs.kt`、`Backup.ALL_GLOBAL_PREFS_KEYS` 与 `Prefs.seedBookSettings`；未改 `app/build.gradle` 或 `keystore.properties`。

## 未照搬项（为何不做）
- Ciallo-Reader 的 160 字上限、把超长章节按 5000/MAX_CHAPTER_LENGTH 切块、无标题时按固定长度分段合并：喵阅现有 40 字阈值与「连续空标题跳过」「单章 >1MB 截断提示」「无标题单章正文」均有既有单测契约，本轮只扩标题识别与元数据提取，不动分章策略。
- Ciallo-Reader 的韩文/日文等更多语种标题规则与多格式（RTF/ODT/UMD/PDB）解析：喵阅小说格式集合与需求未覆盖，不引入。
- 前言「书名/作者」提取为本轮自主小打磨（Ciallo-Reader 未做），仅认显式标签行以控制误判。

## 验证
- `python scripts/check_areas.py`、`python scripts/check_debt.py` 两仓通过（0 漏归、0 重归、0 处无主 TODO）。
- 定向单测：两仓 `NovelTxtStructureTest` + `NovelParsersTest` 全绿（`targeted_r102_public.log` / `targeted_r102_personal.log`，含 `BUILD SUCCESSFUL`）。
- 全量门禁（PowerShell 工具直接执行 `.\scripts\gate.ps1`，两仓串行，首跑通过）：
  - 公开：3295 项单测全绿，用时 76s（`gate_r102_public.log`）；
  - 个人：3356 项单测全绿，用时 77s（`gate_r102_personal.log`）。
- 按用户 2027-01-02 02:02 指令，本轮本地不构建个人 APK / 旧钥匙兼容包（公开 APK 由 GitHub Release workflow 构建），versionCode 预计 611。

## 已知边界
- 仅作用于 TXT 与 MOBI 纯文本分章（共用 `ChapterTitleRule`）；EPUB/FB2/DOCX 走各自目录/标题结构，不受影响。
- 标题识别仍是行首关键词 + 40 字上限的启发式：`正文 第一章` 之类带前缀写法、非上述关键词的自定义分章（「一、xxx」等）仍不识别；正文中行首短句若恰好以 `第N章/卷N/Part N` 开头仍可能误判（与旧规则同类）。
- 前言书名/作者提取只认带冒号的显式标签行，且只在前 40 行内；`作者：xxx（译）` 等括注会原样保留为作者，不拆分。
- 既有边界不变：无标题 TXT 仍为单章「正文」，单章超过 1MB 仍截断显示并提示。
