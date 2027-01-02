#!/usr/bin/env python3
"""区域划分校验（喵阅）

## 它解决什么问题

长期维护时，仓库需要一张「哪个文件归哪个区域」的固定地图，避免新人靠目录名猜职责。
本脚本就是这张地图的**可执行版本**：对仓库只读扫描，核对两件事——

- **0 漏归**：每一个受版本控制的文件都必须命中某条区域规则；
- **0 重归**：每个文件恰好命中一条规则，不存在同时属于两个区域的情况。

区域划分的口径、边界说明和典型文件见 `docs/区域划分.md`。本脚本与该文档必须同步修改：
新增源码文件时，先在文档里写明归属，再在下面的规则里落一条对应映射。

## 用法

    python scripts/check_areas.py            # 以脚本所在仓库为根扫描
    python scripts/check_areas.py --root <仓库根目录>
    python scripts/check_areas.py --list     # 按区域列出全部文件

有漏归 / 重归时退出码 1，全部通过退出码 0。
"""

import argparse
import os
import subprocess
import sys
from typing import Optional

# ---------------------------------------------------------------------------
# 区域定义：code -> (显示名, 一句话职责)
# ---------------------------------------------------------------------------

AREAS = {
    "core":      ("应用骨架与公共基础", "Application / 全局作用域 / 启动排期 / 日志 / 偏好 / 加密与共享构件"),
    "reader":    ("阅读器与阅读交互", "阅读器 Activity、页面解码与排版、翻页 / 缩放 / 手势 / 章节与进度"),
    "library":   ("书架与本地书库", "书架视图与交互、导入扫描、书元数据、缓存治理、备份导出、容器格式"),
    "source":    ("在线书源、订阅与网络仓储", "规则书源引擎、RSS 订阅、追更与下载队列、自有网络存储、进度同步"),
    "mihon":     ("Mihon/Tachiyomi 扩展宿主", "扩展 APK 加载器、宿主服务与 extensions-lib 兼容 API"),
    "translate": ("翻译管线", "OCR、LLM 翻译、术语表、气泡排版与译文存储"),
    "enhance":   ("画质增强与上色", "超分 / Anime4K / 锐化后端、离线预增强、上色后端与出书自检"),
    "infra":     ("工程支撑", "构建配置、Native、资源、脚本、工具、CI 与文档"),
    "qa":        ("跨域回归与静态契约", "不绑定单一功能域的常驻回归测试、跨模块一致性契约"),
}

# ---------------------------------------------------------------------------
# 规则表
#
# 每条规则 = (area, 匹配说明, 谓词)。谓词接收归一化后的 rel 路径（正斜杠分隔），
# 返回 bool。规则**必须两两互斥**：脚本会统计每个文件命中的规则数，
# 命中 0 条记为「漏归」，命中 ≥2 条记为「重归」。
#
# 顺序不影响判定结果，只影响输出展示顺序。
# ---------------------------------------------------------------------------

DSH_ROOT = "app/src/main/java/com/dsh/comic/"
KANADE_ROOT = "app/src/main/java/eu/kanade/tachiyomi/"

# 子目录包 → 区域（前缀规则，互斥：这些包名互不嵌套）
SUBPACKAGE_RULES = [
    ("enhance",   DSH_ROOT + "color/"),
    ("translate", DSH_ROOT + "llm/"),
    ("translate", DSH_ROOT + "translate/"),
    ("translate", DSH_ROOT + "tasks/"),
    ("source",    DSH_ROOT + "source/"),
    ("mihon",     DSH_ROOT + "mihon/"),
    ("mihon",     KANADE_ROOT),
    ("library",   DSH_ROOT + "novel/"),
]

