# R109 / v0.14.72 · 外部打开文件分流与 EPUB 多 rootfile 选包（开源参考清单）

## 参考
- 开源参考清单 P0：`roxycon-dev/Ciallo-Reader`（MIT，只借「本地多格式识别 + 外部『打开方式 / 分享』导入」的功能思路，独立实现、不复制代码、不引入依赖）。
  - 对照喵阅现有实现：R95 的 `OpenFileActivity` 已按 `ArchiveSniff` 魔数 + 扩展名接收漫画归档 / PDF，但只认 `.cbz/.zip/.cbr/.rar/.pdf`，小说书架支持的 `.txt/.epub/.fb2/.docx/.mobi/...` 从其他应用分享到喵阅会被直接拒绝；同时 `.epub` / `.docx` / `.fb2.zip` 本身是 ZIP，若先走魔数会被误判成漫画。
  - 本轮把「外部打开 / 分享文件的去向判定」抽成纯逻辑 `IncomingFileRoute`，按「小说格式优先于 ZIP 魔数」分流到小说书架或漫画书架；并参考 EPUB OCF 规范 `container.xml` 可含多个 `rootfile` 的设计，把 EPUB 选包逻辑抽成 `EpubPackage`。

## 改动
- 新增 `IncomingFileRoute.kt`（library，纯 JVM）：`decide(name, head)` 返回 `Decision(target, kind, legacyDoc)`，`target` 为 `COMIC / NOVEL / UNSUPPORTED`；`accepts` 供页面判断。
  - 先按 `NovelParsers.extOf` 判小说扩展名：`.doc` 旧 Word 仍归小说并标 `legacyDoc`（交导入器给出「请另存为 .docx」提示）；`NovelImporter.SUPPORTED_EXTS`（txt/text/epub/fb2/fb2.zip/docx/mobi/prc/azw3/azw）优先认领小说，避免与 ZIP 魔数冲突；
  - 其余走 `ArchiveSniff.resolve(head, LibraryScanner.kindOf(name))`：魔数命中优先，认不出回退扩展名，返回漫画 `Kind` 或拒绝。
- `OpenFileActivity.kt`（两仓同实现）：改用 `IncomingFileRoute.decide` 过滤与分流；小说项走 `NovelImporter.import`（后台 IO）收进 `filesDir/novels`，失败展示解析器给出的具体原因（如旧 `.doc` 另存提示 / 文件已存在 / 损坏）；全部成功后单本可直接打开对应 `NovelReaderActivity` 或 `ReaderActivity`；空态文案补齐小说支持格式。
- `AndroidManifest.xml`（两仓分别补）：`ACTION_VIEW` 过滤器补 `text/plain`、`application/epub+zip`、`application/x-fictionbook+xml`、`application/vnd.openxmlformats-officedocument.wordprocessingml.document`、`application/x-mobipocket-ebook`，让小说文件也能从「其他应用打开」进入喵阅。
- `novel/EpubStructure.kt`：新增 `EpubPackage.candidates(container)`（按文档顺序取带非空 `full-path` 的 `rootfile`，按 `EpubPath` 归一化并跳过空路径）与 `EpubPackage.pick(container, exists)`：优先 `media-type="application/oebps-package+xml"` 且实际存在的候选，其次任一实际存在候选，都不存在时回退首个候选（保留旧行为交调用方报损坏）。`novel/EpubNovelParser.kt` 改用 `EpubPackage.pick(cdoc) { z.find(it) != null }`。
- 单测：新增 `IncomingFileRouteTest`（8 项纯 JVM：小说扩展名含 ZIP 魔数仍归小说 / 旧 `.doc` 标记 / 漫画归档与 PDF 扩展名 / 魔数纠偏误导与无扩展名 / 无头 `.zip` 回退 / 未知类型拒绝 / 文本头不冒充归档 / `accepts` 一致）；`EpubStructureTest` 增补 6 项（路径归一化跳空项、优先 OPF 媒体类型、跳过缺失首包、优先包缺失时用存在非优先包、都不存在回退首个、无 rootfile 返回 null）；`NovelParsersTest` 增补 1 项端到端（首个 rootfile 缺失时改选实际存在包并解析出章节）。
- 区域登记：两仓 `scripts/check_areas.py` 的 `MAIN_FILE_AREA` 补 `IncomingFileRoute: library`；两仓 `docs/区域划分.md` 在导入与扫描、`EpubStructure.kt` 说明、测试清单与纯逻辑清单补 R109 条目。
- 文档：两仓新增本迭代记录 + `CHANGELOG.md` 顶部段；个人仓 `docs/参考调研_开源漫画软件清单_2027-01-01.md` 落地记录追加 R109，并在 Ciallo 行备注补 R109 部分落地（状态列保持「待排期」）。

## 未照搬项（为何不做）
- 未把小说文件并入漫画书架做混合书架：两套书架数据模型（`ComicCache` / `NovelStore`）、进度与阅读器分离，合并需要独立一轮设计；本轮只在统一入口按类型分流。
- 未新增 `ACTION_SEND` 分享过滤器的 mimeType 收窄（沿用现有通配写法，由 `OpenFileActivity` 内部判定拒绝并提示）；未新增 `text/html`、RTF、UMD 等其他小说格式。
- 未照搬 Ciallo-Reader 的完整多格式解析器与书架 UI；未引入任何第三方依赖、未复制上游代码。

## 验证
- `python scripts/check_areas.py`、`python scripts/check_debt.py` 两仓通过（0 漏归、0 重归、0 处无主 TODO）。
- 全量门禁（用 PowerShell 工具直接执行 `scripts/gate.ps1`，两仓串行）：
  - 公开：首跑因新增单测字节字面量编译错误失败（已修），次跑 1 项 `EpubStructureTest.packageFallsBackToFirstCandidateWhenNothingExists` 失败（`EpubPackage.pick` 回退口径与注释不符，已修）；第三跑 **3378 项单测全绿，用时 140s**（`gate_r109_public.log`）；
  - 个人：**3439 项单测全绿，用时 151s**（`gate_r109_personal.log`），首跑全绿。
- 按用户 2027-01-02 02:02 指令，本轮本地不构建个人 APK / 旧钥匙兼容包（公开 APK 由 GitHub Release workflow 构建），versionCode 预计 618。

## 已知边界
- 外部文件去向只看「显示文件名 + 文件头前 16 字节」：无扩展名的小说文件（如纯文本被改成 `.bin`）无法按魔数识别，会按不支持拒绝；显示名取不到时同样可能误拒，属 provider 元数据限制。
- 小说导入以来源 URI（`NovelImporter.import` 的 `originUri`）计算 ID，同一 URI 再次分享导入会提示「书架上已有这本」；`OpenFileActivity` 不覆盖已有记录。
- EPUB 选包只在 `container.xml` 的 `rootfile` 列表内挑选，路径仍按 `EpubPath` 归一化；若个别 ZIP 条目大小写与 `full-path` 不一致，沿用 `NovelZip` 现有查找口径（本轮不改 ZIP 层）。带 `META-INF/encryption.xml` 的加密 EPUB 仍直接判损坏，与旧行为一致。
- 未新增任何全局偏好键，`Prefs` / `Backup` / `seedBookSettings` 无改动。
