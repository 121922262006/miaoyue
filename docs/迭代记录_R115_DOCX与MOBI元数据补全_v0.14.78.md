# R115 / v0.14.78 · DOCX 与 MOBI 导入元数据补全（开源参考清单）

## 参考
- 开源参考清单 P0：`roxycon-dev/Ciallo-Reader`（MIT，只借「本地文档解析同时提取元数据」的思路，独立实现、不复制代码、不引入依赖）。
  - 现状缺口：`DocxNovelParser` 解析出的 `meta.title` / `meta.author` 恒为空串，导入后只能退回文件名、作者栏空白（Word/WPS 导出的文档属性 `docProps/core.xml` 里本有 `dc:title` / `dc:creator`）；`MobiNovelParser` 已遍历 EXTH 取 201 封面记录偏移，但漏读 100 作者记录，`author` 同样恒空。

## 改动
- 新增 `novel/DocxMeta.kt`（纯逻辑，无 Android 依赖）：
  - `CORE_PATH = "docProps/core.xml"`、`MAX_FIELD = 200`、`Meta(title, author)`；
  - `parse(coreXml: ByteArray?)`：null / 空直接返回空；`NovelXml.decode`（BOM / UTF-16 / XML 声明编码）+ `NovelXml.parse`（jsoup XML 解析）提取首个非空 `title` / `creator`（按本地标签名匹配，兼容命名空间前缀），坏 XML / 非预期字节不抛异常返回空；
  - `clean`：去 NUL 与 BOM、连续空白折叠为单空格、限长 200（按折叠后长度上限预检 + `take(MAX_FIELD).trimEnd()` 兜底，不超上限也不以空格结尾）。
- 新增 `novel/MobiExth.kt`（纯逻辑）：
  - 把 `MobiNovelParser` 原先内联的 EXTH 遍历抽出为 `parse(r0, headerLen, exthFlags, fallbackCharset): Info(coverOffset, author)`，同时返回 type 201 封面记录偏移与首个非空 type 100 作者；
  - 校验 EXTH 标志位（`0x40`）、`EXTH` 魔数、记录数（`1..10_000`）与每条记录长度（`>= 8` 且不越界，越界即停止遍历）；非 100/201 类型跳过；
  - `decodeText`：去尾部 NUL，优先 UTF-8，出现替换符（非合法 UTF-8）回退 `fallbackCharset`（书内 textEncoding）；另处理 GBK 字节恰好构成合法 UTF-8 的误判（如「鲁迅」`C2B3 D1B8` 被解成 `³Ѹ`）：当 `fallbackCharset != UTF-8` 且 UTF-8 结果无汉字、回退结果含汉字且无替换符时采用回退结果；`clean` 与 `DocxMeta` 同口径限长。
- 接入：
  - `DocxNovelParser`：读完 `word/document.xml` 后 `DocxMeta.parse(z.read(DocxMeta.CORE_PATH))` 填 `meta.title` / `meta.author`（缺失/空时仍为空串，由导入器既有逻辑退回文件名）；
  - `MobiNovelParser`：改用 `MobiExth.parse` 取 `coverOffset` 与 `author`，`meta.author` 填 `exth.author`；原有 `exthFlags` 读取位置与正文解压/标题逻辑不变。
- 单测：新增 `novel/NovelMetaTest.kt` 9 项（DOCX 标题作者、UTF-16 BOM 与换行空白折叠、首个非空 creator、null/空/坏字节/无 dc 字段、200 字限长；EXTH 作者与封面偏移、NUL/BOM 清洗与 GB18030 回退含「鲁迅」合法 UTF-8 误判用例、首作者优先与空记录、标志关闭/坏魔数/截断/长度越界/超大记录数拒绝）；`NovelParsersTest` 增 2 项端到端（`docxReadsCorePropertiesTitleAndAuthor`、`mobiReadsAuthorFromExthRecord`），共 11 项。区域登记：两仓 `scripts/check_areas.py` 的 `TEST_FILE_AREA` 补 `NovelMetaTest: library` 并同步 `docs/区域划分.md`。
- 偏好键：本轮**不新增全局偏好键**，未改 `Prefs.kt`、`Backup.ALL_GLOBAL_PREFS_KEYS`、`Prefs.seedBookSettings`、`app/build.gradle` 或 `keystore.properties`；不引入依赖、不复制上游代码。
- 文档：两仓新增本迭代记录 + `CHANGELOG.md` 顶部段；个人仓 `docs/参考调研_开源漫画软件清单_2027-01-01.md` 落地记录追加 R115，并在 Ciallo-Reader 行备注补部分落地（状态列保持「待排期」）。

## 未照搬项（为何不做）
- 不解析 DOCX 的 `app.xml` 页数/字数与 XMP 扩展属性，除已有 201 封面与新增 100 作者外不读 MOBI EXTH 其余类型字段；
- 不改 DOCX 正文分章/切块规则与 MOBI 正文标题回退顺序，不引入第三方 mobi 库；
- 本轮本地不构建 APK（延续用户 2027-01-02 02:02 指令）。

## 验证
- 修复了首轮定向单测暴露的 2 处缺陷：① `clean()` 补空格后追加字符导致极端情况超出 200 上限 1 字；② GBK 字节「鲁迅」`C2B3 D1B8` 恰为合法 UTF-8（`³Ѹ`）导致替换符检测不触发回退。修复后两仓 `NovelMetaTest` + `NovelParsersTest` 定向单测全部通过（`targeted_r115_public.log` / `targeted_r115_personal.log`）。
- `python scripts/check_areas.py` 与 `python scripts/check_debt.py` 两仓通过（0 漏归 / 0 重归 / 0 未归属 TODO）。
- 全量门禁（`scripts/gate.ps1`，两仓串行，均首跑通过）：公开 3434 项全绿 87s（`gate_r115_public.log`）；个人 3495 项全绿 89s（`gate_r115_personal.log`）。
- 按用户 2027-01-02 02:02 指令，本轮本地不构建个人 APK / 旧钥匙兼容包（公开 APK 由 GitHub Release workflow 构建），versionCode 预计 624。

## 已知边界
- DOCX `dc:title` / `dc:creator` 为空或缺失时 `meta.title` / `meta.author` 仍为空串，由 `NovelImporter` 按既有口径退回文件名；不会用 `dc:subject` / `cp:keywords` 顶替。
- MOBI EXTH 作者长度上限 200 字，多个 type 100 记录只取第一个非空；EXTH 编码推断采用「UTF-8 优先 + 非 UTF-8 书内编码汉字回退」启发式，极小概率把刻意拉丁文作者名误判为 CJK 编码（仅当书内 textEncoding 非 UTF-8 且回退解码含汉字时）。
- 不改既有备份/导入存储结构，老书架已导入书籍的书名/作者不会自动回填，重新导入才会生效。

## 下一步
- R116 / 公开版 v0.14.79（个人对齐 personal.132，预计 vc 625）—— 继续按开源参考清单（剩余 Ciallo-Reader 混合书架、Mihon 备份/单作品覆盖小项、Tachiyomi 系阅读器纯逻辑细节、全量审查未结遗留）推进至公开版 v0.14.100；本地 APK 统一在 v0.14.100 后补建。