# 主包根目录下的散文件：文件名（去掉 .kt）→ 区域。
# 归类依据是真实代码职责，不是文件名猜义；边界存疑的条目在文档里注明。
ROOT_FILE_AREA = {
    # --- core：应用骨架与公共基础 ---
    "App": "core",
    "AppScope": "core",
    "StartupTasks": "core",
    "H": "core",
    "Prefs": "core",
    "AtomicWrite": "core",
    "Fmt": "core",
    "Hex": "core",
    "NaturalOrder": "core",
    "HanziFold": "core",
    "ZoomTaps": "core",
"PagePercent": "core",
"PageHaptic": "core",
"BookOverrideKeys": "core",
    "CacheMigration": "core",
    "ZhTw2s": "core",
    "ZhDictStore": "core",
    "DualPair": "core",
    "KeyedLimiter": "core",
    "QueueScope": "core",
    "CrashLog": "core",
    "FailureLog": "core",
    "SecretStore": "core",
    "CleartextPolicy": "core",
    "NotifyGate": "core",
    "UiKit": "core",
    "SettingsVisualSpec": "core",
    "MenuVisualSpec": "core",
    "OptionDialogVisualSpec": "core",
    "StatsDialogVisualSpec": "core",
    "SyncFormVisualSpec": "core",
    "FollowCalendarVisualSpec": "core",
    "PageJumpVisualSpec": "core",
    "PairingVisualSpec": "core",
    "OnlineUpdatePanelSpec": "core",
    "ReaderTuneVisualSpec": "core",
    "FirstUseCopy": "core",
    "Feedback": "core",

    # --- reader：阅读器与阅读交互 ---
    "ReaderActivity": "reader",
    "ReaderBrightness": "reader",
    "ReaderOnboarding": "reader",
    "TranslateFirstRunTip": "reader",
    "TranslateFailureState": "reader",
    "ReaderPrefsActivity": "reader",
    "ReaderPresets": "reader",
    "ReaderScene": "reader",
    "ReaderSettings": "reader",
    "ReaderVisualSpec": "reader",
    # R81 / C-12：阅读信息浮层（纯配置模型 + 展示视图）
    "ReaderInfoSettings": "reader",
    "ReaderInfoOverlayView": "reader",
    "PageAdapter": "reader",
    "PageBookmarks": "reader",
    "PageLoader": "reader",
    "PageLoadFeedback": "reader",
    "PageProgress": "reader",
    "PageSave": "reader",
    "PageSizing": "reader",
    "PageSlicing": "reader",
    "ZoomImageView": "reader",
    "ZoomKeep": "reader",
    "PageLayout": "reader",
    "WideZoom": "reader",
    "TapCooldown": "reader",
    "TapZones": "reader",
    "VolumeKeyAction": "reader",
    "OrientationLock": "reader",
    "AutoScroll": "reader",
    "AutoPageTurn": "reader",
    "ReaderBackPolicy": "reader",
    "WebtoonAuto": "reader",
    "WebtoonDetector": "reader",
    "ChapterListModel": "reader",
    "ChapterNav": "reader",
    "ChapterCompletionPolicy": "reader",
    "ChapterPrefetch": "reader",
    "ChapterSessionPool": "reader",
    "ChapterSkip": "reader",
    "ChapterWindow": "reader",
    "ReaderWindowPolicy": "reader",
    "ReadingClock": "reader",
    "ReadingPos": "reader",
    "ReadProgress": "reader",
    "ProgressThrottle": "reader",
    "ComicSession": "reader",
    "Resample": "reader",
    "DecodeSizing": "reader",
    "ImageSize": "reader",
    "WebpAnim": "reader",
    "BorderCrop": "reader",
    "CropSampling": "reader",
    # 小说模式（v0.13.461）：独立小说阅读页 + 左右翻页视图
    "NovelReaderActivity": "reader",
    "NovelPageView": "reader",
    "NovelKeyNav": "reader",
    # R112：小说翻页模式邻章预读窗口（纯逻辑）
    "NovelChapterPrefetch": "reader",
    # R113：小说翻页模式定时自动翻页判定（纯逻辑）
    "NovelAutoTurn": "reader",

    # --- library：书架与本地书库 ---
    "LibraryActivity": "library",
    "LibraryAdapter": "library",
    "LibraryA11y": "library",
    "Pages": "library",
    "CollectionController": "library",
    "ImportController": "library",
    "DeviceScanner": "library",
    "FolderBookRule": "library",
    "Comic": "library",
    "ComicMeta": "library",
    "ComicInfo": "library",
    "Metadata": "library",
    "ComicCache": "library",
    "ShelfMeta": "library",
    "ShelfMetaCodec": "library",
    "ShelfMetaMerge": "library",
    "ShelfSearch": "library",
    "ShelfSort": "library",
    "ShelfUpdates": "library",
    "ShelfFilterEmpty": "library",
    "ShelfSelection": "library",
    "ShelfSnapshot": "library",
    "ShelfBatch": "library",
    "ShelfGhosts": "library",
    "ContinueRead": "library",
    "HotStats": "library",
    "SearchHighlight": "library",
    "MetaThrottle": "library",
    "Scrape": "library",
    "ScrapeController": "library",
    "Scraper": "library",
    "Dedup": "library",
    "PageDedup": "library",
    "PageHasher": "library",
    "PerceptualHash": "library",
    "PrivateShelf": "library",
    "PrivateShelfLock": "library",
    "CacheLimit": "library",
    "CacheTrim": "library",
    "OfflineTrim": "library",
    "StorageAudit": "library",
    "StorageDomains": "library",
    "StorageOverview": "library",
    "DemoComic": "library",
    "Backup": "library",
    # R101：备份顶层分节写出/应用口径（纯逻辑）
    "BackupSections": "library",
    # R103：备份 novels 嵌套 novelSchema 版本守卫（纯逻辑）
    "BackupNovelSchema": "library",
    "AutoBackup": "library",
    "AutoBackupWorker": "library",
    "CbzExport": "library",
    "ComicExport": "library",
    # R94：批量导出落点规划（同名加序号 / 跳过已存在，纯逻辑）
    "ExportBatchPlan": "library",
    "ExportNameTemplate": "library",
    # R95：本地归档文件头魔数识别与扩展名纠偏（纯逻辑）
    "ArchiveSniff": "library",
    "ZipArchive": "library",
    "RarArchive": "library",
    "OpenFileActivity": "library",
    # R109：外部打开/分享文件统一去向判定（漫画归档 / 小说格式分流，纯逻辑）
    "IncomingFileRoute": "library",
    "ComicCompress": "library",
    "ComicCompressor": "library",
    # R64：章节多选 / 整本全选下载（Mihon 扩展 + 在线书源共用纯逻辑与多选弹窗）
    "ChapterSelect": "library",
    "ChapterSelectDialog": "library",
    # R66：发现页书源变化签名（从在线漫画返回 / 切回发现页时决定是否重建搜漫画与推荐区）
    "DiscoverSourceSignature": "library",
    # R67：发现页搜漫画聚合搜索 + 常用源优先（纯逻辑）
    "DiscoverSearchModel": "library",
    # R121：发现页「我的订阅源」空态/展开文案/chip 滚动纯逻辑
    "DiscoverManageModel": "library",
    # R122：书架/列表封面比例与列宽纯几何口径
    "CoverVisualSpec": "library",
    # 小说模式（v0.13.461）：书架/导入归 library；阅读页与分页视图归 reader
    "NovelShelfActivity": "library",
    "NovelShelfAdapter": "library",
    "NovelImportController": "library",

    # --- source：在线书源、订阅与网络仓储 ---
    "ArticleActivity": "source",
    "ArticleCache": "source",
    "DownloadQueuePersist": "source",
    "SourceEngine": "source",
    # R67：书源小插件（源内 Tab 页 / 插件栅格）与常用书源统计
    "CommonSourceStore": "source",
    "SourcePluginModel": "source",
    "SourcePluginActivity": "source",
    "SourceResolver": "source",
    "SourceRepoCheck": "source",
    "SourceStore": "source",
    "SourceSubs": "source",
    "OnlineActivity": "source",
    "OnlineVisualSpec": "source",
    "OnlineDetailHeaderSpec": "source",
    "OnlineBooks": "source",
    "OnlineUpdateWorker": "source",
    "DownloadQueue": "source",
    "DownloadEnqueuePlan": "source",
    "RssParser": "source",
    "RssSources": "source",
    "OpmlParser": "source",
    "FeedActivity": "source",
    "FeedRepository": "source",
    "Follow": "source",
    "FollowPlan": "source",
    "UpdateWorker": "source",
    "UpdatePredictor": "source",
    "UpdateCalendar": "source",
    "UpdateChecker": "source",
    "UpdateDownloader": "source",
    # R103：更新包下载断点续传/换源判定（纯逻辑）
    "UpdateResumePlan": "source",
    "SyncEngine": "source",
    "WebDav": "source",
    "ProgressSync": "source",
    "ProgressMerge": "source",
    "SubscriptionReport": "source",
    "UpdateFailureMessage": "source",
    "RemoteActivity": "source",
    "RemoteAddActivity": "source",
    "RemoteClient": "source",
    "RemoteSource": "source",
    "NetErrors": "source",
    "ImageHeaders": "source",
    "RhinoJs": "source",

    # --- enhance：画质增强与上色 ---
    "Anime4kGl": "enhance",
    "Anime4kPlan": "enhance",
    "Anime4kShader": "enhance",
    "Anime4kUpscaler": "enhance",
    "EnhanceBackend": "enhance",
    "ColorizeBackend": "enhance",
    "ServerColorizeBackend": "enhance",
    "OfflineEnhance": "enhance",
    "OfflineEnhanceStore": "enhance",
    "OfflineEnhanceWorker": "enhance",
    "SuperRes": "enhance",
    "SuperResBackend": "enhance",
    "SuperResCache": "enhance",
    "SuperResBudget": "enhance",
    "SuperResFilter": "enhance",
    "SuperResRenderer": "enhance",

    # --- mihon：扩展宿主 ---
    "MihonActivity": "mihon",

    # --- translate：翻译管线 ---
    "MangaOcr": "translate",
    "GlossaryActivity": "translate",
    "LangGate": "translate",
    "TranslateKeepAliveService": "translate",
}

# infra：目录前缀（互斥，且与上面的源码前缀不相交）
INFRA_PREFIXES = (
    "app/src/main/cpp/",
    "app/src/main/res/",
    "app/src/main/assets/",
    "app/src/test/",
    "scripts/",
    "tools/",
    ".github/",
    ".githooks/",
    "docs/",
)

# 测试文件显式归属：测试类名不与主类同名时，在这里写死它服务的区域。
# 归类依据是被测对象的职责；跨多个功能域、只钉住一条通用不变量的回归测试归 qa。
TEST_FILE_AREA = {
    "CacheMigrationTest": "core",
    "ZoomTapsTest": "core",
"PagePercentTest": "core",
"PageHapticTest": "core",
"AutoScrollAdvanceTest": "core",
"AutoPageTurnTest": "reader",
"ReaderBackPolicyTest": "reader",
    "ReaderVisualSpecTest": "reader",
"NovelShelfFilterTest": "library",
    # R102：TXT 分章标题容错 + 前言书名/作者提取
    "NovelTxtStructureTest": "library",
    # R106：EPUB 资源路径解析 + EPUB3 目录 nav 挑选纯逻辑
    "EpubStructureTest": "library",
    # R107：EPUB 封面候选挑选 + guide 封面页取图纯逻辑
    "EpubCoverTest": "library",
    # R114：无扩展名 / .bin 小说文件头嗅探纯逻辑
    "NovelSniffTest": "library",
    # R115：DOCX core.xml 元数据 + MOBI EXTH 作者提取纯逻辑
    "NovelMetaTest": "library",
"ProofreadReviewTest": "translate",
"TranslateStepTimingTest": "translate",
"BookOverrideKeysTest": "core",
    "ZhTw2sTest": "core",
    "ZhDictStoreTest": "core",
    # enhance
    "Anime4kUlTest": "enhance",
    "ChromaFilterTest": "enhance",
    "SuperResBudgetTest": "enhance",
    "ColorizeChromaGateTest": "enhance",
    "ColorizeComposeTest": "enhance",
    "ColorizeGeometryTest": "enhance",
    "EnhanceBackendsTest": "enhance",
    "OfflineEnhanceProgressTest": "enhance",
    "PaperWashTest": "enhance",
    # library
    "BackupDownloadQueueTest": "library",
    # v0.13.461 小说模式：备份 novels 字段 / 恢复与缺失计数
    "BackupNovelTest": "library",
    "BackupReadTest": "library",
    "BackupRestoreIndexTest": "library",
    "BackupRestoreSummaryTest": "library",
    "BackupSnapshotKeysTest": "library",
    "BackupSecretsSchemaTest": "library",
    "BackupExportScopeTest": "library",
    "BackupSourceRestoreTest": "library",
    "BackupValuesTest": "library",
    # R101：备份分节省略与 sources 处置口径
    "BackupSectionsTest": "library",
    # R103：备份 novels 嵌套 novelSchema 版本守卫
    "BackupNovelSchemaTest": "library",
    # R64：章节多选 / 整本全选下载纯逻辑单测
    "ChapterSelectTest": "library",
    # R66：发现页书源变化签名 / 引导文案单测
    "DiscoverSourceSignatureTest": "library",
    "DiscoverHintTextTest": "library",
    # R67：聚合搜索 / 常用源优先纯逻辑单测
    "DiscoverSearchModelTest": "library",
    "DiscoverManageModelTest": "library",
    "CoverVisualSpecTest": "library",
    "ComicCacheRobolectricTest": "library",
    "ComicMetaTagsTest": "library",
    "ComicMetaTitleTest": "library",
    "ComicScanTest": "library",
    "PagesSmokeTest": "library",
    "ShelfCacheTest": "library",
    "ShelfEnhancementsTest": "library",
    "ShelfMetaRobolectricTest": "library",
    # R75 / E-01：书架「有更新」独立筛选纯判定（ShelfUpdates）
    "ShelfUpdatesTest": "library",
    # R116：书架筛选空态复位口径 + 多选全选/反选/有效选中集纯逻辑
    "ShelfFilterEmptyTest": "library",
    "ShelfSelectionTest": "library",
    # R76 / C-11：翻页保持缩放快照（ZoomKeep）纯计算
    # R81 / C-12：阅读信息浮层配置模型 + 浮层视图
    "ReaderInfoSettingsTest": "reader",
        "ReaderWindowPolicyTest": "reader",
    "ReaderInfoOverlayTest": "reader",
    "ZoomKeepTest": "reader",
    # R77 / C-06：页面布局维度（单页 / 双页 / 自动）纯判定 + 键迁移
    "PageLayoutTest": "reader",
    "PageLayoutPrefsTest": "reader",
    # R78 / A-10：存储分域口径（配额只算漫画离线副本 / 可清理域集合）
    "StorageDomainsTest": "library",
    # R79 / B-07：元数据节流调度器（并发/间隔/退避/熔断）
    "MetaThrottleTest": "library",
    "MetaThrottlePrefsTest": "library",
    "PrivateShelfFilterTest": "library",
    # v0.13.460 UI P0：书架底部导航装配 + 头图高度/inset 策略（被测对象在 LibraryActivity）
    "ShelfNavHeaderTest": "library",
    # v0.13.462 UI P1：书架卡片进度口径 ShelfCardProgress + 继续阅读文案 ContinueCopy
    # （被测对象在 LibraryAdapter / LibraryActivity）
    "ShelfCardStyleTest": "library",
    # v0.13.461 小说模式：书架/阅读页界面冒烟（Activity 在 library / reader 两个区域）
    "NovelUiSmokeTest": "library",
    # v0.13.474 R9 UI/无障碍：小说书架/阅读页布局触控尺寸、自动填充、文案资源契约
    "NovelUiAccessibilityTest": "library",
    # v0.13.475 R10 小说书架生命周期：冷启动单次加载/返回重载、排序与删除弹窗随销毁关闭
    "NovelShelfLifecycleTest": "library",
    # v0.13.476 R11 文案资源化：共享底栏/引导弹窗/小说书架·卡片·阅读页占位符文案契约
    "NovelStringResourcesTest": "library",
    # v0.13.477 R12 小说封面异步加载：主线程不解码、内存缓存命中/按书移除/onTrimMemory 回收
    "NovelCoverAsyncTest": "library",
    # v0.13.478 R13 漫画阅读页顶/底栏与其余页面触控目标 48dp、阅读页文案资源契约
    "ReaderBarA11yTest": "reader",
    # v0.13.479 R14 小说阅读页文案资源化/设置行读屏合并/书签摘录异步化契约
    "NovelReaderCopyTest": "library",
    # v0.13.480 R15 书架筛选/多选条、收到文件页、网络来源页布局文案资源化契约
    "LibraryLayoutStringsTest": "library",
    # v0.13.481 R16 其余布局（WebDAV 添加页/订阅源/文章页/引导贴士/卡片与页面项）文案资源化契约
    "RemainingLayoutStringsTest": "library",
    # v0.13.482 R17 漫画书架角标/继续阅读文案资源化与角标底板复用契约
    "ShelfBadgeCopyTest": "library",
    # v0.13.485 R20 小说阅读页书签命中纯函数契约（滚动 ±80 字 / 翻页半开区间）
    "NovelReaderBookmarkScrollTest": "reader",
    "NovelTextCharsCounterTest": "reader",
    # R68 / D-09：目录进度条打点与位置换算（纯逻辑）
    "NovelCatalogTest": "reader",
    # v0.14.12 R48 页级书签携带页内偏移比例（C-03）
    "PageBookmarkEntryTest": "reader",
    # v0.14.13 R49 双页页码显示区间（C-07）
    "DualPairLabelTest": "reader",
    "DualPairRestartTest": "reader",
    # R108：双页配对与阅读方向（RTL 默认互换 + 用户交换反转）
    "DualPairDirectionTest": "reader",
    # R110：双页落单页半行补白与阅读起点对齐
    "DualPairLonePadTest": "reader",
    # R111：小说阅读器音量键 / 外接键盘 / DPad 按键行为判定
    "NovelKeyNavTest": "reader",
    # R112：小说翻页模式邻章预读窗口
    "NovelChapterPrefetchTest": "reader",
    # R113：小说翻页模式定时自动翻页判定
    "NovelAutoTurnTest": "reader",
    "SuperResSharpenTest": "reader",
    "ChapterCompletionPolicyTest": "reader",
    "MihonDownloadTest": "mihon",
    # R39：统一书源导入识别/兼容分析
    "SourceImportPlannerTest": "source",
    # R41 / A-05 / B-02：下载图片完整性 + 回执、分级超时与退避重试
    "ImageIntegrityTest": "source",
    "RetryPolicyTest": "source",
    # R42 / A-01 / A-03 / A-06：下载队列暂停继续、仅 Wi-Fi、重试计划持久化
    "DownloadQueueFlowTest": "source",
    # R43 / A-04 / B-01：下载并发限速、代理配置
    "DownloadTuningProxyTest": "source",
    "DownloadKeepAliveTest": "source",
    "RiskControlTest": "source",
    "SingleFlightTest": "source",
    # v0.13.484 R19 阅读页加载性能契约（动画判定缓存无 IO / 预取不挡回收位图 / 封面扩展名）
    "ReaderPageLoadPolishTest": "reader",
    # v0.13.483 R18 翻译链路边界契约（OCR 幂等/日文判定/译文修复/断行禁则）
    "TranslateChainPolishTest": "translate",
    # reader
    "ComicSessionSizeWarmTest": "reader",
    "LoadTokenTest": "reader",
    "PageLoadFeedbackTest": "reader",
    "ReaderDialogsSmokeTest": "reader",
    "ReaderSettingsResetTest": "reader",
    # v0.13.460 UI P0：阅读器顶/底栏系统栏避让纯计算（被测对象在 ReaderActivity）
    "ReaderBarInsetsTest": "reader",
    # source
    # R67：书源插件纯逻辑 / 常用书源统计（Robolectric）
    "SourcePluginModelTest": "source",
    # R118：书源插件请求代际门控 / 增量行切片纯逻辑（纯 JVM）
    "SourcePluginRequestGateTest": "source",
    "CommonSourceStoreTest": "source",
    "OnlineUpdateSummaryTest": "source",
    "OnlineVisualSpecTest": "source",
    "OnlineDetailHeaderSpecTest": "source",
    "RemoteSourceNormalizeTest": "source",
    "RemoteTlsIntegrationTest": "source",
    "SyncEngineFetchTest": "source",
    "SyncEngineTitleResolverTest": "source",
    "SyncEngineTotalTest": "source",
    # translate
    "CloudLlmAssemblyTest": "translate",
    # R80 / D-10：AI 章节总结（纯逻辑 + 独立缓存）
    "ChapterSummaryTest": "translate",
    "ChapterSummaryCacheTest": "translate",
    "CloudLlmProbeTest": "translate",
    "LlmRowRefreshTest": "translate",
    # v0.13.460 UI P0：本地翻译模型弹窗行格式化（状态徽标/尺寸列/无障碍描述）
    "LlmModelRowFormatTest": "translate",
    "MangaOcrCloudOcrGateTest": "translate",
    "MangaOcrMergeTest": "translate",
    "PageTranslatorCacheVariantTest": "translate",
    # core
    "PrefsRobolectricTest": "core",
    # R82 / C-14：首次进书自动快照基线（Prefs.maybeSeedBaseline）
    "BookBaselineTest": "core",
    "SecretEnvelopeTest": "core",
    "UiKitPadBottomTest": "core",
    # v0.13.462 UI P1：空态折叠/描边次级按钮/设置行高与分组标题（被测对象在 UiKit）
    "UiKitStateCardTest": "core",
    "SettingsVisualSpecTest": "core",
    "MenuVisualSpecTest": "core",
    "OptionDialogVisualSpecTest": "core",
    "StatsDialogVisualSpecTest": "core",
    "SyncFormVisualSpecTest": "core",
    "FollowCalendarVisualSpecTest": "core",
    "PageJumpVisualSpecTest": "core",
    "PairingVisualSpecTest": "core",
    "OnlineUpdatePanelSpecTest": "core",
    "ReaderTuneVisualSpecTest": "core",
    "WorkManagerInitTest": "core",
    # qa：跨域回归 / 通用契约
    "SecondRoundRegressionTest": "qa",
    "ThirdRoundRegressionTest": "qa",
    "UserFacingTextStarTest": "qa",
    "SettingsDomainConsistencyTest": "qa",
    "StoreConcurrencyTest": "qa",
}

# infra：仓库根目录文件（精确名）
INFRA_ROOT_FILES = {
    "build.gradle",
    "settings.gradle",
    "gradle.properties",
    "gradlew",
    "gradlew.bat",
    "app/build.gradle",
    "app/proguard-rules.pro",
    "app/lint-baseline.xml",
    "app/src/main/AndroidManifest.xml",
    "README.md",
    "README.en.md",
    "CONTRIBUTING.md",
    "CHANGELOG.md",
    "LICENSE",
    "NOTICE",
    ".gitattributes",
    ".gitignore",
}

# infra：其它前缀（wrapper 目录等）
INFRA_EXTRA_PREFIXES = (
    "gradle/",
)


def _root_name(rel: str) -> Optional[str]:
    """取主包根散文件的文件名（去扩展名、去 Test 后缀）；不在根目录返回 None。"""
    if rel.startswith(DSH_ROOT) and "/" not in rel[len(DSH_ROOT):]:
        base = os.path.basename(rel)
        if base.endswith(".kt"):
            name = base[:-3]
            if name.endswith("Test"):
                name = name[:-4]
            return name
    return None


def classify(rel: str) -> list[str]:
    """返回该路径命中的全部区域 code；正常情况长度为 0 或 1。"""
    hits: list[str] = []

    # 子目录包前缀规则
    for area, prefix in SUBPACKAGE_RULES:
        if rel.startswith(prefix):
            hits.append(area)

    # 主包根散文件
    name = _root_name(rel)
    if name is not None:
        if name in ROOT_FILE_AREA:
            hits.append(ROOT_FILE_AREA[name])
        return hits

    # 测试文件：先查显式归属表；否则按包路径归到对应主区域；测试资源归 infra
    if rel.startswith("app/src/test/"):
        if rel.startswith("app/src/test/resources/"):
            hits.append("infra")
            return hits
        test_name = os.path.basename(rel)[:-3] if rel.endswith(".kt") else os.path.basename(rel)
        if test_name in TEST_FILE_AREA:
            hits.append(TEST_FILE_AREA[test_name])
            return hits
        main_rel = rel.replace("app/src/test/", "app/src/main/", 1)
        hits.extend(classify(main_rel))
        return hits

    # infra 目录前缀
    for prefix in INFRA_PREFIXES + INFRA_EXTRA_PREFIXES:
        if rel.startswith(prefix):
            hits.append("infra")
            return hits

    # infra 根文件
    if rel in INFRA_ROOT_FILES:
        hits.append("infra")
    return hits


# 目录遍历兜底时排除的目录（VCS / 构建产物 / 本地缓存 / 签名密钥）
EXCLUDE_DIRS = {".git", "build", ".gradle", ".kotlin", "keystore", "out", "node_modules"}


def list_tracked_files(root: str) -> list[str]:
    """枚举仓库内需要归类的文件。

    优先用 git 取「已跟踪 + 未跟踪但未被忽略」的文件（纳入并行新增、尚未提交的源码）；
    git 不可用时退回目录遍历，排除构建产物 / VCS / 本地缓存目录。
    """
    try:
        tracked = subprocess.run(
            ["git", "-C", root, "-c", "core.quotePath=false", "ls-files"],
            capture_output=True, text=True, check=True, encoding="utf-8",
        )
        untracked = subprocess.run(
            ["git", "-C", root, "-c", "core.quotePath=false", "ls-files",
             "--others", "--exclude-standard"],
            capture_output=True, text=True, check=True, encoding="utf-8",
        )
        names = {
            line.replace("\\", "/")
            for out in (tracked.stdout, untracked.stdout)
            for line in out.splitlines() if line.strip()
        }
        return sorted(names)
    except (OSError, subprocess.CalledProcessError):
        files: list[str] = []
        for dirpath, dirnames, filenames in os.walk(root):
            dirnames[:] = [d for d in dirnames if d not in EXCLUDE_DIRS]
            for name in filenames:
                full = os.path.join(dirpath, name)
                files.append(os.path.relpath(full, root).replace("\\", "/"))
        return sorted(files)


def main() -> int:
    parser = argparse.ArgumentParser(description="喵阅区域划分校验")
    parser.add_argument("--root", default=None, help="仓库根目录（默认脚本所在仓库根）")
    parser.add_argument("--list", action="store_true", help="按区域列出全部文件")
    args = parser.parse_args()

    if args.root:
        root = os.path.abspath(args.root)
    else:
        # scripts/ 在上一级
        root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))

    if not os.path.isdir(root):
        print(f"[areas] 仓库目录不存在：{root}", file=sys.stderr)
        return 2

    files = list_tracked_files(root)
    by_area: dict[str, list[str]] = {code: [] for code in AREAS}
    missing: list[str] = []
    duplicated: list[tuple[str, list[str]]] = []

    for rel in files:
        hits = classify(rel)
        if len(hits) == 0:
            missing.append(rel)
        elif len(hits) > 1:
            duplicated.append((rel, hits))
        else:
            by_area[hits[0]].append(rel)

    # 规则自洽性：映射值必须是已知区域 code；ROOT_FILE_AREA 里的文件都应真实存在于主包
    bad_values = sorted({v for v in list(ROOT_FILE_AREA.values()) + list(TEST_FILE_AREA.values()) if v not in AREAS})
    expected_root = set(ROOT_FILE_AREA)
    actual_root = set()
    for rel in files:
        n = _root_name(rel)
        if n:
            actual_root.add(n)
    unknown_map = sorted(expected_root - actual_root)

    print(f"[areas] 扫描仓库：{root}")
    print(f"[areas] 跟踪文件总数：{len(files)}")
    for code, (label, desc) in AREAS.items():
        print(f"  {code:<10} {label:<16} {len(by_area[code]):>4} 个文件  — {desc}")

    problems = 0
    if missing:
        problems += 1
        print(f"\n[areas] ✗ 漏归 {len(missing)} 个文件（没有命中任何区域规则）：")
        for rel in missing:
            print(f"  {rel}")
    if duplicated:
        problems += 1
        print(f"\n[areas] ✗ 重归 {len(duplicated)} 个文件（同时命中多个区域规则）：")
        for rel, hits in duplicated:
            print(f"  {rel}  -> {', '.join(hits)}")
    if unknown_map:
        problems += 1
        print(f"\n[areas] ✗ 映射表里有 {len(unknown_map)} 个文件在仓库中不存在（名字写错？）：")
        for rel in unknown_map:
            print(f"  {rel}.kt")
    if bad_values:
        problems += 1
        print(f"\n[areas] ✗ 映射表里出现未知区域 code：{', '.join(bad_values)}")

    if args.list and not problems:
        print("\n[areas] 按区域明细：")
        for code in AREAS:
            print(f"\n  ## {code} {AREAS[code][0]}")
            for rel in sorted(by_area[code]):
                print(f"    {rel}")

    if problems:
        print("\n[areas] 校验未通过：请先补全 `docs/区域划分.md` 与本脚本的规则映射。")
        return 1

    print("\n[areas] OK：0 漏归，0 重归，全部文件恰好归入一个区域。")
    return 0


if __name__ == "__main__":
    sys.exit(main())
