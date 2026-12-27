# 更新日志

本文件记录喵阅面向用户的变更（从 v0.13.343 起）。面向新用户的下载与上手说明见 [Release 说明模板](.github/RELEASE_NOTES.md)。

## [v0.14.9] - 2026-12-27

### 备份凭据排除、schemaVersion 与恢复后内存重载（R45 · A-09）

- 备份导出不再包含凭据类偏好（WebDAV 地址 / 账号 / 口令、彩云 token、云端 LLM 配置与 key、代理密码、私密书架 PIN salt/hash）；恢复时同样跳过，旧备份里的凭据不会覆盖本机值
- 备份文件新增顶层 `schemaVersion`（当前 1）：旧备份缺省按 0 兼容读取，未来格式版本会明确拒绝并提示
- 恢复完成后显式重载书架元数据、幽灵条目、小说内存缓存、代理配置与下载调度，逐项容错
- 新增 `BackupSecretsSchemaTest`（12 项）；详见 `docs/迭代记录_R45_备份凭据排除与schema版本_v0.14.9.md`

## [v0.14.8] - 2026-12-27

### 下载前台保活服务、常驻进度通知与唤醒锁门控（R44）

- 有下载任务在跑时自动抬起 `dataSync` 前台保活服务并展示常驻进度通知（正在下载 / 排队 / 暂停 / 等待 Wi-Fi 条数），点击通知回到应用；队列清空即退出、不残留通知
- 首个任务等待 `startForeground` 就绪门控（最多 10s）后再联网；服务启动失败、Android 13+ 未授通知权限或 ROM 限制时自动降级为进程内继续下载
- 下载期间持 `PARTIAL_WAKE_LOCK`（引用计数，2 小时兜底超时），锁屏 / 退后台不再因 CPU 休眠挂起
- 新增 `DownloadKeepAliveTest`（10 项）；详见 `docs/迭代记录_R44_下载前台保活服务与唤醒锁_v0.14.8.md`

## [v0.14.7] - 2026-12-27

### 下载并发可配、总带宽限速与 HTTP 代理（R43）

- 下载队列「更多」新增并发度（1–10，跨源并行；同源仍串行）与总带宽限速（MiB/s，留空或 0 不限，非法输入保留旧值），设置即时生效；取图按 16 KiB 分片读取并逐片限速，取消可即时中断
- 新增 HTTP 代理设置（host:port、绕过列表、可选用户名/密码，密码加密存储）：支持 `*.local` 等绕过规则；SOCKS5 / PAC 暂不支持并明确提示按直连处理
- 新增 `DownloadTuningProxyTest`（12 项）；详见 `docs/迭代记录_R43_下载并发限速与网络代理_v0.14.7.md`

## [v0.14.6] - 2026-12-27

### 下载队列暂停继续、仅 Wi-Fi 下载与重试计划持久化（R42）

- 下载队列新增「已暂停」「等待 Wi-Fi」状态：可单条暂停/继续、全部暂停/全部继续，队列对话框按状态给出对应操作；重启后暂停的任务仍保持暂停
- 仅 Wi-Fi 下载开关（队列对话框「更多」内）：蜂窝/无网时排队任务转入「等待 Wi-Fi」不发请求，切回 Wi-Fi 自动续跑
- 自动重试次数与下次重试时间戳随任务落盘（退避复用抓取策略），未到时间不调度；取消/重入队后旧协程的迟到结果不会污染新任务
- 新增 `DownloadQueueFlowTest`（12 项）；详见 `docs/迭代记录_R42_下载队列暂停继续与仅WiFi下载_v0.14.6.md`

## [v0.14.5] - 2026-12-27

### 下载图片完整性与退避重试（R41）

- 下载单页落盘前做完整性校验（JPEG/PNG/GIF/WebP/BMP 尾标记 + 头部尺寸），截断图与错误页不再写入离线缓存；原子替换落盘
- 每章落下载回执（URL 摘要 + 字节长度，不存原始地址）：中断重下时复用已完整页，失败只清未确认的半成品
- 抓取客户端按用途分档超时（API / 网页 / 图片），单次请求内有界退避重试（仅 429/5xx 与传输失败；4xx 不重试；POST 仅建连前失败重试；最多 3 次、退避 320ms 起封顶 2s）
- 新增 ImageIntegrityTest（11 项）与 RetryPolicyTest（6 项）；详见 docs/迭代记录_R41_下载图片完整性与退避重试_v0.14.5.md
## [v0.14.4] - 2026-12-27

### 书源导入收尾（R40）

- 补齐 legado/ppcat 平铺源别名映射（`ruleExploreUrl`、`ruleSearchBookUrl`、`ruleFindBookUrl`、`ruleBookCoverUrl`、`ruleBookIntroduce`、`ruleBookLastChapterName`）与 `bookSourceComment`/`bookSourceIcon` 回落
- 在线漫画顶栏常驻「导入」入口；导入弹窗记住最近 5 条成功导入的远程地址，可点击重试；文本超过 20 MB 拒绝导入
- `SourceImportPlannerTest` 增至 8 项；详见 `docs/迭代记录_R40_书源导入收尾_v0.14.4.md`

## [v0.14.3] - 2026-12-27

### 统一书源导入与兼容识别（R39）

- 新增 `SourceImportPlanner`：自动识别喵阅快照/源数组、legado/ppcat 平铺书源、明文源列表、GitHub/Gitee 仓库/直链 URL 与 Mihon 仓库索引；失败给原因与示例；未映射字段/缺核心规则标「仅部分支持」
- `OnlineActivity` 合并为一个「导入书源」弹窗（粘贴/网址/文件/格式说明），导入结果一行 `新增/更新/跳过/不支持`；`SourceStore.addWithReport` 三态统计且内容未变不写盘
- 新增 `SourceImportPlannerTest` 6 项；公开门禁 2689 项全绿

## [v0.14.2] - 2026-12-27

### 云端 OCR 手动总开关（R37）

- 新增 `cloud_ocr_manual_on`（默认关）：配置了 OCR 地址也不自动上传整页，必须显式打开「允许使用云端 OCR 服务」；关闭时一律走本机 ML Kit
- 新增 1 项单测（`MangaOcrCloudOcrGateTest`）；详见 `docs/迭代记录_R37_云端OCR手动总开关_v0.14.2.md`

## [v0.14.1] - 2026-12-27

### 书源备份恢复空列表语义修复（R36）

- `Backup.importJson` 的 `sources` 覆盖新增 `shouldApplySources`：显式 `[]` 允许清空当前书源；非空但全部解析失败时保守跳过，避免脏备份误清空本机书源
- 新增 1 项单测（`BackupSourceRestoreTest`）；详见 `docs/迭代记录_R36_恢复书源快照语义与本地章节恢复_v0.14.1.md`

## [v0.14.0] - 2026-12-27

### 区域无关文本处理与容量格式修复（R35）

- 版本号进入 0.14 线（0.13.x 已累积 500+ 个补丁版本）
- 修复：容量文案、局域网判断、标题归一化、主题标签去重在任何系统语言/区域下结果一致（`Locale.ROOT` / `Locale.US`）
- 修复：下载/图片请求头删除与覆盖改为大小写不敏感，避免 `referer:none` 与源级 `Referer` 大小写不同残留或出现同名重复头
- 新增 3 项单测（`ComicCompressTest` / `ChapterSkipTest` / `ImageHeadersTest`）；详见 `docs/迭代记录_R35_区域无关文本处理与容量格式修复_v0.14.0.md`

## [v0.13.499] - 2026-12-27

### 追更计划时钟回拨防护（R34）

- 修复：系统时钟回拨/脏数据导致追更条目 lastCheckAt 在未来时被间隔判断永久跳过
- 新增 1 项单测（FollowPlanTest）；详见 docs/迭代记录_R34_追更计划时钟回拨防护_v0.13.499.md

## [v0.13.498] - 2026-12-27

### 自然排序比较器传递性修复（R33）

- 修复：数字段相等但一侧还有后缀时比较器误判相等、违反传递性（可能让排序抛异常）的问题
- 新增 1 项单测（`NaturalOrderTest`）；详见 `docs/迭代记录_R33_自然排序比较器传递性修复_v0.13.498.md`

## [v0.13.497] - 2026-12-27

### 动画 WebP 头部解析越界防护（R32）

- 修复：截断的 VP8X chunk 读取标志位时数组越界崩溃；chunk 长度极大时步进整数溢出回绕
- 新增 2 项单测（WebpAnimTest）；详见 docs/迭代记录_R32_动画WebP头部解析越界防护_v0.13.497.md

## [v0.13.496] - 2026-12-27

### 源订阅检查时钟回拨与条漫抽样上限防护（R31）

- 修复：系统时钟回拨导致源订阅更新检查被长期跳过（时钟早于上次记录时视为旧记录失效）
- 修复：条漫自动识别传入非正抽样页数时不再抛异常（按样本不足处理）
- 优化：订阅失败原因清理复用预编译空白正则
- 新增 2 项单测（`SourceRepoCheckTest` / `WebtoonDetectorTest`）；详见 `docs/迭代记录_R31_源订阅检查时钟回拨与条漫抽样上限防护_v0.13.496.md`

## [v0.13.495] - 2026-12-27

### 热度统计归一化地区无关与权重保护（R30）

- 修复：书名热度归一化小写固定 Locale.ROOT，避免土耳其等区域把 I 转成 ı 后同一本书分成两条热度；预编译空白正则
- 修复：热度累加忽略 0/负权重，避免异常调用减掉已有热度
- 新增 1 项单测（`HotStatsTest`）；详见 `docs/迭代记录_R30_热度统计归一化地区无关与权重保护_v0.13.495.md`

## [v0.13.494] - 2026-12-27

### KeyedLimiter 锁表回收与并发上限健壮性（R29）

- 修复：同源串行执行器在使用后回收空闲 key 的锁条目，避免长期运行锁表无限增长
- 修复：并发上限传入 0 或负数时不再永久挂起（至少允许 1 个并行）
- 新增 2 项单测（`KeyedLimiterTest`）；详见 `docs/迭代记录_R29_KeyedLimiter锁表回收与并发上限健壮性_v0.13.494.md`

## [v0.13.493] - 2026-12-27

### 字节文案地区无关与搜索高亮下标修正（R28）

- 修复：字节数 MB 文案固定使用点号小数，不再随系统区域显示为逗号
- 修复：书架搜索高亮改为直接在原文忽略大小写查找，修复小写后变长字符（如 İ）导致的高亮错位
- 新增 2 项单测（\FmtTest\ / \SearchHighlightTest\）；详见 \docs/迭代记录_R28_字节文案地区无关与搜索高亮下标修正_v0.13.493.md\

## [v0.13.492] - 2026-12-27

### 文章缓存写失败返回与清理计数修正（R27）

- 修复：文章缓存写盘失败时不再谎报「新写入」，调用方不会误以为正文已离线缓存
- 修复：空 guid 不再落到 \md5("")\ 文件读取；过期清理只处理普通文件并按实际删除成功计数
- 新增 2 项单测（\ArticleCacheTest\）；详见 \docs/迭代记录_R27_文章缓存写失败返回与清理计数修正_v0.13.492.md\

## [v0.13.491] - 2026-12-27

### 自动备份命名线程安全与保留边界（R26）

- 修复：自动备份文件名的格式化/解析不再共享非线程安全的 SimpleDateFormat，并发调用不串值
- 修复：自动备份时间戳解析改为严格规范格式（拒绝 \20261399\ 等越界/非规范文件名），保留策略 \keep=0\ 时也不会把目录内的外来文件列入清理
- 新增 3 项单测（\AutoBackupTest\）；详见 \docs/迭代记录_R26_自动备份命名线程安全与保留边界_v0.13.491.md\

## [v0.13.490] - 2026-12-27

### Mihon 对话框收尾与临时下载残留清理（R25）

- 修复：Mihon 导入扩展/搜索/打开详情加载框在异常或协程取消时也会正确关闭，不再遗留弹窗
- 修复：Mihon 章下载被取消或失败时清理残留的 .tmp 临时目录，不占缓存空间
- 新增 1 项单测（\MihonDownloadTest\ 新页替换清理旧多余页，共 5 项）；详见 \docs/迭代记录_R25_Mihon对话框收尾与临时下载残留清理_v0.13.490.md\

## [v0.13.489] - 2026-12-26

### 在线封面并发去重与回收位图防护（R24）

- 优化：同一封面 URL 的并发请求合并为一次下载与解码（列表快速滚动不再重复请求）
- 修复：在线封面缓存命中/解码结果过滤已回收位图，避免把坏图交给列表控件
- 新增 4 项单测（\SingleFlightTest\）；详见 \docs/迭代记录_R24_在线封面并发去重与回收位图防护_v0.13.489.md\

## [v0.13.488] - 2026-12-26

### Mihon 章下载临时目录原子替换（R23）

- 修复：下载 Mihon 章节前不再先删旧目录——改为先写临时目录，全部成功后再替换；下载失败不再把之前已下好的章节删空
- 优化：下载页文件名固定 \Locale.US\，不再受系统数字区域影响
- 新增 4 项单测（\MihonDownloadTest\）；详见 \docs/迭代记录_R23_Mihon章下载临时目录原子替换_v0.13.488.md\

## [v0.13.487] - 2026-12-26

### 译文渲染画笔复用与术语表去重（R22）

- 优化：译文覆盖渲染整页复用一套 Paint / Typeface / 临时矩形，不再每个气泡重复分配与查找字体
- 修复：术语表保存与编辑区收集遇到重复日文条目时统一以最后一行为准，不再出现「落盘第一条、生效第二条」的不一致
- 新增 2 项单测（\TranslateGlossaryTest\ 重复条目去重）；详见 \docs/迭代记录_R22_译文渲染画笔复用与术语表去重_v0.13.487.md\

## [v0.13.486] - 2026-12-26

### 小说滚动增量字数与导入规范页号（R21）

- 优化：小说滚动进度字数改为增量计数（\NovelText.CharsCounter\），每帧只续扫新增部分，不再从章首扫描整章；换章/回退/占位符与代理对边界自动全量重算，结果与旧算法逐点一致
- 优化：小说滚动拖动中不再每帧重置保存防抖计时器（抬手与翻页仍保存，退出强制落盘）
- 修复：外部译文 manifest 导入只接受规范十进制页号，拒绝 \ 3\、\+3\ 等易与规范键冲突的写法
- 新增 6 项单测（\NovelTextCharsCounterTest\ 5 项 + \ManifestIoTest\ 规范页号 1 项）；详见 \docs/迭代记录_R21_小说滚动增量字数与导入规范页号_v0.13.486.md\

## [v0.13.485] - 2026-12-26

### 小说阅读页滚动性能修复（R20）

- 优化：滚动时不再每帧重复同步两次阅读位置（此前「查当前书签」又触发一遍 `trackScrollPosition`），书签命中抽成纯函数，翻页/滚动容差口径不变
- 优化：书签图标状态未变化时不再每帧重复 `setImageResource`
- 新增 3 项单测（`NovelReaderBookmarkScrollTest`）；详见 `docs/迭代记录_R20_小说阅读页滚动性能修复_v0.13.485.md`
## [v0.13.484] - 2026-12-26

### 阅读页加载性能修复（R19）

- 优化：阅读页首次绑定不再在主线程探测「动画 WebP」（此前要读 64KB 文件头、RAR 甚至整页读），改为后台探测写缓存后重入；已缓存页/已知页维持原有快路径
- 修复：预取时缓存里若该页位图已被回收，不再误判为已缓存而永久跳过预取
- 优化：封面扩展名判定集合提成常量，导入扫描/侧车封面查找不再逐文件新建 Set
- 新增 3 项单测（`ReaderPageLoadPolishTest`）；详见 `docs/迭代记录_R19_阅读页加载性能修复_v0.13.484.md`
## [v0.13.483] - 2026-12-26

### 翻译链路边界修复（R18）

- 修复：OCR 规范化对「末尾句读之间夹空白」（如 `これ、 、`）再次调用还会再剥一颗的问题，恢复 `clean` 幂等
- 修复：日文判定把间隔号 ・ 误算作假名，中文译名「伍德・斯塔克」等短句被误判为日文再送翻译
- 修复：译文质量闸门对「`/no_think` 后还挂装饰符」及「开关粘着汉字（`译/no_think文`）」的残留漏判；修复现改为两轮无损剥离
- 修复：中文断行在标点/开括号旁有空格时会断出「行首逗号」「行尾开括号」，现禁则优先于空格
- 优化：翻译句子缓存冷启动的读文件 + JSON 解析移出缓存锁，避免并发翻译首句互相阻塞；云端通道任一端点成功即清旧错误提示
- 新增 5 项单测（`TranslateChainPolishTest`）；详见 `docs/迭代记录_R18_翻译链路边界修复_v0.13.483.md`
## [v0.13.482] - 2026-12-26

### 漫画书架角标文案与底板复用（R17）

- 调整：漫画书架卡片角标「已读」「12/40」「✓ 已选」「未选」与继续阅读横幅「阅读日期 …」、空记录提示统一迁入 `strings.xml`（`shelf_*`）
- 优化：书架角标换色不再每次 `new GradientDrawable` —— 新增静态圆角底板 `bg_shelf_badge.xml`（圆角沿用 `radius_tag`，外观不变），换色只改 `backgroundTintList`，同色直接跳过，滚动回收复用更省分配
- 新增 2 项 Robolectric 单测（`ShelfBadgeCopyTest`）；详见 `docs/迭代记录_R17_漫画书架角标文案与底板复用_v0.13.482.md`
## [v0.13.481] - 2026-12-26

### 其余布局文案资源化收尾（R16）

- 调整：WebDAV 添加页 20 处文案（添加来源标题、协议分段、表单项名与选填/必填/留空提示、名称与密码输入提示、地址说明、连接成功/重新测试、三条排错提示、保存并浏览、仅本机保存说明）迁入 `strings.xml`（`remote_add_*`），排错提示保留三行排版
- 调整：订阅源页（返回/刷新/更多操作/搜索提示）4 处、文章页（返回/在浏览器打开）2 处、引导贴士 1 处、漫画卡片「私密」描述与页面加载失败占位 2 处迁入字符串资源（`feed_*` / `article_*` / `onboarding_tip` / `comic_private` / `page_load_failed_retry`）
- 至此布局 XML 中的中文硬编码文案已清零
- 新增 3 项 Robolectric 布局文案契约单测（`RemainingLayoutStringsTest`）；详见 `docs/迭代记录_R16_其余布局文案资源化收尾_v0.13.481.md`
## [v0.13.480] - 2026-12-26

### 书架与辅助页面布局文案资源化（R15）

- 调整：书架筛选标签（全部/最近/未读/私密）、搜索/排序/书源按钮读屏描述、搜索框提示与清空描述、多选操作条（已选 0/全选/启用/禁用/锁定/删除/刮削/取消多选）共 18 处文案迁入 `strings.xml`（`library_*`），搜索提示的引号与双空格原样保留
- 调整：收到文件页（标题/处理中/取消/收进书架）4 处、网络来源页（返回/标题/添加服务器/刷新/上一级/名称）6 处硬编码文案迁入字符串资源（`open_file_*` / `remote_*`）
- 新增 3 项 Robolectric 布局文案契约单测（`LibraryLayoutStringsTest`）；详见 `docs/迭代记录_R15_书架与辅助页面布局文案资源化_v0.13.480.md`
## [v0.13.479] - 2026-12-26

### 小说阅读页文案资源化与书签摘录异步化（R14）

- 修复：添加书签在章节未缓存时会在主线程同步读整章（大章卡顿）；翻页「正在载入…」/失败占位页期间还会把占位文案写成书签摘录 —— 改为 LRU 命中直接截取、未命中走异步读章后再落书签，读失败用章节标题兜底，连点不会重复添加
- 修复：滚动模式恢复书签/章内偏移时若正文 layout 迟迟未就绪会无限 post 刷主线程 —— 重试上限 30 次；页面销毁后挂起的 post 不再触碰视图
- 调整：小说阅读页目录/书签/阅读设置弹窗、7 项设置名与取值单位、背景与翻页方式选项、边界与操作反馈共 34 条文案迁入 `strings.xml`（`novel_reader_*`）
- 无障碍：阅读设置每一行合并为单个读屏焦点，一次读出「项名，当前值」，行高保持 52dp
- 新增 4 项 Robolectric 单测（`NovelReaderCopyTest`）；详见 `docs/迭代记录_R14_小说阅读页文案资源化与书签摘录异步化_v0.13.479.md`
## [v0.13.478] - 2026-12-26

### 漫画阅读器工具栏与全局 44dp 图标按钮无障碍（R13）

- 修复：漫画阅读器顶栏 3 个核心按钮（返回/翻译本页/设置）只有 44dp，低于 48dp 触控下限 —— 统一 48dp；底栏 3 个高频切换 chip（右→左/整页/翻页）高度仅 32dp —— 提到 48dp，与同排目录/自动/书签一致
- 修复：文章页「在浏览器打开」、网络来源页「添加/刷新/上一级」、WebDAV 添加页协议分段与「显示密码」仍是 44dp —— 全部补到 48dp；网络来源页右侧依次锚定的刷新/上一级按钮右边距同步 +4dp，避免变宽后叠压
- 调整：漫画阅读页布局里的固定文案（1/1、右→左、整页、翻页、目录、自动、书签）与 6 处无障碍朗读描述统一迁入 `strings.xml`（10 条 `reader_*` 资源）
- 新增 3 项 Robolectric UI 契约单测（`ReaderBarA11yTest`）；详见 `docs/迭代记录_R13_漫画阅读器工具栏无障碍_v0.13.478.md`
## [v0.13.477] - 2026-12-26

### 小说封面异步解码与内存回收（R12）

- 优化：小说书架每张带封面的卡片此前在 `onBindViewHolder` 主线程做两次 `decodeFile`（读尺寸 + 完整 PNG 解码），滚动/首屏易掉帧 —— 改为单线程后台队列解码 + 主线程回贴，内存缓存命中走同步快路径，并用 bind token 防止列表复用串图
- 修复：`App.onTrimMemory`（UI 隐藏/内存吃紧）只清了漫画封面与在线封面，漏了小说封面 16 MB 内存 LRU —— 补上 `NovelCoverLoader.clearMemory()`（只清内存不动磁盘）
- 优化：`NovelCoverLoader` 新增只查内存的 `cached()`（校验回收状态并移除坏项）；封面解码改用 RGB_565（不透明 PNG 内存减半）
- 优化：小说卡片进度/已读角标圆角底色改为静态 `bg_badge_pill.xml`，不再每次 bind 都 new `GradientDrawable`
- 新增 2 项 Robolectric 封面异步/内存回收单测（`NovelCoverAsyncTest`）；详见 `docs/迭代记录_R12_小说封面异步解码_v0.13.477.md`
## [v0.13.476] - 2026-12-26

### 共享底栏 / 引导弹窗 / 小说页面动态文案资源化（R11）

- 调整：共享底部导航 5 个标签（书架/发现/缓存/设置/小说）与首次引导弹窗 9 处标题/步骤文案从布局硬编码改为 `strings.xml` 资源（消除 lint HardcodedText）
- 调整：小说书架副标题、空态搜索/筛选提示、批量条「已选 N 本」、排序弹窗标题与选项、删除确认弹窗与反馈、已删除提示全部改为占位符资源（R9/R10 遗留动态文案）
- 调整：小说卡片「未命名小说」「N 章 · X 字 · 作者」「已读」「N%」与小说阅读页「x/y 页」「书名 · 第 x/N 章 · y%」改为 `getString` 格式化资源（`%%` 转义字面百分号）
- 新增 5 项 Robolectric 文案契约单测（`NovelStringResourcesTest`）；详见 `docs/迭代记录_R11_共享底栏与引导弹窗文案资源化_v0.13.476.md`
## [v0.13.475] - 2026-12-26

### 小说书架生命周期与并发加载（R10）

- 修复：进入小说书架时 `onCreate` 与首次 `onResume` 各加载一次索引/进度/打开时间（同一份 IO 读两遍、列表刷两遍）—— 首次 `onResume` 跳过，从阅读页返回仍刷新
- 修复：导入、删除、返回等多路同时 `reload()` 时，先发起的后台 IO 若晚返回会把新列表/新进度覆盖回旧数据 —— 新增请求序号，只采纳最新一次回包
- 修复：排序弹窗与批量删除确认弹窗未随页面销毁关闭（旋转/返回可能 `WindowLeaked`，重复点排序会叠窗）—— 统一持有引用、弹前先关旧窗、`onDestroy` 兜底关闭
- 新增 3 项 Robolectric 生命周期单测（`NovelShelfLifecycleTest`）；详见 `docs/迭代记录_R10_小说书架生命周期_v0.13.475.md`
## [v0.13.474] - 2026-12-26

### 小说书架 / 阅读页无障碍与文案资源（R9）

- 修复：小说书架搜索框未声明关闭系统自动填充（自动填充浮层会遮挡输入），且高度 44dp 低于 48dp 触控下限；布局写了 `imeOptions=actionSearch` 但未接监听，按键盘搜索键既不刷新也不收键盘 —— 关闭 autofill、补齐 48dp 高度，接入搜索键（刷新过滤 + 隐藏输入法 + 清焦点）
- 修复：小说阅读页底栏「阅读设置」按钮 44×44dp、书架空态「导入小说」按钮高 44dp，均低于无障碍 48dp 触控下限 —— 统一改为 `touch_min`（48dp）
- 修复：小说卡片角标字号写死 10sp，低于设计 token 最小字号 11sp（lint SmallSp）—— 改为 `@dimen/text_micro`（11sp）
- 调整：小说书架/小说卡片/小说阅读页布局 16 处硬编码中文文案与 `contentDescription` 统一迁入 `strings.xml`（15 条 `novel_*` 资源）；共享底部导航根布局加 `baselineAligned="false"`（lint DisableBaselineAlignment）
- 新增 5 项 Robolectric UI 契约单测（`NovelUiAccessibilityTest`）；详见 `docs/迭代记录_R9_小说书架与阅读页无障碍_v0.13.474.md`
## [v0.13.473] - 2026-12-26

### 小说阅读页收尾（R8）

- 修复：翻页模式某章读取失败显示「点按重试」占位时，改字号/切背景或直接退出会把保存的章内偏移冲成 0（重试成功后也回不到原位置）—— 失败占位不再参与位置同步，失败/加载状态口径统一
- 修复：滚动模式通过目录/书签/上次进度跳入章中位置，若该章还在异步读取，首次进入或加载完成前退出会丢失章内偏移（只停在章首）—— 记录待恢复偏移的时机提前、就绪才消费，加载完成前退出也保留目标偏移
- 修复：翻页模式跳到还没缓存的章节时，顶部「第 x/N 章 · y%」与进度条要等整章异步读完才更新（读章慢的大书或读取失败时一直显示上一章）—— 跳章/重试时立即刷新为目标章
- 修复：目录、书签、字号/行距等弹窗在旋转或返回导致阅读页销毁时未关闭（`WindowLeaked`）—— 阅读页所有弹窗统一持有并在 `onDestroy` 关闭
- 新增 4 项 UI 单测（`NovelUiSmokeTest`）；详见 `docs/迭代记录_R8_小说阅读页收尾_v0.13.473.md`

## [v0.13.472] - 2026-12-26

### 小说存储 / 导入稳健性（R7）

- 修复：`meta/<id>.toc.json` 被删或写坏后，书还在书架但点开阅读页直接提示「目录为空或文件已损坏」并退出 —— 新增 `NovelStore.rebuildToc`，阅读页在 IO 线程用私有副本整本重解析自愈重建目录（非 TXT 顺带回填章节缓存），只有重建失败才提示重新导入
- 修复：同一本书换 SAF 入口/复制后重复入库（此前只按来源 URI 去重）—— 导入时补内容指纹（大小 + 头/尾各 32KB 的 MD5，且仅与同大小同格式的书比对），命中按「已存在」处理并清理副本；控制器把指纹重复、同批重复 URI 计入「已存在」而非失败清单
- 修复：导入中途离开页面（协程取消）被包装成「文件已损坏」且后台继续跑完整批 —— 导入器与控制器对 `CancellationException` 原样放行，并照旧清理临时文件/副本
- 修复：删除书籍后封面内存缓存未按 id 失效，同 URI 重导后短窗口可能错显旧封面 —— 新增 `NovelCoverLoader.remove(id)` 并在 `NovelStore.remove` 调用
- 修复：索引读-改-写无互斥，备份恢复与导入/删除并发时可能丢条目 —— 索引写操作统一加锁，新增 `NovelStore.merge` 供备份恢复原子合并
- 修复：批量导入时在主线程逐本查询 SAF 显示名造成卡顿 —— 显示名查询与索引读取一起移到 IO 线程
- 新增 7 项单测（`NovelStoreImporterRobolectricTest` 6 项 + `NovelUiSmokeTest` 1 项）；详见 `docs/迭代记录_R7_小说存储导入稳健性_v0.13.472.md`

## [v0.13.471] - 2026-12-26

### 小说解析与导入稳健性（R6）

- 修复：EPUB2 / FB2 / DOCX 的 XML/XHTML 一律按 UTF-8 解码，声明为 GBK、windows-1251 等编码的旧书书名、作者、目录与正文乱码 —— 新增 `NovelXml.decode`，按 BOM → XML 声明 `encoding` → UTF-8 依次解码，覆盖 container / OPF / NCX / nav / 章节 XHTML 及 FB2、DOCX 正文
- 修复：无 BOM 的 UTF-16 TXT 被当成 UTF-8/GB18030 解码成乱码 —— 新增隔字节 `0x00` 启发式并校验解码结果（`ENC_UTF16LE_NOBOM` / `ENC_UTF16BE_NOBOM`，不跳过开头字节），BOM 版本行为不变
- 修复：EPUB spine 中 `linear="no"` 的封面/扉页被当成正文第一章 —— 跳过辅助条目；整本 spine 全标 no 时退回全收避免空书
- 修复：TXT 连续标题、DOCX 相邻标题会产出空章节（点开空白）—— 无正文的章节不再收录，整本没有可读内容时按空文件报错
- 修复：ZIP 条目名不看通用标志位 bit 11，未置位的 CP437 文件名解码错乱导致按名查找失败 —— 置位按 UTF-8，未置位先试严格 UTF-8（兼容不置位却写 UTF-8 的打包器），不合法再按 CP437
- 修复：ZIP 不校验 CRC32，存储/解压后的坏条目会被当正常正文返回 —— 读取后必对中央目录 CRC32，不符抛 `IOException`（EPUB 章节即报文件损坏，不再读入坏文本）
- 新增 8 项单测（`NovelParsersTest`）；详见 `docs/迭代记录_R6_小说解析稳健性_v0.13.471.md`
## [v0.13.470] - 2026-12-26

### 小说阅读体验维度源码审查（R5）

- 修复：MOBI/AZW3/PRC/AZW 导入被误拒（导入器只采样文件头 64 字节，而 `BOOKMOBI` 魔数位于偏移 60–67、`isMobiHead` 要求 ≥68 字节）—— 文件头采样提升到 256 字节（`NovelImporter.HEAD_SAMPLE_BYTES`）
- 修复：MOBI 正文/书名编码只认 UTF-8，`textEncoding` 为 936(GBK)/932/950/949/1251 等时乱码 —— 按 `textEncoding` 映射常见编码（新增 `MobiNovelParser.charsetForEncoding`），书名与正文共用
- 修复：EPUB 某章条目解压失败被静默跳过导致缺章且无提示 —— 条目存在但读取失败改抛「EPUB 已加密或文件损坏，暂不支持」（manifest 有而 zip 里没有的条目仍跳过）
- 修复：滚动/翻页进度与拖进度条口径混用（原始文本下标 ↔ 去空白字数）导致章末进度到不了 100%、恢复/跳转落点偏前 —— `NovelText.charsBefore` / `rawOffsetForChars` 互逆换算；`trackScrollPosition` 上限改用正文长度；`percentNow` 按已读字数折算；`seekToPercent` 缓存命中当场换算、未命中先异步取章正文再跳（`seekToken` 防旧回调覆盖）
- 修复：阅读设置每选一项就再叠一层新弹窗（下层显示旧值、返回要连关多层）；段距默认 10dp 不在选项列表里导致高亮错位 —— 重建前先关旧弹窗、销毁时清理；`PARA_GAP_OPTIONS` 补入 10
- 修复：长按音量键翻页时系统重复事件每来一次翻一页 —— 仅首次按下（`repeatCount == 0`）翻页，重复事件仍消费
- 新增 9 项单测（`NovelParsersTest` 5 / `NovelStoreImporterRobolectricTest` 1 / `NovelUiSmokeTest` 3）；详见 `docs/迭代记录_R5_小说阅读体验_v0.13.470.md`
## [v0.13.469] - 2026-12-26

### 阅读体验维度源码审查（R2）

- 修复：连续滚动跨章后（窗口模式），章末过渡卡 / 音量键「下一章」仍从入口章算，会原地跳回第 2 章；现在跳章、预取、点击/音量键翻页的章末判定统一按视口所在章（`ChapterNav.viewportIndex` / `pageTotal` 纯函数 + 单测）
- 修复：阅读中切换「分辨率」档位不生效（解码目标尺寸在 `PageLoader` 构造时冻结、`applyReaderSettings` 无分辨率分支）—— 现在换档立即重算目标尺寸并清空正式/预览两级缓存
- 修复：保存当前页一律命名 `.jpg` + `image/jpeg`，PNG/WebP/GIF 原始页在图库/分享时按 JPEG 解码失败；现在按文件头嗅探真实格式（PDF 仍 jpg），写相册失败时清理 `IS_PENDING` 占位行
- 修复：开/关自动裁边、`onTrimMemory`/翻章/换档清理时只清了正式缓存、低清预览池残留旧图（滚动途中先闪未裁边旧缩略图）
- 修复：开了「本书单独设置」的书重开时首轮应用早于作用域切换，连续滚动/方向/适配不生效；作用域切到本书后再应用一次
- 修复：恢复默认阅读设置的书级清理清单漏 `seamless` / `fitnocrop`（重新开启本书覆盖会读回旧值）
- 修复：`PageLoader.get/decodeStored/decodeAnimated` 补下标越界守卫（与 OCR/预览/预取同口径）
- 新增 10 项单测；门禁 2576 项全绿 + lint 基线外 0 error；详见 `docs/迭代记录_R2_阅读体验_v0.13.469.md`

## [v0.13.467] - 2026-12-23

### 引用式离线条目修复（refPath）

- 修复：引用式离线条目（零拷贝引用 / 本机扫描目录引用）读出后 `refPath` 为空、且每次写索引都会把它从 `index.json` 抹掉 —— 书架显示 0 B、点开必然失败，升级后之前导入的引用式副本全部打不开；现在 `ComicCache.list()` 读回 `refPath`、`saveIndex()` 落盘 `refPath`（备份恢复同样保住）
- 调整：缓存页把「压缩离线副本（转 WebP）」挪到「漫画离线缓存」分组第一行，进页即可看到省空间入口
- 新增 3 项单测（`refPath` 索引往返；旧版 `index.json` 读回且重写后保留；扫描目录引用登记后再写入仍为引用态）；门禁 2566 项全绿 + lint 基线外 0 error；详见 `docs/迭代记录_引用式条目_v0.13.467.md`

## [v0.13.466] - 2026-12-22

### 功能维度源码审查（R1）

- 修复：批量删除离线副本、缓存页删单本、书架体检「转为收藏 / 直接移除」这三条路径没走 `removeFor` 的元数据迁移 —— 本地文件夹里的书缓存后，用户打的合集 / 标签 / 置顶 / 重命名存在副本 key 下，删副本后书回到扫描态（key 变回 SAF documentId），这些信息就成了孤儿（分组、标签消失）；现在与书架单本删副本同口径，自动搬回
- 修复：后台存储对账（零字节自愈 / 宽口径字节核对）回写时用算账时的旧索引快照整表覆盖，与用户删书 / 导入并发时可能把已删条目写回（复活）或抹掉刚导入的条目；现在在索引锁内重读一遍，只按 id 改字节数
- 新增 2 项单测（`removeFor` 迁移合集/标签；`applyByteFixes` 只改现存条目、不复活不抹掉）；门禁 2563 项全绿 + lint 基线外 0 error；详见 `docs/迭代记录_R1_功能维度_v0.13.466.md`

## [v0.13.465] - 2026-12-22

### 翻译与模型链路源码审查（R4）

- 修复：模型下载在「字节已写完、校验/改名途中被杀」后会永久卡在 HTTP 416（旧实现不删 `.part`，每次重试都拿越界 Range 再撞 416，提示还说"会从头下载"）；现在完整 `.part` 先校验直接就位，真 416 清掉残片并如实告知，其它非 2xx 的「是否保留进度」也按磁盘真实状态显示
- 修复：`prepare()` 切换模型时没先释放旧模型 —— native 加载是幂等的不会换模型，却把「已加载模型 id」记成新的（显示新模型就绪、实际仍跑旧模型）；现在换模型前先释放旧句柄
- 修复：手动改译文 / 整表回写与整章翻译并行时可能互相覆盖（`TranslateStore.updateTranslation` / `saveAll` 未同步）；现在与 `savePage` 共用同一把锁
- 云端「测试连接」补充 HTTP 402（账户余额不足/欠费）提示，不再误导去改端点地址与模型名
- 新增 5 项单测（本地裸 HTTP 服务覆盖 416 清理与重试、完整 `.part` 直接就位与哈希不符不就位、换模型先释放判定、402 文案）；门禁 2561 项全绿 + lint 基线外 0 error；详见 `docs/迭代记录_R4_翻译与模型链路_v0.13.465.md`

## [v0.13.464] - 2026-12-22

### UI 专项 P2 + MuMu 走查修复

- 修复：小说左右翻页模式正文一直是黑色，夜间 / 夜间背景档下黑压黑几乎不可读（`NovelPaging` 把文字颜色写死、`NovelPageView` 没用当前配色）；现在跟随背景配色
- 修复：只读到第 1 页的书（`lastPage=0`）书架卡片不画进度条，但顶部继续阅读横幅已显示百分比；现在打开过的书都会显示细进度条
- 日间主题校对：弱化文字（行值 / 副标题 / 空态说明）颜色从 `#9C9490` 加深到 `#6E655F`，对页面底 2.79:1 → 5.33:1（达到正文 4.5:1）；夜间不变
- 书架角标与搜索高亮色从代码硬编码收口到颜色资源（多选已选 / 未选、进行中、已读、搜索命中），已读角标保持 ok 色相压深以保证白字对比度
- 补做 MuMu 实机走查（v0.13.462 / v0.13.463 的未验证项）：书架 / 设置 / 阅读器 / 小说书架 / 小说阅读滚动与翻页 / 导入与删除均走查并留截图（`docs/screenshots/v0.13.462`~`v0.13.464`）
- 新增 2 项单测；门禁 2556 项全绿 + lint 基线外 0 error；详见 `docs/迭代记录_UI_P2_v0.13.464.md`

## [v0.13.463] - 2026-12-22

### 小说模式 N3（大文件与内存 / 异常兜底）

- 修复：整本没有换行的超大 TXT（网络抓取常见）解析时内存会一路涨到文件大小、可能 OOM；现在单行累积上限 1 MB（与阅读时 1 MB 截断口径一致），后面的章节照常分章
- 修复：章节读取失败（副本丢失 / IO 异常 / 缓存回填失败）以前会被当成「本章没有可读文本」并写进缓存、永不重试；现在显示「本章读取失败，点按重试」，重试成功后正常显示
- 小说阅读页章节改为后台线程读取：滚动模式不再在主线程读章 / 重解析整本（打开大书、缓存被清后不再卡顿 / ANR）；加载中显示「正在载入…」，失败可点按（翻页模式点屏幕中间）重试
- 非 TXT 章节缓存缺失时整本回填加按书加锁（多章同时请求只回填一次）；导入时任一章节缓存写入失败会明确报「无法写入小说存储空间」
- 翻页模式等首次布局的重试加上限，避免视图拿不到尺寸时无限重试
- 新增 7 项单测（超长行 / 读章失败态 / 缓存不可写回填失败 / ~4MB 大文件导入 / 滚动与翻页失败重试）；门禁 2554 项全绿 + lint 基线外 0 error；MuMu 本轮未验证，详见 `docs/迭代记录_小说模式_N3_v0.13.463.md`

## [v0.13.462] - 2026-12-22

### UI 专项 P1（信息层级与 token 收口）

- 书架卡片：封面圆角 8 → 12dp（token `radius_cover`）；书名 14sp 单行省略（原 13sp 两行会把同排卡片撑得高低不齐）；右下角标 11sp + 6dp 圆角（token `radius_tag`）；读过的书在书名下多一条 2dp 细进度条（未读 / 多选态隐藏）
- 继续阅读横幅：去掉「进度 xx%」胶囊，页码行合并为「上次读到 第 12 / 40 页 · 30%」，日期降为 12sp 副行；进度口径与卡片进度条统一（读完第 1 页不再显示「进度 0%」）
- 空态：说明超过 2 行时收口并给「了解更多 / 收起」展开（触控 48dp）；「看示例漫画」次级动作由文字链接改为描边按钮；空书架首屏只留一行「怎么开始」，翻译模型 / 云端配置说明收进展开区
- 修复：空态主按钮从 2026-12-19 起消失（`stateCard` 的 `onAction` 被新参数挤走，12 处尾随 lambda 调用静默绑到 `onSecondary`）—— 书架 / 发现流 / 在线书源 / 网络来源的空态按钮恢复显示，并补回归测试
- 设置页：行高分档 56dp（单行）/ 64dp（带副标题），组间距 10 → 12dp；分组标题改用主文字色（日间对比度约 2.8:1 → 13:1）
- 阅读器：底栏动作按钮 48×48dp + 24dp 图标 + 11sp 标签；底栏页码与浮层页码统一到 12sp token + `spacing_12/4` 内边距
- 新增 `ShelfCardStyleTest` / `UiKitStateCardTest` 共 17 项单测；门禁 2547 项全绿 + lint 基线外 0 error；本轮 MuMu 未验证（实例未启动），详见 `docs/迭代记录_UI_P1_v0.13.462.md`

## [v0.13.461] - 2026-12-22

### 小说模式（N1 数据层 + N2 书架与阅读页）

- 新增独立「小说」书架（底栏第 5 项）：支持导入 TXT / EPUB / FB2 / FB2.ZIP / DOCX / MOBI / AZW3（旧版 `.doc` 提示另存 `.docx`）；3:4 封面网格、搜索书名/作者、排序、空态、多选批量删除、导入失败清单（可复制）
- 新增独立小说阅读页：上下滚动 / 左右翻页两种模式；字号、行距、段距、页边距、4 档背景（含跟随日夜）、翻页方式、音量键翻页；目录跳章；书签增删与跳转；进度按「章节 + 章内字符偏移」保存，改字号后位置不丢
- 六格式解析器：TXT 流式分章（UTF-8 / BOM / UTF-16 / GB18030 探测，大文件不整本进内存、单章 1MB 截断提示）；EPUB 按 spine 分章 + 三级封面回退；FB2 嵌套章节与 Base64 封面；DOCX 标题样式分章；MOBI/AZW3 PalmDOC 解压与 EXTH 封面（DRM 加密明确提示不支持）
- TXT 等无内嵌封面的小说自动生成 600×800 文字封面；小说索引 / 副本 / 封面 / 缓存全部落 `files/novels/`，与漫画书架、缓存、封面目录完全隔离
- 备份兼容：顶层可选 `novels` + `novelSchema=1`，恢复只恢复本机正文仍在的小说并报告缺失数，旧备份不影响本机小说；阅读设置 / 进度 / 书签随 `prefs` 备份
- 新增小说相关单测 65 项（解析器 / 数据层与导入 / 分页与封面 / 备份 / 界面冒烟），门禁 2530 项全绿 + lint 基线外 0 error
- 本轮 MuMu 实机未验证（本机 MAA / 游戏运行中，按不干扰用户进程规矩跳过），未验证项与已知限制见 `docs/迭代记录_小说模式_v0.13.461.md`

## [v0.13.460] - 2026-12-22

### UI 专项 P0

- 新增设计 token（`res/values/dimens.xml`）：间距 / 圆角 / 字号 / 图标 / 导航 / 触控六类，布局与代码里的写死尺寸开始改走 token
- 书架头图重排：高度按「有阅读记录 188dp / 仅书 120dp / 空书架 96dp」三档收敛（默认 250dp → 188dp），标题块按状态栏 inset 下移，首屏多出一截封面网格
- 底部导航抽成共享布局 `view_bottom_nav.xml`，四项图标统一 24dp 线性；导航项改为数据驱动，并预留第 5 项位（小说模式 N1 启用）
- 阅读器顶/底栏改为恒定边到边 + 系统栏 inset 重放：工具栏内容不再压状态栏，沉浸 ↔ 状态栏切换、冷启动、配置变更走同一条幂等重放路径
- 阅读器底栏滑块：触控目标提到 48dp，thumb 改为 20dp 自绘圆并留足内边距（此前两端会被视图边界裁成平边）
- 本地翻译模型弹窗重构为卡片列表：状态徽标、尺寸列、长名截断、选中态描边与勾
- AppCompat 弹窗圆角统一到 `@dimen/radius_dialog`（此前 `AlertDialog.Builder` 不吃 `materialAlertDialogTheme`，一直是直角），底色沿用平台默认
- 新增 `ShelfNavHeaderTest` / `ReaderBarInsetsTest` / `LlmModelRowFormatTest` 共 36 项单测；门禁 2465 项全绿，lint 基线外 0 error
- MuMu 12 模拟器量测与截图（`docs/screenshots/v0.13.460/`，16 张），详见 `docs/迭代记录_UI_P0_v0.13.460.md`

## [v0.13.459] - 2026-12-22

### UI / UX P2 收尾

- 云端 LLM 配置支持就地编辑：列表点「编辑当前配置」回填名称 / 地址 / 模型，API Key 不回显且留空保持原 Key，保存原位更新并保留选中；「测试连接」编辑态可复用已存 Key
- 本地翻译模型管理增加存储占用汇总（已下载模型与未完成 `.part` 分项显示）；下载中在模型对话框标题和设置行实时显示「正在下载 <模型> · 进度」，取消 / 结束 / 失败后自动清除
- 单页翻译失败新增页内提示卡片（「重试」/「关闭」）：同一页防重复叠加任务、翻页或翻译成功后自动清除，文案与既有失败提示一致
- 批量导入失败清单弹窗升级：最多先展示 20 条，超出可「查看全部」；「复制清单」一键把完整失败列表写入剪贴板；修复损坏 ZIP 被导入成 0 页空书、以及底层吞异常时失败原因只显示「请求失败」的问题
- 设置页 / 列表行补充 contentDescription（「标题，值」），读屏可读值、装饰箭头不再重复播报
- 新增 `CloudProfileEditTest`、`TranslateFailureStateTest` 并扩充 `LlmModelManagerTest` / `ImportControllerTest` / `LibraryA11yTest`；门禁 2429 项单测全绿
- MuMu 12 模拟器逐项走查并截图（`docs/screenshots/v0.13.459/`），详见 `docs/迭代记录_UI_UX_P2_v0.13.459.md`

## [v0.13.458] - 2026-12-22

### UI / 首次使用流程与模拟器走查

- 首启引导新增「想翻译日文生肉？」小节：两句话说明本地翻译（设置 → 本地翻译模型，完全离线）与云端 LLM（设置 → 云端 LLM 翻译，填 Key），并给出模型推荐：默认 Qwen2.5 1.5B (Q4) 约 1.1 GB、8GB+ 可选 Qwen3 4B (Q4)、16GB 可试 Sakura 7B / Qwen3 8B（实验）；保持「先逛逛」不强选目录
- 空书架卡片追加同一份翻译入口与模型推荐提示（共享 `FirstUseCopy.kt`，口径直接取自模型清单，不新造术语）
- 阅读器新增一次性非侵入提示「翻译在这里」（不遮罩、可点「知道了」关闭、只出现一次）：告诉用户顶栏翻译按钮（长按整章）与本地模型 / 云端入口；首次进阅读器先让位给阅读习惯引导，不叠两个弹窗
- 统一模型体积为十进制 GB（`LlmModelManager.fmtGigabytes`）：1.5B 约 1.1 GB、4B 约 2.5 GB、7B 约 4.3 GB、8B 约 5.0 GB，设置页与首用文案一致
- 空书架卡片留白可调（`UiKit.stateCard(verticalPaddingDp=…)`），修复加入提示后主按钮被底栏遮挡、次级「看示例漫画」不可见；压缩引导段间距，修复翻译小节文字被弹窗裁切
- 新增 `FirstUseCopyTest`（5 项）并登记区域规则；MuMu 12 模拟器完成端到端走查（首启 → 导入本地日文漫画 → 放置并启用 1.5B 模型 → 整页翻译出中文结果），截图与步骤见 `docs/迭代记录_首次使用与模拟器走查_v0.13.458.md`

## [v0.13.457] - 2026-12-22

### UI / 使用体验（首轮系统审查落地）

- 云端 LLM 配置新增「测试连接 / 测试当前」：保存前用一条极短请求（15 秒超时）检测端点，按 401/403、404、429、5xx、超时、域名/拒绝连接/明文拦截给出可操作中文提示（`CloudLlmProbe.kt`）
- 删除当前云端 LLM 配置增加二次确认，避免误删含地址与 Key 的配置
- 首次启动引导新增「先逛逛」按钮（不必立刻选目录），改为点击按钮后才记录引导完成，避免未操作被永久标记
- 新增 `docs/迭代记录_UI_UX审查_v0.13.457.md`：按用户旅程的 P0/P1/P2 审查清单、已改项与可复现步骤、未改项原因
- 新增 5 项单测（`CloudLlmProbeTest`），门禁全绿

## [v0.13.456] - 2026-12-22

### 文档与评测结论（无运行时行为变更）

- 翻译质量评测报告补充 food/comedy 提示词 A/B：在 food 70 句 + comedy 70 句 + 12 场景守卫（共 260 句、清洗参考）上对比 6 种提示变体，最稳的食材通用措辞在 DeepSeek / Qwen3 4B / Sakura 7B 上 food chrF 12.90 / 15.09 / 14.24（基线 12.17 / 13.08 / 13.09），但 bootstrap 95% CI 均跨 0 且 Sakura comedy -2.19，带示例变体跨模型不稳定；证据不足，不改提示词
- 复测 Qwen3 8B（MuMu 关闭后 100% GPU 可加载但仅 2.36 tok/s）与 MiniCPM5 2B（完整管线 6–9 秒/页，12/210 页后中止），v2 均未计分
- 门禁 2387 项全绿

## [v0.13.455] - 2026-12-22

### 文档与评测结论（无运行时行为变更）

- 翻译质量评测报告补充冻结评测集 v2 参考清洗与短板复核：2100 条参考排除 1099 条疑似有误（错位/过度意译/繁体/漏译，不改冻结集），清洗后 chrF 为 DeepSeek **25.37**、Sakura 7B **21.91**、Qwen3 4B **21.33**、Qwen2.5 1.5B **18.92**，排序不变
- 清洗后 food（美食）仍是全模型短板，comedy 部分为参考噪声，sports 主要来自参考噪声；错例归因于食材专名误译、口语俚语/语气偏移，本轮不改代码；Qwen3 8B（GPU 被外部进程占用）/MiniCPM5 2B（耗时）v2 未计分
- latin_drift 重问提示与术语/前文块写法 A/B 均无收益（未超过现行提示词与块写法），保持现状
- 门禁 2387 项全绿

## [v0.13.454] - 2026-12-22

### 文档与评测结论（无运行时行为变更）

- 翻译质量评测报告新增「冻结评测集 v2 基线」：2100 句（30 场景 × 70）上 DeepSeek 云端 chrF **19.18**（交付 99.90%）、Sakura 7B **16.90**（99.71%）、Qwen3 4B **16.49**（99.90%）、Qwen2.5 1.5B **14.68**（99.00%）；Qwen3 8B 因单批耗时异常中止、MiniCPM5 2B 时间预算跳过
- 新增参考译文清洗说明：DeepSeek 质检 600 锚点扩展 `eval_exclusions.json`（繁体/错位/漏译/过度意译），清洗后 chrF 整体提升约 3–5 分、排序不变（DeepSeek 24.95 / Sakura 22.60 / 8B 21.05 / 4B 20.66 / 1.5B 18.10）；难场景剩余低分抽检为同义选词差异，不改提示词
- v2 短板观察：food/comedy 全模型最低，首过坏行以 latin_drift/kana 为主且交付率仍≥99%，暂无新增必须改代码的硬伤；提示词/采样 A/B 无收益（详见内部迭代记录）

## [v0.13.453] - 2026-12-22

### 文档与评测结论（无运行时行为变更）

- README / README.en / 使用指南（中英）/ 翻译质量评测报告补充**云端 vs 本地实测参考**：同一 600 句冻结集（10 行整页批 + 质量闸门 + `max_tokens` 4096），DeepSeek `deepseek-chat` 端到端 chrF **19.66**（过滤 19.77）、交付 **100%**、约 100 ms/行（PC 网络环境；实际返回 `deepseek-flash`，仅作参考）
- 评测报告同步 Qwen3 4B 的 v0.13.452 10 行批回归数字（chrF 16.72 / 交付 100% / 0 行需降级）
- 内部评测体系：新增冻结 `eval_set_v2`（30 场景 × 70 = 2100 句，从 `scene_corpus` high 子集抽取并排除原 600+27 锚点重复），评分脚本兼容两套集合并可同时汇报（评测原文不入库）
- 难场景（战争/妖怪/搞笑/美食/家庭）chrF 偏低归因：抽检确认主要来自参考字幕繁体字形、意译与对齐错位，模型输出多为合理简体译文；本轮不据此改动提示词/术语逻辑
- 性能评估结论：本地 native prompt 每次清理 KV cache；复用 system 前缀 KV 需拆分 chat template token 边界并保存/恢复状态，收益仅占整页耗时小头（按 CPU 基准估算个位数百分比），风险高、本轮不动 native 代码；OCR 预处理（放大/灰度/二值化）缺少离线真值页数据且历史放大复识别为净负，本轮不改 OCR 代码

## [v0.13.452] - 2026-12-21

### 4B 切 10 行批 + 本地生成上限动态化

- Qwen3 4B（强机档）开启大模型批次：本地单次批上限从 4 行放宽到 10 行，推理线程上限同步从 4 放宽到 6；1.5B / 1.7B / 3B / MiniCPM 保持 4 行批与 2–4 线程不变
- `LlamaCpp` 单次生成 `max_tokens` 由固定 320 改为按本批行数动态：≤4 行（含单句重问）320、5–6 行 512、≥7 行 768；小模型 4 行批仍保持 320 的止损线，避免长页截断触发无谓降级
- 离线 Ollama 回归（同一冻结 600 句 + 27 gold）：4B 10 行批 chrF 16.72、过滤后 16.79，交付 100%，需降级 0（4 行批 v5：chrF 16.60，交付 99.67%，需降级 2），坏行 2 经单句重问全部救回；平均 112 ms/行
- 单测：扩展 `LlamaCppThreadsTest` 动态上限分档断言、`LlmModelManagerTest` 钉住 4B `largeBatch=true` 且其余小模型仍为 4 行批；门禁 2387 项单测全绿

## [v0.13.451] - 2026-12-21

### 从个人版回灌通用能力（保持公开版默认本地优先）

- 云端配置页内置 **8 个主流 OpenAI 兼容服务商预设**（不含任何 Key）：DeepSeek、通义千问 DashScope、智谱 GLM、月之暗面 Kimi、火山方舟豆包（自填 `ep-` 接入点）、硅基流动、OpenAI、自建 Sakura（Ollama）；点选自填 URL + 模型名，`CloudLlmPresets.endpoint()` 同时兼容基址与完整 `/chat/completions`
- 新增可选的**「翻译优先：云端大模型」**设置开关：公开版**默认关闭（本地优先不变：本地 LLM → 云端 LLM → 彩云 → gtx）**；开启后顺序为 云端 LLM → 本地 LLM → 彩云 → Google，401/403/404 配置类硬错误只跳过云端、不误走彩云并仍可回落本地
- 云端管线增强：整页批后逐句过质量闸门，坏行用 `buildRetry` 单句重问 + 一次人名音译提示重问；通用大模型整页输出 `max_tokens` 上限 2048→4096（Sakura 保持 2048）
- 文档：README / README.en / 使用指南 / 云端翻译自建指南补充预设与云端优先开关说明（默认本地优先）
- 单测：新增 `CloudLlmPresetsTest`、`PrefsRobolectricTest` 默认值断言、扩展 `CloudLlmRequestTest`；门禁 2387 项单测全绿

## [v0.13.450] - 2026-12-21

### 文档与评测报告（无代码行为变更）

- 新增 [docs/翻译质量评测报告.md](docs/翻译质量评测报告.md)：公开评测方法、7 模型 v5 汇总表、v1→v5 演进、质量闸门规则（本地初稿级，约 1–2% 语句需在线兜底，无在线则显示原文）、四级兜底顺序与 401/403/404 硬错误口径、10 行 vs 4 行批对照、复现说明；不含任何受限语料、逐句数据或参考译文
- 新增 [docs/上色模型对比评测报告.md](docs/上色模型对比评测报告.md)：Cobra / ColorFlow / CD-XL 脱敏对比（方法、指标、速度/显存、许可与落地结论；现网仍为 CD-v2 576）
- 更新 [README.md](README.md)、[README.en.md](README.en.md)、[使用指南](docs/使用指南.md)、[使用指南（英文）](docs/使用指南.en.md)：模型口径改为现行五档（默认 Qwen2.5 1.5B 1.1 GB；Qwen3 4B 2.33 GB/8 GB+；16 GB 旗舰档 Sakura 7B 3.96 GB、Qwen3 8B 4.68 GB，实验未真机验证；3B/1.7B 不推荐），写明本地为 CPU 初稿级与在线兜底表现；新增「手机本地档位 vs 自建 PC 服务器」选择表，补上两份自建指南可点击入口
- 核对并更新 [云端翻译自建指南](docs/云端翻译自建指南.md)（通道优先级、硬错误口径、本地/自建取舍、14B 权重大小）与 [云端上色自建指南](docs/云端上色自建指南.md)（ONNX 与自建取舍、权重体积口径）
- 门禁：2382 项单测全绿

## [v0.13.449] - 2026-12-21

### 新增 / 优化（16GB 旗舰档实验，均未真机验证）

- `LlmModelManager.bundledModels()` 新增 2 个「旗舰档（实验，未真机验证）」可选模型（排在 Qwen3 4B 之后，不抢默认推荐，`minRamMb = 12288`，下载前弹警示）：
  - **Sakura 7B (iQ4_XS)**：`sakura-7b-iq4xs`，hf-mirror 直链 `SakuraLLM/Sakura-7B-Qwen2.5-v1.0-GGUF/sakura-7b-qwen2.5-v1.0-iq4xs.gguf`，4,250,298,208 B（3.96 GiB），sha256 `30e82ca13bc1e321f4f7b77459d533d483d46200522dc5c31eef9d2f2a6335d6`（实测 = HF LFS oid，与评测机 `sakura-7b:latest` blob 一致）；v5 回归 chrF 17.97 / 交付 99.8%
  - **Qwen3 8B (Q4)**：`qwen3-8b-q4`，hf-mirror 直链 `Qwen/Qwen3-8B-GGUF/Qwen3-8B-Q4_K_M.gguf`，5,027,783,488 B（4.68 GiB），sha256 `d98cdcbd03e17ce47681435b5150e34c1417f50b5c0019dd560e4882c5745785`（已从 ModelScope 下载并实测一致）；警示里的 chrF 16.89 / 交付 100% 来自评测机 Ollama 打包 `qwen3:8b`（blob 5,225,374,496 B / sha256 `a3de86cd…`，公开仓库无同文件），官方 Q4_K_M 权重因评测机 GPU 被本机其它任务占用未完成全量复测，已如实标注
- **大模型自适应批大小**：`Model.largeBatch`（仅上述 7B/8B 为 true）+ `LlmBatchPlan.LARGE_MODEL_MAX_LINES = 10` + `maxLinesFor(largeModel)`；`MangaOcr.translateViaLocal` 对旗舰档按 10 行整页一批，其余模型（1.5B/1.7B/3B/4B/MiniCPM/自定义导入）仍 4 行小批。离线单过对照（同 600+27 句，10 行 vs 4 行）：Sakura 7B 坏行 0 vs 1、chrF 17.74 vs 17.79、墙钟 192s vs 530s；Qwen3 4B 坏行 2 vs 22、chrF 16.76 vs 16.13、125s vs 105s；Qwen3 8B 坏行 11 vs 10（parse_fail 10 vs 8）、chrF 16.83 vs 17.13、114s vs 305s（测试期 GPU 有它任务争用，墙钟仅作同环境对照；App 管线坏行会单句重问，8B 全管线 4 行口径交付 100%）
- **线程自适应**：`LlamaCpp.kt` 抽出纯函数 `threadsForModel(cores, largeModel)`：小模型保持 `coerceIn(2, 4)`，旗舰档 7B/8B 放宽为 `coerceIn(2, 6)`（8 核设备 4 → 6，低核数不超订），真机收益未验证
- 单测：`LlmModelManagerTest` 增旗舰档排序/门槛/名称/警示/哈希/`largeBatch` 断言并更新大小消歧用例；`LlmBatchPlanTest` 增 10 行/4 行档位断言；新增 `LlamaCppThreadsTest`（2 项）；门禁 2382 项全绿

## [v0.13.448] - 2026-12-21

### 修复 / 优化

- 坏行第一次单句重问仍失败时，再给一次带「人名地名用中文音译，不要保留日文假名」提示的单句重问（`LlmPrompt.buildRetry(nameHint = true)` + `MangaOcr.translateViaLocal`），仍失败才降级在线：7 模型 600 句回归中实际救回 17 行（MiniCPM6、1.7B7、1.5B2、3B1、4B1、qwen3-8b1、Sakura0），需在线降级行 MiniCPM 13→2、1.7B 36→24、1.5B 11→7、qwen3-8b 1→0，交付后闸门坏行仍全部为 0；代价是仅对首轮重问失败的行每模型多 1–32 次单句调用（≤0.17 s/次级别），正常页面零影响
- 依据离线对照实验：失败行大量是残留假名的专名/助词（リリィ也爱你、龙母よ、ムトー、サメ），带人名音译提示的重问单独救回 1.7B 10/36、1.5B 3/11，与首轮重问合并救回 1.7B 12/36、1.5B 5/11
- `LlmPromptTest` 补 `nameHint` 断言（user 引导句、原句透传、system 契约不变、Sakura v2 仍 user-only）

## [v0.13.447] - 2026-12-21

### 新增 / 优化

- 新增可选「强机档（实验）」模型 `qwen3-4b-q4`（Qwen3 4B Instruct / Q4_K_M，2.33 GiB，ModelScope 直链 + sha256 校验，8GB 内存门槛）：同管线 600 句回归 chrF 16.59、交付率 99.7%、gold 草稿参考 33.32，显著强于 Qwen2.5 3B（15.09）与 1.5B（14.98）；下载前提示「仅 PC 端等价评测、手机真机速度/内存未验证」；默认推荐仍是 Qwen2.5 1.5B (Q4)
- `LlmModelManager.Model` 新增 `warning` 字段，`Pages` 下载确认框统一展示警示；Qwen3 1.7B (Q4) 文案改为「实验（质量弱于 1.5B）」并提示坏行较多（chrF 13.77、6% 行需降级）
- `LlmModelManagerTest` 补 4B 排序/内存门槛/哈希/警示与 1.7B 警示断言

## [v0.13.446] - 2026-12-21

### 修复 / 优化

- 本地模型坏行「单句重问」改用极简直译指令（`LlmPrompt.buildRetry`：「把这句日文译成简体中文，只输出中文译文：\\n<原句>」）：对照实验（v0.13.444 回归中被质量闸门拦截的行）救回率 1.5B 57.1%→89.3%、3B 61.0%→92.7%、1.7B 45.8%→72.0%、MiniCPM 42.3%→84.5%，MiniCPM 行数解析失败 24→0；`LlmPromptTest` +1
- 小批输出行数不符/解析失败时不再整批重试一次，直接逐句走单句重问（与 `PageTranslator.translateViaLocal` 实际行为一致），省掉一次注定失败的整批调用
- `MangaOcr.PageTranslator.localChunk` 增加 `retry` 参数：单句场景走 `buildRetry`，多行小批仍走 `build`；占位符/风格后缀/硬规则契约不变

## [v0.13.445] - 2026-12-21

### 修复 / 优化

- 假名残留判定排除间隔号 `・`（U+30FB）：v0.13.444 首轮回归发现 Sakura 将西文名译成「艾达伍德・斯塔克公爵的长女」时被整句误拦截，7/600 行被错误降级；`TranslationQualityTest` 补用例
- 无术语/无占位符页面不再在系统提示里出现 `__T0__ 占位符原样保留` 条款：首轮回归中 qwen3-8b 因 prompt 提及占位符而凭空输出 `__T0__`（7/600 行），去掉后降为 0；`LlmPromptTest` 钉住有/无 legend 两套系统提示

## [v0.13.444] - 2026-12-21

### 修复 / 优化

- 译文质量闸门收紧（`TranslationQuality`）：假名残留从「过半才判坏」收紧为**含任意假名即判坏**（评测中 qwen3-1.7b-q4 有 20.7% 半中半日行）；新增整句英文/拉丁字母占比 ≥60% 且 ≥8 字母判坏（qwen2.5-1.5b-q4 英文漂移）；新增 `/no_think`、`/think` 开关残留判坏，行尾形式由 `repair` 无损剥掉；`TranslationQualityTest` +4
- `LlmPrompt.parseOutput` 逐行剥掉行尾 `/no_think`、`/think` 开关回显（qwen3-8b 评测 3/600 行残留），独占一行的开关整行丢弃；`LlmPromptTest` +2
- 两套系统提示补强（`SYSTEM_PROMPT` / `SYSTEM_PROMPT_SAKURA`）：新增「不要照抄日文原文；不会翻时也用中文写出大意」硬约束 + 极简示例 `おはよう→早上好`；单测钉住新措辞与既有「要求：」结构标记
- 本地 LLM 翻译管线重排（`MangaOcr.PageTranslator`）：新增 `LlmBatchPlan` 按 4 行小批请求端侧小模型，规避整页照抄/320-token 截断/行数漂移；小批内坏行或行数不符**单句重问一次**；本地只覆盖部分行时，剩余行继续降级云端 LLM → 彩云 → gtx（此前本地返回非空即短路，坏行会被静默丢弃）；新增 `remask` 对降级行重建术语掩码；`LlmBatchPlanTest` +4
- 手机端本地模型选型更正（`LlmModelManager` / `Pages`）：`qwen2.5-1.5b-q4` 改为默认推荐（文案「手机推荐」、清单首位，`DEFAULT_RECOMMENDED_ID`）；`qwen2.5-3b-q4` 撤下「强机档」主力、标为实验档并移到清单末尾，下载前弹出照抄风险提示；`LlmModelManagerTest` +1

## [v0.13.443] - 2026-12-20

### 修复 / 优化

- 在线详情标题/信息行兜底：`OnlineActivity` 新增 `detailTitle(bookName, sourceName)`，书名空白退源名、两者皆空显示「未命名」；`OnlineActivityTest` +4
- 阅读器章节列表缓存体积统一走 `Fmt.bytes`：`ReaderActivity` 新增 `cachedSizeLabel(v)`（`v > 0` 分级显示，否则保留「已缓存」状态标签），删除本地重复分级；`ReaderDialogsSmokeTest` +1
- 书架体检清单空白书名兜底「未命名」：`Pages.healthEntryLabel` 复用 `LibraryA11y.displayTitle`，不再出现「「」」；`PagesSmokeTest` 补充断言

## [v0.13.442] - 2026-12-20

### 修复 / 优化

- 文章页标题兜底：`ArticleActivity` 新增 `displayTitle(raw)`，null / 空串 / 纯空白都退回「文章」并去首尾空白，不再出现空标题栏；新建 `ArticleActivityTest` 3 例
- 书架体检清单页数未知不再显「（0 页）」：抽出 `Pages.healthEntryLabel(title, pageCount)`，`pageCount <= 0` 只留「书名」；`PagesSmokeTest` +2

## [v0.13.441] - 2026-12-20

### 修复 / 优化

- 导入失败汇总带上失败原因：`ImportController` 新增 `ImportFailure(title, reason)` 与 `normalizeFailureReason(t)`（异常消息非空取消息、空白退回异常类名、再兜底「请求失败」），失败弹窗每行改为「书名：原因」，不再只列书名；`ImportControllerTest` +5
- `UpdateDownloader.fmtBytes` 改为委托 `Fmt.bytes`，消除重复字节分级并统一 KB 截断口径；`UpdateDownloaderTest` +1

## [v0.13.440] - 2026-12-20

### 修复 / 优化

- 远程下载进度百分比夹到 0–100：`RemoteActivity` 新增 `progressPercent(done, total)`（total ≤ 0 返 0），Content-Length 与实际写入有出入时不再出现「104%」；新建 `RemoteActivityTest` 3 例
- `ReaderBrightnessTest` +2：满档值 `max <= 0` 回中性 50、窗口亮度 `0f` 边界原样返回不触发回退

## [v0.13.439] - 2026-12-20

### 修复 / 优化

- 在线详情状态栏空态与 0 缓存文案：`OnlineActivity` 新增 `detailStatus(chapterCount, cachedCount)`，无章节显示「暂无章节」，缓存为 0 时不再挂「已缓存 0 章」；新建 `OnlineActivityTest` 3 例
- 下载队列列表行与三个对话框标题的书名/章节名空白兜底，复用 `DownloadQueue.failureBookTitle` / `failureChapterTitle`，不再出现悬空「·」或「：」；模型导入进度百分比加 `coerceIn(0, 100)`

## [v0.13.438] - 2026-12-20

### 修复 / 优化

- 追更设置「上次检查时间」补「天前」档：`Follow.lastCheckText` 超过 24 小时显示「N 天前检查过」而非「72 小时前」，与自动备份/缓存进度口径一致；`FollowTest` +2 断言
- 缓存进度行百分比夹到 0–100：`Pages.progressLine` 对 `readPage * 100 / pageCount` 加 `coerceIn(0, 100)`，陈旧进度不再显示 125% 之类；`PagesSmokeTest` +1

## [v0.13.437] - 2026-12-20

### 修复 / 优化

- WebDAV 探活空目录文案：新增 `WebDav.probeOkMessage(count)`，空目录显示「连接成功，目录是空的」而非「有 0 个文件」；`WebDavTest` +2
- 追更设置空名单标题：新增 `Follow.settingsTitle(count)`，无追更书目时标题为「追更」不挂「（0 部）」；`FollowTest` +1
- 缓存条目计数行页数未知时不再显「0 页」：抽出 `Pages.metaLine(pageCount, bytes, pctText)`，`pageCount <= 0` 省略页段；`PagesSmokeTest` +3

## [v0.13.436] - 2026-12-20

### 修复 / 优化

- 追更预测 ETA 文案：`UpdatePredictor.label` 不足 1 小时改为「约 N 分钟后」（分钟向上取整），不再笼统说成「约 1 小时后」；`UpdatePredictorTest` +1
- 追更设置「上次检查时间」分组抽成纯函数 `Follow.lastCheckText(lastCheckAt, now)`（文案不变），`FollowTest` +1
- 缓存进度行页数未知时不再拼出「/0 页」：抽出 `Pages.progressLine(readPage, pageCount, ago)`，`pageCount <= 0` 省略分母、与 `LibraryAdapter`/`LibraryActivity` 既有口径一致；`PagesSmokeTest` +3

## [v0.13.435] - 2026-12-20

### 修复 / 优化

- 恢复备份摘要按注释口径省略 0 计数行：`Backup.restoreSummaryText` 改为逐行 `if (count > 0)` 收集，不再显示「书源 0 个 / 订阅 0 条 / 离线副本 0 本 / 偏好 0 项」，锁定态无副本时也不再误报离线副本行；`BackupRestoreSummaryTest` +3
- `JsonDecodeTest` +3：`Json.encode` 数值格式化（整数 / 整数值 Double / Float / 非有限值不崩）与字符串引号换行转义

## [v0.13.434] - 2026-12-20

### 修复 / 优化

- 备份保存提示体积：`Backup` 新增 `savedMessage(bytes)` 复用 `Fmt.bytes` 分级，`LibraryActivity` 保存后提示由「N KB」整数除法改为 B/KB/MB 分级（顺带消除重复的 `toByteArray` 编码）；`BackupRestoreSummaryTest` +2
- 导出全部书源体积改用 `Fmt.bytes` 分级（对话确认框与复制反馈两处），修复不足 1 KB 显「0 KB」
- 订阅更新报告成功行空白详情兜底「无详情」，不再留悬空「· 」（对照失败行「无原因」）；`SubscriptionReportTest` +1

## [v0.13.433] - 2026-12-20

### 修复 / 优化

- 离线预增强占用/释放体积显示：`Pages.kt:740/750` 两处由手写 `%.1f MB` 改为 `fmt(...)`（`Fmt.bytes` 分级），修复不足 1 MB 时误显「0.0 MB」；`PagesSmokeTest` +1
- `SyncEngineFetchTest` +2：`Result.summary()` 各计数后缀分支（远端采纳/本地保留/冲突/未来时间戳等）与 `summaryLocked()` 锁定态只显示冲突数、不泄露同步条数

## [v0.13.432] - 2026-12-20

### 修复 / 优化

- WebDAV 远程源地址大小写兼容：`RemoteSource.normalize` 用 `ignoreCase` 识别 `http://` / `https://` scheme 并归一为小写，修复填入 `HTTPS://…` 会被拼成 `https://HTTPS://…` 导致连接失败的问题；`RemoteSourceNormalizeTest` +1
- 译文缓存体积显示：`Pages` 三处（摘要行、确认框、清除后提示）改为复用 `Fmt.bytes` 分级显示，修复不足 1 MB 时整数除法误显「0 MB」；`PagesSmokeTest` +1

## [v0.13.431] - 2026-12-20

### 修复 / 优化

- 阅读器过渡卡按钮兜底：`ChapterNav.buttonLabel` 在相邻章标题为空白时只显示「上一章」/「下一章」，不再留下悬空冒号「上一章：」；`ChapterNavTest` +1
- `RepoClientTest` +3：仓库地址解析边界（拒绝带凭证 URL、拒绝不足两段/含非法字符的路径、接受大写 scheme）

## [v0.13.430] - 2026-12-20

### 修复 / 优化

- 换 key 合并书架元数据时保留置顶标记：`ShelfMetaMerge.decide` 新增「私密标记 / 置顶：任一边为真就保留」，`merged.pinned = dst.pinned || from.pinned`，空记录判定纳入 pinned，只带置顶的条目不再被当空记录丢弃；新增 `ShelfMetaMergeTest` 4 例
- `NetErrorsTest` +3：明文 HTTP 策略拦截提示（带出主机与 `network_security_config` 指引）、`InterruptedIOException` 归网络中断、通用异常含 timeout 兜底超时提示

## [v0.13.429] - 2026-12-20

### 修复 / 优化

- 导入汇总文案量词统一：`ImportController` 的重复后缀（「（N 本已存在）」）与无新导入提示（「没有新导入（N 本都已存在）」）由「篇」改为「本」，与导入流程其余文案口径一致；`ImportControllerTest` 断言同步
- `OnlineBooksTest` +1：`freshCount` 边界（源回传负数→0、0→0、0→1 算 1 章）

## [v0.13.428] - 2026-12-20

### 修复 / 优化

- 在线更新/追更日历弹窗空书名兜底：`LibraryA11y` 新增 `formatUpdateLine(title, label)`（复用 `displayTitle`，标签空白不挂空括号），`Pages` 在线更新名单行与日历当日/已过期条目统一走兜底，不再出现「《》」；`LibraryA11yTest` +4
- `SourceResolverTest` +1：`score` 既有夹取口径（章节数上限 500、健康分 0–100、热度上限 50）

## [v0.13.427] - 2026-12-20

### 修复 / 优化

- 追更名单重入时空白标题/封面不再清空旧值：`Follow` 新增 `mergeField(old, new)`，`add` 合并标题/封面改用（首次加入行为不变）；`FollowTest` +2
- 下载永久失败留痕章节名兜底：`DownloadQueue` 新增 `failureChapterTitle`（空白→「第 ? 话」）；`DownloadQueueTest` +1
- 离线副本压缩报告不再藏漏失败页：`ComicCompress.Report.text()` 区分 `failed`——全失败显示「失败 N 页（文件可能已损坏或不可读）」，跳过与失败并存时两项都显示；`ComicCompressTest` +2

## [v0.13.426] - 2026-12-20

### 修复 / 优化

- 在线书登记合并标题/封面时纯空白不再覆盖旧值：`OnlineBooks` 新增 `mergeField(old, new) = new.ifBlank { old }`，`register` 合并分支改用；`OnlineBooksTest` +2
- 更新时间相对格式支持「N 周前」「N 个月前」「前天」：`SourceResolver.parseTimeMs` 单位表加 周（7 天）/个月（30 天近似），`SourceResolverTest` +1
- 书架卡片空书名兜底：`LibraryA11y` 新增 `displayTitle`（trim + 空白→「未命名」），`LibraryAdapter` 卡片标题与 `coverDescription` 复用；`LibraryA11yTest` +3

## [v0.13.425] - 2026-12-20

### 修复 / 优化

- RSS 无 guid 条目兜底键对齐归约后链接：`guid = tGuid.ifEmpty { resolved }`（`resolved` 为归约后的绝对链接），已读标记/正文缓存键与显示链接一致（存量以相对链接为键的已读与缓存首次按新键重算）；`RssParserTest` +2
- 存图与 CBZ 导出文件名截断长度对齐：`CbzExport` 新增 `TITLE_SAFE_MAX = 60`，`PageSave` 从 48 改为共用同一常量；`CbzExportTest` +1、`PageSaveTest` +1

## [v0.13.424] - 2026-12-20

### 修复 / 优化

- 下载永久失败留痕空白书名兜底：`DownloadQueue` 新增 `failureBookTitle`（trim + 空白→「未命名」），留痕文案与去重 key 统一使用；`DownloadQueueTest` +1
- `SourceEngine.titleOf` 空书名拼接修复：书名/章节名 trim 后拼接，书名空时只显示章节名（不再出现「 · 第1话」前导分隔符）；新增 `SourceEngineTest` 4 例
- 存图文件名清洗对齐 CBZ 导出：`PageSave` 清洗链补 `trimEnd('_', ' ', '.')`，尾部非法字符不再留下重复下划线，全非法书名退回「漫画」；`PageSaveTest` +2

## [v0.13.423] - 2026-12-20

### 修复 / 优化

- OPML 嵌套分组导入修复：`OpmlParser.parse` 分组改为栈驱动，两层及以上分组闭合后外层兄弟条目不再错挂内层子组名（平铺单层口径不变）；`OpmlParserTest` +2
- 更新通知尾行单位参数化：`UpdateNotification.build` 新增 `moreNoun`，在线频道「…还有 N 部在线漫画」与标题一致（追更仍「…还有 N 部」）；`UpdateWorkerTest` +1
- 失败留痕空白书名兜底：`UpdateFailureMessage` 改 `title.trim().ifBlank { "未命名" }`，不再出现「《》：原因」；`UpdateFailureMessageTest` +2

## [v0.13.422] - 2026-12-20

### 修复 / 优化

- 追更/在线书更新通知文案收口：新增 `UpdateNotification.build(visible, singleSuffix, multiNoun)` 纯函数，`UpdateWorker` 与 `OnlineUpdateWorker` 共用（标题/正文/前 4 条与「…还有 N 部」后缀口径一致）；空白书名兜底「未命名」，不再出现「《》更新了」；新增 `UpdateWorkerTest` 6 例
- `RssParser` 抽 `internal fun linkRelRank(rel)`：rel 按空白拆分 token，含 `self`→3、`alternate`→2、其它→1，支持 `rel="self alternate"` 多值；`RssParserTest` +5

## [v0.13.421] - 2026-12-20

### 修复 / 优化

- 退订/移除 RSS 来源时清理已读标记残留：`Prefs` 抽 `readKeyFor(url)` 统一 `read_<url>` 键口径；`deleteSource`/`deleteSources` 删源后同时移除对应已读标记（锁定源不清）；`PrefsRobolectricTest` +4
- Atom feed 级 `<link>` 按 `rel` 甄别作为相对链接 base：`self` > `alternate` > 无 rel/其它（RSS 文本 `<link>` 作兜底），高优先级不被后续低优先级覆盖；`RssParserTest` +4
- `H.shouldLog` 空白消息守卫收紧为 `isNotBlank()`；`HTest` +2

## [v0.13.420] - 2026-12-20

### 修复 / 优化

- 调试日志开关 `H.ON` 改为 `BuildConfig.DEBUG`：release 包不再输出存储诊断/导入流程调试日志；新增 `shouldLog(debug, msg)` 纯判定（debug 且消息非空才放行），新增 `HTest` 3 例
- `MihonClassLoadingTest` +3：宿主优先前缀补全 `java.`/`javax.`/`android.`/`org.jsoup.`、tachiyomi 扩展根包走子加载、前缀匹配大小写敏感；KDoc 注明 `DexClassLoader` 在 JVM 不可桩
- `ZipArchiveTest`：取证结论写入注释——App 解码链路仅 `BitmapFactory`/`ImageDecoder`（无 TIFF/SVG 解码器与依赖），`tif/tiff/svg` 不入 `IMAGE_EXT` 表，补大写 `page.SVG`/`page.TIFF` 拒绝断言

## [v0.13.419] - 2026-12-20

### 修复 / 优化

- 私密合集名泄露修复：`PrivateShelf.visibleCollections` 不再因合集已声明而直接显示——成员全为私密/隐藏的合集在锁定态隐藏（解锁态照常显示），空合集与含公开成员的合集仍显示；`PrivateShelfFilterTest` +2
- RSS/Atom 条目相对链接归约：`RssParser.FeedCollector` 采集 feed 级 `<link>`/`<link href>` 作为 base，条目收尾用 `resolveLink`（复用 `RemoteClient.absolutize`）把相对地址（含 `//host/path`）解析为绝对 URL，base 缺失/非法时保留原样不崩；`RssParserTest` 改 1 增 4

## [v0.13.418] - 2026-12-20

### 修复 / 优化

- 书源体检半成功口径收敛：`SourceStore.applyProbeReport` 在 `0<score<total` 时不再清零历史 `failCount`、不写 `lastOkAt`，仅记录体检分与 note；全成功才清零并记 `lastOkAt`；`SourceStoreTest` 改 1 增 1
- `RemoteClient.parseHttpDate` 入参先 `trim()`，并补 RFC 850（`Sunday, 21-Dec-24 08:30:00 GMT`，两位年按默认滑动窗口）与 asctime（`Sat Dec 21 08:30:00 2024`）格式；`RemoteClientTest` +5（首尾空白、尾随非法字符落 0、纯空白落 0、RFC850、asctime）
- 私密合集归并/可见性补钉：`PrivateShelfTest` +2（双边私密合并、来源公开目标私密）、`PrivateShelfFilterTest` +2（重命名保留私密标记、同名混合合集两本书可见性不串扰）

## [v0.13.417] - 2026-12-20

### 修复 / 优化

- 合集新建/重命名前置校验：`ShelfMeta` 新增 `collectionNameError`（空名「合集名不能为空」、重名「已有同名合集」、改名到自身名忽略）；`renameCollection` 改为返回 Boolean 并拒绝静默合并到另一合集；`CollectionController` 新建空合集、归入流程新建、重命名三处入口统一 `Feedback.warn` 提示；新增 `ShelfMetaTest` 6 例
- `RemoteClient.parseHttpDate` 支持 ISO8601 数字偏移（`+08:00`/`-05:00`、带毫秒 `.SSS`），改为 `ParsePosition` 整串消费校验，返回值统一 UTC；三字母缩写（PST/CST/EST）不做固定偏移归一；`RemoteClientTest` +4（其中 UT 令牌在平台 JVM 不可识别，已删该例）、删旧 ISO 偏移落 0 取证例

## [v0.13.416] - 2026-12-20

### 修复 / 优化

- RSS 条目日期兜底新增 `lastBuildDate`：仅在条目作用域内识别为条目日期，channel 级 `lastBuildDate` 不回填条目时间；`RssParserTest` 增 2 例、删旧取证例
- `ArticleCache` 抽 `saveIn`/`loadIn`/`deleteOlderThanIn`（`File` 目录核心，包装方法委托，行为不变）；`ArticleCacheTest` +7 临时目录落盘链路用例（空 guid/正文不写、覆盖非空返 false、超龄删除、缺失目录/空文件不崩、非正天数不删）
- `OnlineBooks` 抽 `parseList`/`parseItem` 纯函数（`list` 委托，行为不变）；`OnlineBooksTest` +7 解析容错矩阵（坏 JSON、缺 items、空 sid/url 跳过、类型错配兜底、非对象条目丢弃、全字段保真与 `updateLog` 排序、缺 key 派生）

## [v0.13.415] - 2026-12-20

### 测试 / 优化

- `OpmlParserTest` +5：OPML 导出→导入回环（多分类与条目保真、`& " < >` 特殊字符往返、空分类回落「导入」、重复 URL 去重、空列表）
- `RssParserTest` +8：FeedCollector Atom `published`/`updated` 日期、非法日期落 0、相对/绝对链接原样保留、`guid`/`id`·`summary`/`description`·`encoded`/`content` 别名、空 feed 与缺字段兜底；取证 `lastBuildDate` 当前未识别（未改实现）
- `ZipArchiveTest` 新增 6 例：`isImage` 扩展名大小写、隐藏文件拒绝、无扩展名/非图片拒绝、查询串现状（tiff 未入表按现状钉住）；`MihonClassLoadingTest` +4：宿主优先前缀补全、缺包分隔点不算命中、`resolveClassName` 单段补包与空包名原样返回

## [v0.13.414] - 2026-12-20

### 测试 / 优化

- 追更名单 JSON 解析抽纯函数：`Follow` 新增 `internal fun parseList(json)`/`parseItem(m)`，`list` 委托之（缺字段/空 sid·url 跳过、数值错配兜底 -1/0、缺 key 派生 `sourceId|bookUrl` 不变）；新增 `FollowTest` 10 例
- `OnlineBooksTest` +4：`select` 边界（未来时间戳跳过、`lastCheckAt=0` 优先、间隔 `>=` 边界、`minIntervalMs<=0` 全选）
- 书源回写抽纯函数：`SourceStore` 新增 `applyHealthReport`/`applyProbeReport`（`reportHealthBatch`/`reportProbeBatch` 委托，行为不变）；`SourceStoreTest` +7 覆盖健康/体检两路径成功、全失败、半成功与重复回报

## [v0.13.413] - 2026-12-20

### 修复 / 优化

- 批量刮削自动匹配改在全部命中里挑最高相似度：`ScrapeController` 新增 `internal fun pickBest(query, hits)`（标题/原名取高分、≥ `ACCEPT` 70、并列取先出现者），`bestMatch` 每个关键词变体改调它（变体依次尝试、达标即停不变）；新增 `ScrapeControllerTest` 7 例
- 缩略图降采样档位抽纯函数：`PageHasher` 新增 `internal fun sampleSize(width, targetW)`，`thumbnail` 委托之；新增 `PageHasherTest` 5 例（96/191/192/383/384/767/768 与非正宽边界）

## [v0.13.412] - 2026-12-20

### 修复 / 测试

- 修复重新导入书源时体检分被清零：`SourceStore.add` 合并逻辑抽为 `internal fun mergeExisting(old, incoming)`，保留白名单补 `healthScore`/`healthTotal`/`healthCheckedAt`；新增 `SourceStoreTest` 7 例（合并保留 + `parseImport` 嵌套/平铺/数组/快照/过滤/坏 JSON）
- `ComicCompressor.Scan` 补 4 项文案/估算测试（0 页、无可压页、可压带跳过、可压无跳过；主代码未改）
- `FeedRepositoryTest` +5：`isFresh` 极端时间戳边界（`Long.MAX/MIN`、极远超时、同刻新鲜），核实现有守卫保证不回绕、未改实现

## [v0.13.411] - 2026-12-20

### 测试 / 优化

- 目录算书规则边界补 4 项测试：新增 `FolderBookRuleTest`（阈值 8 边界、子目录让位、`looksLikeBook` 边界；主代码未改）
- 文章离线缓存抽纯函数：`ArticleCache` 新增 `shouldSkipSave`/`isNewWrite`/`cutoffMillis(days, now)`（行为不变），新增 `ArticleCacheTest` 9 例（空 guid/空白正文跳过、覆盖判定、`days<=0` 不清理、截止毫秒与边界）
- 凭据迁移决策抽纯函数：`SecretStore` 新增 `StoredKind`/`DecryptAs`/`Decision`、`storedKind`/`decide`，`decrypt`/`needsMigration` 委托之（行为不变），新增 `SecretStoreTest` 5 例覆盖三态 × supported 矩阵

## [v0.13.410] - 2026-12-20

### 修复 / 测试

- 修复书架批量模式互切时另一模式选中集合残留：`ShelfBatch` 抽 `BatchState` 纯状态（`enterSource` 清漫画选中、`enterComic` 清来源选中、`exit` 全清），`enterSource`/`enterComic`/`exit` 委托之并同步回存活集合；新增 `ShelfBatchTest` 7 例
- 内置 RSS 源数据契约测试：新增 `RssSourcesTest` 2 例（18 条内置源 name/url/desc 非空、http(s)、分类合法、builtin/enabled/locked 默认值、URL 与名称去重）
- `RemoteClientTest` +3：钉住 `parseHttpDate` 现状（RFC1123 数字偏移 `+0800` 按 `zzz` 正常解析为 UTC 时刻、`UTC` 令牌按 UTC 解析、ISO8601 带偏移 `+08:00` 不认返回 0，均未改实现）

## [v0.13.409] - 2026-12-20

### 测试 / 优化

- 源仓库订阅表：`SourceSubs` 抽 `internal fun parseVersion(raw)`（Number/String/else 口径不变）与 `escape(s)`，新增 `SourceSubsTest` 12 例
- RAR 选页 `selectPageNames` 替换为泛型 `internal fun <T> selectPages(entries, nameOf)`，`init` 与测试共用一份筛选+自然序实现（同名重复条目仍全部保留）；`RarArchiveTest` 6 例迁移到新函数
- 订阅缓存 TTL 判定抽 `FeedRepository.isFresh(cachedAtMs, now, ttlMs)` 并接入 `load`；新增 `FeedRepositoryTest` 5 例。判定加 `now >= cachedAtMs` 守卫：时钟回拨产生的未来时间戳按不新鲜处理（原式会永久命中缓存）

## [v0.13.408] - 2026-12-20

### 修复 / 测试

- 修复 RAR/CBR 同名重复条目被静默丢弃：`RarArchive` 改回直接在非目录 `FileHeader` 列表上筛选 + 自然序排序（恢复旧语义，同名条目全部保留）；`RarArchiveTest` 补同名保留用例
- RemoteClient 补 15 项测试：`joinUrl`/`absolutize`/`parseHttpDate` 提为 `internal`，新增 `RemoteClientTest` 覆盖 URL 拼接、相对链接归约、查询串/锚点、坏链接、三种 HTTP 日期格式；顺带修复 `parseHttpDate` 未设 GMT 时区导致 ISO8601 的 `Z` 被当本机时间（非 UTC 时区偏差，首跑测试暴露）

## [v0.13.407] - 2026-12-20

### 测试 / 优化

- 动画 WebP 头部检测补 13 项测试：新增 `WebpAnimTest`，覆盖 null/短包/非 RIFF/非 WEBP、VP8 静态帧/VP8L、VP8X 动画位 0/1、坏 chunk 长度不越界、奇数长度对齐步进；主代码未改
- RAR/CBR 条目筛选与自然序排序抽纯函数：`RarArchive.kt` 新增 `internal fun selectPageNames(names)`（复用 `ZipArchive.isImage` + `NaturalOrder`，目录判定仍按 `FileHeader.isDirectory`），新增 `RarArchiveTest` 5 例

## [v0.13.406] - 2026-12-20

### 测试 / 优化

- 多源选源纯逻辑补 13 项测试：`SourceResolver.kt` 的 `parseTimeMs`/`freshness` 增加可注入 `now`（默认当前时间不变），加权公式抽为 `internal fun score(...)`（权重 0.45/0.30/0.15/0.10 原样）；新增 `SourceResolverTest`
- 扩展宿主（mihon 区）首批 JVM 测试：`ChildFirstPathClassLoader` 抽 `PARENT_FIRST_PREFIXES`/`isParentFirst`，`MihonExtensionLoader` 抽 `resolveClassName`（相对类名补包名）；新增 `MihonClassLoadingTest` 4 例，行为不变

## [v0.13.405] - 2026-12-20

### 测试 / 优化

- OPML 导出纯逻辑补契约测试：新增 `OpmlParserTest` 7 例，覆盖 `build` 转义（`& " < >`）、同名分类合并为一个分组、空列表骨架、`isOpmlName` 扩展名矩阵（`.opml`/`.OPML`/`.xml`/`.opml.txt`/无扩展/带点目录）；主代码未改
- 热度统计归一化抽 `HotStats.normalize` 纯函数（口径与原实现一致），新增 `HotStatsTest` 5 例：空白折叠、大小写、中英混排、制表符换行、全角空格边界

## [v0.13.404] - 2026-12-20

### 修复 / 优化

- 「恢复阅读默认」连同状态栏、指示器开关一并复位：`resetReadingSettings` 全局删除列表补 `K_STATUSBAR`/`K_INDICATOR`（均为纯全局键）；`ReaderSettingsResetTest` 补用例
- WebDAV 地址增加保存前校验：`WebDav.Config.validate()` 纯函数（空地址 / 非 http(s) / 缺主机名各有明确文案），设置弹窗「保存并同步」「测试连接」先校验再走明文策略提示；`WebDavTest` +4

## [v0.13.403] - 2026-12-20

### 文档 / 维护

- **`docs/区域划分.md` 扩写**：区域总览表补源码/测试文件数与行数、代表性测试；新增 `2.1 改动后必跑的门禁项`（技术债、全量单测、`-Full` 的 lint 基线、区域校验、文档轮跳过）；新增「边界与依赖规则」（公共底座归属表、实测 10 条跨区 import 边、禁止的跨区访问、跨区契约引 CONTRIBUTING 条款）；新增「各区不变量与已知钉子」30 条（带文件行号 / CHANGELOG 出处）；新增 25 行「维护路由表」与「后续 30 轮选材对应表（v0.13.414–443）」（按 9 区域分配轮数，非翻译/上色域优先）

## [v0.13.402] - 2026-12-20

### 改进

- **CI 门禁补区域校验**：`.github/workflows/gate.yml` 的 `unit-test` job 在技术债检查后新增 `python3 scripts/check_areas.py` 步骤，区域划分校验在 CI 同样生效
- **备份合并待办过滤源已删记录**：`Backup.filterPresentSources` 纯函数按本机 `SourceStore` 的源 id 过滤备份中的下载待办，源已删的记录不再并入落盘；`Result.downloadQueue` 仍为过滤后实际并入条数
- **`cancelAll` 空取消不抬代次**：`DownloadQueue.cancelAll` 仅实际取消在途任务（`n > 0`）时才递增 `queueEpoch`，与 `cancelBySource` 一致，避免无谓作废在飞恢复

### 测试

- `BackupDownloadQueueTest` +3：源 id 集合为空全过滤、部分命中保留且保序、全部存在原样返回

## [v0.13.401] - 2026-12-20

### 改进

- **下载队列恢复与取消竞态防护**：新增队列代次 `queueEpoch`（`AtomicInteger`）与纯决策 `shouldApplyRestore`；`restoreAsync` 读盘前快照代次、锁内重建前复核，取消（`cancel`/`cancelAll`/`cancelBySource`）会抬代次使在飞恢复作废并以当前内存覆盖落盘，避免复活已取消任务
- **备份恢复弹窗显示下载待办数**：`Backup.restoreSummaryText` 纯函数统一拼装恢复完成文案；解锁态有待办时追加「下载待办 N 条已恢复」，锁定态只提示「下载待办已恢复」不报条数（与离线副本口径一致）
- **区域校验接入门禁**：`scripts/gate.ps1` 在技术债检查后调用 `scripts/check_areas.py`（`python` 缺失时兜底 `py -3`，都没有则提示跳过；校验失败退出 1），新增文件漏登记本地即挡
- **RSS 数字实体拒零码点**：`RssParser.codePoint` 改为 `cp <= 0` 判非法，`&#0;` 保留原文不再写入 NUL

### 测试

- `DownloadQueueTest` +2：代次一致应用恢复、代次变化放弃恢复
- 新增 `BackupRestoreSummaryTest` 5 项：无待办不显示、解锁态报条数、锁定态不报条数、0 缺失不显示、锁定态离线副本行不报数
- `RssParserTest` 补 `&#0;` 保留原文

## [v0.13.400] - 2026-12-20

### 文档 / 维护

- **新增 `docs/区域划分.md`**：按真实代码职责把全部源码（主包约 164 个顶层文件与子包、tachiyomi 兼容层、cpp、scripts/tools/docs/.github/.githooks、资源与 CI）划为 9 个区域（core / reader / library / source / mihon / translate / enhance / infra / qa），含区域总表、边界与依赖规则、各区不变量与已知钉子、维护路由表（症状→区域→文件）、以及后续每轮选材的区域声明约定
- **新增 `scripts/check_areas.py`**：只读扫描仓库，校验每个文件恰好命中一个区域规则，0 漏归 0 重归（支持 `--root` 与 `--list`）
- **入口链接**：README「项目结构」与 CONTRIBUTING 新增「代码归属」小节各加一行指向区域划分文档

## [v0.13.399] - 2026-12-20

### 改进

- **RSS 标题/摘要实体清洗补全**：`RssParser` 实体解码改单遍扫描：补 `&apos;`，支持十进制 `&#nnn;` 与十六进制 `&#xhh;` 反解（合法码点校验，越界/代理区/非法保留原文）；`&amp;lt;` 不被二次解码；正文 `content` 原样不清洗
- **下载队列恢复读盘移入 IO**：`attach` 改 `restoreAsync()`：读 `download_queue.json` 与源表在 `Dispatchers.IO` 协程内完成，内存搬运回对象锁，重入守卫防并发双恢复，完成后 `pump()` 接管
- **备份纳入下载待办**：备份 JSON 增 `downloadQueue` 段（记录列表），恢复时与本机待办经 `DownloadQueuePersist.merge` 按「源+章 url」合并（本机优先、过滤脏记录，不覆盖现有排队），`Backup.Result.downloadQueue` 回填新并入条数；旧备份缺段兼容

### 测试

- `RssParserTest` +3：`&apos;`/十进制/十六进制实体、越界与非法实体保留原文、`&amp;lt;` 不二次解码
- `DownloadQueuePersistTest` +4：`merge` 本机优先、并入新项、过滤脏记录、本机去重
- 新增 `BackupDownloadQueueTest` 4 项：待办编解码往返、脏/非在途丢弃、空数组、空清单

## [v0.13.398] - 2026-12-20

### 改进

- **下载队列待办持久化**：新增 `DownloadQueuePersist`（纯逻辑：`encode/decode/dedupe/restoreState/load/save`），队列中未完成任务（排队中/下载中）落盘到 `filesDir/download_queue.json`（`AtomicWrite`，坏 JSON/缺字段/未知状态/终态安全丢弃）；`attach` 时若内存队列为空则读盘恢复：按 `sourceId` 找回书源重建任务，中断在途重置为排队重新执行，源已删的条目跳过；`enqueue/cancel/retry/remove/clearFinished/pump` 收尾后刷新落盘
- **更新检查失败留痕去重**：追更与在线更新记录补业务键 `key = item.key`（`sourceId|bookUrl`），同书重复检查失败只留首条，与下载链路去重口径一致
- **清理文案口径**：两处「清除全部阅读进度」确认对话框补说明：崩溃/失败诊断日志不受影响，可在调试区单独清除

### 测试

- 新增 `DownloadQueuePersistTest` 8 项：往返、空/坏 JSON 容错、未知状态与缺必填字段丢弃、缺可选字段容错、终态不复活、RUNNING 恢复为 QUEUED、按源+章 url 去重
- `FailureLogTest`：`alreadyRecorded` 补 update 同 key / 不同 key 两例，去掉重复断言

## [v0.13.397] - 2026-12-20

### 改进

- **更新检查失败留痕**：追更（`UpdateWorker`）与在线更新（`OnlineUpdateWorker`）遇到源站检查失败时写 `FailureLog`（区域 `update`，消息「《书名》：原因」由 `UpdateFailureMessage.format` 统一生成，异常类名/兜底「请求失败」），`areaLabel` 补「更新」分组；源记录缺失/禁用仍跳过不计失败
- **失败记录去重**：`FailureLog.record` 增可选 `key`，同一区域同一 key 只保留首条（重复失败不再刷屏追加）；下载永久失败按「书名+章节地址」作 key；旧记录缺 key 字段正常读回
- **在线更新摘要边界钳位**：`OnlineUpdateSummary.compose` 入参非负化、`fresh` 收敛不超过 `checked`，杜绝「检查 0 部 · M 部有新章」等不自洽文案；现有七档文案逐字不变

### 测试

- `OnlineUpdateSummaryTest` +4：负计数、`checked=0, fresh>0`、`fresh>checked` 收敛、负 `failed`
- 新增 `UpdateFailureMessageTest` 3 项：异常消息（书名 trim）、空消息退回类名、异常为 null 兜底
- `FailureLogTest` +3 及映射断言：带 key 编解码往返、旧四字段行 key 为 null、`alreadyRecorded` 同区域同 key 去重、`update → 更新`

## [v0.13.396] - 2026-12-20

### 改进

- **在线更新检查摘要区分失败**：`OnlineUpdateSummary.compose` 纯函数按成功/失败/新章分档；源站全部失败时显示「检查 0 部 · K 部失败（稍后重试）」，部分失败追加在既有摘要后，无失败时文案逐字不变；不改 WorkManager 重试与通知
- **下载永久失败留痕**：`DownloadQueue` 任务进入永久 `FAILED` 终态时写 `FailureLog`（区域 `download`，消息含《书名》章节标题与错误原因，瞬时自动重试不留痕）；`FailureLog.areaLabel` 补「下载」映射，设置页失败记录可见
- **阅读器现场只消费一次**：`pendingScene` 在恢复流程读取后立即置空，防以后重开/重试路径二次套用旧 Bundle 现场

### 测试

- 新增 `OnlineUpdateSummaryTest` 7 项：空名单、全跳过、全失败、成功无新章、部分失败、有新章、新章加失败
- `FailureLogTest` +1：「download」映射为「下载」，既有映射与未知兜底不回归

## [v0.13.395] - 2026-12-20

### 改进

- **阅读器进程重建保留当前现场**：新增 `ReaderScene`（`encode`/`decode`/`matches` 纯编解码，容错坏串），`ReaderActivity` 在 `onSaveInstanceState` 写入当前书 key、章节下标、页下标与页内比例；进程被系统回收后重建且书 key 与入口章一致时优先用现场页号/比例恢复，普通打开与落盘进度恢复路径不变（跨章现场仍靠落盘兜底）
- **导入分类读索引移入 IO 线程**：SAF 导入路径把 `ComicCache.list` 读索引与重复候选分类并入既有 `withContext(Dispatchers.IO)` 块，书架条目多时不再于主线程解析索引 JSON
- **手动标签识别竖线分隔**：`parseManualTags` 分隔集补半角/全角竖线 `|`/`｜`，与自动标签口径一致，编辑标签提示文案同步

### 测试

- 新增 `ReaderSceneTest` 7 项：编解码往返（书 key 含特殊字符）、坏串/空串/段数不符/非数值/越界返回 null、比例夹回 [0,1]、无章目录 -1 接受、`matches` 拒绝不匹配或空书 key
- `ComicMetaTagsTest` +1：半全角竖线混合拆分去空白

## [v0.13.394] - 2026-12-20

### 改进

- **长按书籍可手动编辑标签**：书架长按菜单新增「编辑标签」，弹框预填当前标签（顿号分隔），可用逗号/顿号/分号增删，留空即清空；保存经 `parseManualTags`（拆 `, ， ; ； 、`、去空、忽略大小写去重保留首次大小写）写入 `ShelfMeta.setTags` 并刷新书架
- **标签拆分不再把斜杠当分隔符**：`ComicMeta.parseComicInfoTags` 收窄为 `, ， ; ； 、 |`，`Action/Adventure` 这类含斜杠的复合标签整体保留，不再被拆碎
- **导入当场提示重复副本**：SAF 导入前按确定性 id 与书架已有条目比对，重复候选不再交底层重复处理，汇总文案追加「（N 篇已存在）」，全部重复时直接提示「没有新导入（N 篇都已存在）」；首图指纹近重复比对仍留待去重流程

### 测试

- 新增 `ComicMetaTagsTest` 5 项：斜杠复合标签整体保留、手动标签混合分隔符拆分、空白清理、大小写去重保首次、空输入空列表
- 新增 `ImportControllerTest` 7 项：导入候选拆分/无已存在全保留/新候选顺序、「（N 篇已存在）」后缀、无新导入三种文案

## [v0.13.393] - 2026-12-20

### 改进

- **ComicInfo 的 Genre/Tags 回填书架标签**：`ComicMeta.enrichCache` 读 ShelfMeta 旧元数据，经 `parseComicInfoTags(genre, tags)` 按 `, ， ; ； 、 / |` 拆分去空、忽略大小写去重（保留首次出现大小写、标签内部空格不拆），再经 `mergeTags(existing, incoming)` 只追加不存在的新标签（已有标签顺序/内容原样保留，无新标签不写存储）；写入 `ShelfMeta` 的 `tags`
- **核实未落字段**：`ShelfMeta.Meta` 现有字段仅 collection/tags/title/author/privateBook/pinned，`Entry` 无卷号/语言字段；`volume`/`number`/`languageIso` 本轮不新增 JSON 字段（避免迁移兼容风险）；另盘点 `Pages.kt`/`ReaderSettings.kt` 阅读设置行与消费点，未发现新的「设置行存在但不消费」漂移（仅已知下线的预载键）

### 测试

- 新增 `ComicMetaTagsTest` 7 项纯 JVM：混合分隔符拆分去空去重、大小写去重保留首次大小写、已有标签保留追加、合并大小写去重、无新标签原样、空白输入空列表、Genre 与 Tags 合并
- `PrefsRobolectricTest` +3：双页（Boolean）书级覆写与全局隔离、覆写关/开休眠值保留、横屏方向为纯全局键（书级作用域下不产生 `bk_*` 键）；`ReaderSettingsResetTest` 方向键纳入「恢复默认」断言

## [v0.13.392] - 2026-12-20

### 改进

- **ComicInfo 规范书名回填索引标题**：`ComicMeta.enrichCache` 在 `info.title` 非空且 `ShelfMeta` 无用户手改覆盖、索引标题为空/仍是文件名占位/已是规范名时，经纯函数 `backfillTitle(entryTitle, shelfTitle, sourceName, infoTitle)` 回填 `Entry.title`；`ComicCache.updateMeta` 增可选 `title: String? = null` 参数（默认 null 兼容既有调用点）；不回写 `ShelfMeta`（用户覆盖命名空间）
- **首次左缘拖动调亮度改以系统当前亮度为起点**：`ReaderBrightness` 新增 `pctFromSystemBrightness(raw, max=255)`、`initialBrightness(windowValue, systemPct)`（窗口有效值 ≥0 优先 → 系统亮度归一化 → null 兜底 0.5f）；`ReaderActivity.onEdgeDrag` 用 `runCatching` 读 `Settings.System.SCREEN_BRIGHTNESS`（读不到走 0.5f）

### 核实记录（未改代码）

- 候选「移除未使用的 RxJava 1.x 依赖」**不成立**：`eu/kanade/tachiyomi/source/Source.kt`、`CatalogueSource.kt`、`online/HttpSource.kt`、`OkHttpExtensions.kt` 真实 `import rx.Observable`（extensions-lib 1.6 API 契约默认方法与 `Call.asObservable()` 扩展），`proguard-rules.pro` keep `rx.**`、`ChildFirstPathClassLoader` 含 `rx.` 父先前缀；删除会破坏扩展 APK 兼容与编译。已知刻意保留

### 测试

- 新增 `ComicMetaTitleTest` 6 项纯 JVM：占位回填、索引标题手改不覆盖、ShelfMeta 覆盖值不动、info 标题空白不回填、空索引标题回填、已规范名幂等
- `ReaderBrightnessTest` +5：系统档归一化与钳位（0/255/128、越界）、窗口值优先、窗口 -1 用系统亮度（用例最初误把 0..255 原值当百分比传入 128 断言 0.5f 失败，改为经 `pctFromSystemBrightness(128)` 归一后通过；全量 1938 项绿）、系统不可用兜底 0.5f、系统极值钳 0.02f/1f

## [v0.13.391] - 2026-12-20

### 改进 / 修复

- **阅读器手动亮度退出后保留**：左缘拖动调整的阅读亮度（窗口级覆盖，不改系统亮度）此前是会话内内存态，重进阅读器回到跟随系统。新增 `ReaderBrightness` 纯函数（`FOLLOW_SYSTEM=-1`、`followSystem`、`floatFromPct` 钳 `0.02f..1f`）；`Prefs` 新增 `reader_brightness_override`（Int 百分比 0..100，-1 跟随系统并清键），登记进 `Backup.ALL_GLOBAL_PREFS_KEYS`（被管理设置，不进保留白名单）；`ReaderActivity` 启动/回前台恢复、`onPause` 落一次盘（拖动中不逐帧写 SP）；`resetReadingSettings` 清单补该键与 `bright` 书级前缀；顺带修正亮度字段过期注释（`1f`→`-1f`）与 `Prefs` 一处挂错键的过期注释
- **下载失败瞬时网络错误自动重排一次**：`DownloadQueue.Task` 新增 `autoRetries`；`shouldAutoRetry(error, autoRetries)` 纯函数识别瞬时异常（IO 家族 DNS/连接/超时/SSL/中断、`FetchException` 消息首段 IO 类名、HTTP 5xx/429），`pump` catch 瞬时且 `autoRetries < 1` 时计数并回 `QUEUED` 重排一次，否则 `FAILED`；HTTP 4xx/`IllegalStateException`（规则失效/重定向环/解析失败）直接 `FAILED`；手动 `retry()` 清零重试计数
- **订阅更新失败原因清洗**：`SubscriptionReport.parse` 源名/原因 trim、原因内部空白折叠为单空格；`format` 空源名兜底「未命名源」、空失败原因兜底「无原因」

### 核实记录（未改代码）

- 夜间调光档位 `reader_dim_level` 本已持久化（`applyDim()` 读、设置滑杆写、备份清单已登记），评审「未持久化」不成立，仅黑色遮罩 View 本身退出即还原

### 测试

- 新增 `ReaderBrightnessTest` 4 项纯 JVM；`PrefsRobolectricTest` +4（默认 -1、写 60 读回、写 -1 清键、越界钳制）；`ReaderSettingsResetTest` +1（恢复默认后亮度回 -1）；`BackupSnapshotKeysTest` 新键钉入被管理键抽样
- `DownloadQueueTest` +6：超时首 true 次 false、DNS 瞬时、503/429 可重试 404/403 不重试、包装 `FetchException` 超时、`IllegalStateException` 不重试、手动 retry 清零
- `SubscriptionReportTest` +3：空白/换行清理、空原因兜底、空源名兜底

## [v0.13.390] - 2026-12-20

### 改进 / 修复

- **备份恢复提示缺失的离线副本**：`Backup.Result` 新增 `missing: Int = 0`；comicIndex 恢复抽为 `IndexRecord`/`IndexRestore`/`restoreIndexEntries(records)` 纯分拣函数（引用条目按原路径、离线副本按 `ComicCache.localFile`/目录判定）；恢复完成弹窗解锁态显示「另有 N 本离线副本备份记录了但本机没有文件，未恢复」（0 不显示；锁定态不报条数）
- **订阅更新结果按成功/失败分组**：新增 `SubscriptionReport`（`Line(name, ok, detail)`、`parse` 按 `✗` 前缀拆分、`format` 失败段置顶「失败 N 个」+逐条原因、成功段在后「成功 M 个」）；`OnlineActivity.checkUpdates` 收集结构化条目后走 `SubscriptionReport.format`，空列表回退「没有可更新的订阅」；后台串行更新与刷新逻辑不变
- **书源凭据头检测改精确白名单**：`ComicSource.hasSensitiveCredential` 由大小写不敏感子串匹配改为头名 `trim().lowercase()` 后全等匹配（cookie/authorization/proxy-authorization/x-api-key/api-key/apikey/x-auth-token/auth-token/x-access-token/x-token/token/x-secret/secret/x-password/password/passwd），值为空不算；`csrf-token`、`x-token-count` 不再误报；URL `user:pass@host` 检测不变

### 测试

- 新增 `BackupRestoreIndexTest`（4 项纯 JVM）：1 存在 1 缺失、全存在、全缺失、空列表
- 新增 `SubscriptionReportTest`（5 项纯 JVM）：混合失败置顶计数、全成功无失败段、全失败列清单、空列表安全、`✗` 前缀解析
- `ComicSourceTest` +6：`csrf-token`/`x-token-count` 反例、`X-API-Key`/`X-Auth-Token` 命中、空值不命中等

## [v0.13.389] - 2026-12-20

### 修复 / 改进

- **WebDAV 同步远端快照失败不再静默**：`SyncEngine` 抽出 internal suspend `fetchRemotes(names, myFile, fetch)` + `FetchOutcome`，`WebDav.get` 返回 null 与 `ProgressSync.decode` 返回 null 都计入失败；`Result` 新增 `failedRemote: Int = 0`，`summary()` 在失败时追加「N 台设备快照未读取」（锁定态 `summaryLocked()` 沿用审计口径不报条数）；单条失败仍跳过、其余快照正常合并
- **书源 JSON 复制含凭据时提醒**：`ComicSource.hasSensitiveCredential()` 纯函数检测凭据类请求头（cookie/authorization/token/secret/password/passwd/x-api-key/apikey）与 URL 内嵌 `user:pass@host`；`OnlineActivity` 单源复制命中时 `Feedback.warn`「可能含 Cookie/请求头等敏感信息，请勿随意分享」，导出全部对话框追加一行提醒（6 处剪贴板入口核实均已有复制提示；未做延迟清空）
- **多选态书架封面描述不再混入「✓ 已选/未选」**：`LibraryAdapter` 的 `badgeText` 加 `if (multi) "" else …` 守卫，与注释口径一致

### 测试

- 新增 `SyncEngineFetchTest`（5 项纯 JVM）：混合拉取/坏 JSON 计数、空白快照计失败、本机文件与非快照名忽略、全部有效、摘要带/不带「N 台设备快照未读取」
- `ComicSourceTest` +5：Cookie/Authorization 命中、仅 User-Agent 不命中、URL user:pass 命中、空源不命中
- `LibraryA11yTest` 补空 badgeText 不产生后缀断言

## [v0.13.388] - 2026-12-20

### 改进

- **书架条目补无障碍（TalkBack）语义**：新增 `LibraryA11y.coverDescription(title, isPrivate, isNew, badgeText, isGhost)` 纯函数（书名 → 私密 → 新书 → 无离线副本 → 角标进度，空书名兜底「未命名」）；`LibraryAdapter` 给封面设 `contentDescription`（多选态与可见角标口径一致），`new_dot`/`ghost_box`/`lock_badge` 装饰节点标 `IMPORTANT_FOR_ACCESSIBILITY_NO` 避免重复播报
- **邻页预取跨度收进 `DecodeSizing.prefetchSpan(lowRam)` 纯函数**：核实跨度本就按系统 `UiKit.isLowRam` 降档（低内存 1 / 普通 2，与 `PageLoader` 缓存预算同源），本轮把内联映射收进 `DecodeSizing` 单一来源；`PageAdapter` 构造参数由 `() -> Int` 改为 `Int`（构造时算一次，不每帧重算），三处消费点改读字段，`coerceIn(1,3)`/60% 守卫/边界裁剪不变；`Prefs` 中预载键注释口径同步修正

### 测试

- 新增 `LibraryA11yTest` 8 项纯 JVM：普通书、私密、新书、收藏位无离线副本、角标并入（已读 / 12/40）、空标题兜底、多状态顺序、空白角标省略
- `DecodeSizingTest` +3：低内存→1、普通→2、合法区间 1..2

## [v0.13.387] - 2026-12-20

### 改进 / 修复

- **下载队列失败任务可移除**：`DownloadQueue` 新增 `remove(id): Boolean`（只允许终态 FAILED/CANCELED/DONE 移除，在途 QUEUED/RUNNING 返回 false；移除前摘除并取消残留 job）；`LibraryActivity` 失败/已取消条目对话框新增「移除」按钮并刷新队列对话框
- **书架搜索作者兜底索引作者**：`ShelfSearch.shelfHaystack/shelfMatch` 新增可选 `entryAuthor: String = ""`，作者口径改为 `ShelfMeta.author.ifEmpty { entryAuthor }`（ShelfMeta 优先）；`LibraryActivity.matches` 增 `entryAuthor` 透传，`applyFilter` 取一次 `ComicCache.list` 索引快照按 `c.key` 查兜底作者。未刮削的本地 CBZ（ComicInfo Writer 只写索引 `Entry.author`）现在可按作者搜到
- **「预载 N 页」下线（占位开关从未接线）**：核实该键自 0.9.0 引入起 `PageLoader/PageAdapter/ReaderActivity` 均未消费（邻页预取由 `PageAdapter` 后台 `PageLoader.prefetch` + 设备自适应跨度、章级预读由 `ChapterPrefetch` 决定）；删除 `Pages.kt` 该设置行、`ReaderSettings` 的 `PRELOADS`/`preloadLabel`；`Prefs` 的 getter/setter 与 `Backup.ALL_GLOBAL_PREFS_KEYS` 中的 `reader_preload_pages` 保留兼容旧值/备份；`ReaderActivity.applyReaderSettings` KDoc 同步去除「预载」

### 测试

- `DownloadQueueTest` +3：FAILED 可移除、RUNNING/QUEUED 在途不可移除且 DONE 属终态可移除、未知 id 安全（首跑编译缺 `assertFalse` import，二跑测试断言与实现口径对齐后 1875 项全绿）
- `ShelfSearchTest` +2：Meta 作者为空时兜底索引作者可命中、两处都有作者时 Meta 优先
- `BackupSnapshotKeysTest` +1：`dormantPreloadKeyStaysInGlobalKeyListForCompat` 钉住下线键留在全局键清单

## [v0.13.386] - 2026-12-20

### 修复 / 改进

- **书架搜索支持按作者匹配**：`ShelfSearch` 新增纯函数 `shelfHaystack` / `shelfMatch`，`LibraryActivity.matches` 改走 `ShelfSearch.shelfMatch`，匹配字段为书名 / 显示标题 / 作者 / 合集 / 标签 / URI 末段（本地文件名兜底）；归一化复用 `ShelfSearch.norm`（大小写、全角/空白折叠），排除词 `-词` 对作者字段同样生效
- **离线缓存失败名单去重 + 长名截断**：`ImportController.formatOfflineFailureSummary` 先 `distinct()` 再去重展示，汇总数「有 N 个」与「等 N 个」按去重后总数；单个名字超 24 字符截为前 23 字符 + `…`（`OFFLINE_FAILURE_NAME_MAX = 24`），保留「（稍后再试）」主干与空名单返回空串

### 核实记录（未改代码）

- `ShelfMeta.Meta` 无 `series` 字段，仅纳入 `author`；搜索框 hint 文案改洞会触碰 lint baseline，暂不动
- 现有搜索用例与 UI 提示均未承诺按文件名搜索，URI 末段保留在 hay 中作兜底（行为不变）

### 测试

- `ShelfSearchTest` +5：作者大小写/多空格归一化命中、排除词对作者生效、书名/标签/合集不回归、书名为空仅作者命中、未知作者不妨碍书名命中
- `ImportControllerTest` +3：重复失败名去重、省略计数按去重后、长名截断带 `…`

## [v0.13.385] - 2026-12-20

### 修复

- **清进度/删书后残留总页数键**：`Prefs.clearProgress(bookKey)` 同步移除 `total_pages_<key>`；`clearAllProgress()` 清理前缀补入 `SyncEngine.TOTAL_PREFIX`（单一常量来源，`TOTAL_PREFIX` 改为 internal const）；私密书保留口径不变
- **离线缓存批量任务部分失败给出源名**：`ImportController.cacheAllOffline` 用 `failedNames` 收集失败源名（名称为空退化到源 url，再退化「未命名源」），部分失败提示改为带名单的 `formatOfflineFailureSummary`（最多列 5 个，超出用「等 N 个」省略，保留「稍后再试」主干）；全失败仍保留「检查网络」主干

### 文档 / 测试

- `Backup.ALL_GLOBAL_PREFS_KEYS` KDoc 写明「全仓任何新增全局键（含非 Prefs 包装类）必须同步登记本清单」；`SourceSubs.kt`、`PrivateShelfLock.kt`、`PageBookmarks.kt` 类头补注释指向清单
- `PrefsRobolectricTest` +2：`clearProgressAlsoRemovesTotalPagesKey`、`clearAllProgressAlsoRemovesTotalPagesKeys`
- 新增 `ImportControllerTest`（4 项）：空名单空汇总、部分失败只列失败源、全失败格式化名单、超 5 个省略

## [v0.13.384] - 2026-12-20

### 改进

- **自动缓存清理顺带回收孤儿副本**：`OfflineTrim.autoTrimIfEnabled` 在开关/限额检查通过后，先对 `ComicCache.orphans` 做一次被动回收（下载中跳过、写入不足 10 分钟跳过、只删索引外项），再按原策略清理超限的索引条目；私密书副本仍不触碰；返回值与诊断日志计入孤儿回收量（`orphan=…`），开关关闭/限额 ≤0 行为不变
- **跨设备进度同步合并写回补总页数**：`SyncEngine` 新增 `total_pages_<bookKey>` 落盘键；`localSnapshot` 从 `ComicCache` 条目 `pageCount` 采集 `total`（条目不在缓存时回退上次落盘值，未知保持 0 且编码省略）；`applyLocal` 仅在 `total > 0` 时写回，未知不覆盖本机已有值；远端条目缺字段时合并保留本机值
- **备份保留白名单改为与 Prefs 全量键机器核对**：`Backup.kt` 新增 `ALL_GLOBAL_PREFS_KEYS`（106 个全局键，按类别分组注释；前缀类进度键单列）；测试移除人工镜像清单改引用该常量，做双向断言（白名单 ⊆ 全局键；被管理键既在清单内又不进白名单）。纯核对基准，未接入恢复清理（方案 B 只写不删不变）

### 测试

- `PrivateShelfFilterTest` 新增 3 项：`autoTrim_purgesOrphanAndTrimsPublicOverLimit_keepsPrivate`、`autoTrim_disabled_leavesOrphanAndIndexedCopies`、`autoTrim_underLimit_stillPurgesOrphan_keepsIndexed`
- 新增 `SyncEngineTotalTest`（5 项：快照带 total、条目缺失回退 SP、未知 total 不清本机落盘值、applyLocal 落盘、未知 total 编码省略）；`ProgressSyncTest` 新增 `remoteMissingTotalKeepsLocalTotal`
- `BackupSnapshotKeysTest` 新增 `globalKeyListHasNoBlankOrDuplicateMembers`，改造 `managedKeysAreNotRetained`

### 核实记录（未改代码）

- 评审候选「删单章按整书目录清离线增强产物」经核对 `OfflineEnhanceStore`/`OfflineEnhanceWorker`/`ComicCache.keyOfEntry` 后不成立：在线章节每章 `origin` 唯一 → `id = md5(origin)` 各自独立 `md5(comicKey)` 目录，删章只清本章产物，现有「只删这一章」弹窗口径属实

## [v0.13.383] - 2026-12-20

### 修复

- **`ComicCache.clear()` 清空缓存绕过统一清理**：bulk 清空原先只删条目与文件，翻译队列条目与离线增强产物全残留。现在锁内收集条目、删文件、落盘空索引，锁外逐条 `purgeBookArtifacts`（清 `TranslateQueue` + `OfflineEnhanceStore`），不在缓存里的书队列条目不受影响
- **删书时持 `ComicCache` 对象锁做磁盘删除与 SharedPreferences 读写**：`remove(ctx, id)` 去掉 `@Synchronized` 改为显式 `synchronized(this)` 只包索引/文件/索引落盘与待清理条目收集，`purgeBookArtifacts`（队列 SP 读写、产物目录递归删除）移到锁外执行，批量删 N 本时不再阻塞其它线程读书架；`removeByOrigin`/`removeFor` 仍保留自身同步段（内在锁可重入），返回语义不变
- **备份保留白名单补漏并全量反向核对**：按 `Prefs.kt` 全量键名核对，补入遗漏的凭据键 `cloud_profiles`（云端 LLM 多套配置 JSON，含 API key；白名单 20 → 21 个）；KDoc 写明核对日期与「被管理键不收（全局设置/进度/书源/统计等）」口径

### 测试

- `ComicCacheRobolectricTest` 新增 1 项：`clear` 后缓存内书的队列条目与增强目录被清、未缓存书的队列条目保留、索引归零
- `BackupSnapshotKeysTest` 新增 2 项：白名单 ⊆ 人工核对的真实全局键清单（防拼错/臆造键）、抽样被管理键（全局设置/进度/书源/统计）不在白名单；已知键清单纳入 `cloud_profiles`

## [v0.13.382] - 2026-12-20

### 修复

- **删副本的其它入口漏清翻译队列与离线增强产物**：此前只有「删书」「去重」两处清；体检移除失效条目、缓存页单本删除、批量删离线副本、按来源删章等走裸 `ComicCache.remove` 的路径都不清。现在把联动清理下沉到 `ComicCache.remove` 成功分支（`purgeBookArtifacts`：按 `keyOfEntry` 清 `TranslateQueue.remove` + `OfflineEnhanceStore.clearFor`），`removeByOrigin`/`removeFor` 均经此自动覆盖；`LibraryActivity` 里原来的两处专属 helper 与 `removeFor` 里重复的 `clearFor` 收敛删除
- **离线预增强写一半被杀会留下 `.tmp` 残片**：`OfflineEnhanceStore.save` 压缩失败分支早退前不删临时文件（确定性泄露）；另进程在 rename 前被杀也会留半截 `.tmp`（读取端只认 `.jpg` 不会误用，但一直占磁盘并被计入占用）。现在失败分支先删 tmp，并新增 `sweepOrphanTmp(ctx)` 在离线增强排期启动前扫一遍离线根目录、只删 `.tmp` 残片（保留 `.jpg`/`.rejected`/Qc 报告）
- **备份保留白名单落成常量清单**：`Backup.SNAPSHOT_RETAIN_KEYS`（引导/权限标记、设备绑定与 SAF 授权、运行时间戳与上次结果摘要、凭据与私密校验共 20 个真实 prefs 键，逐项对照 `Prefs.kt`），`keysToRemoveForSnapshot` 增加默认 `retainKeys` 参数；仍不接入恢复流程（保持「只写不删」）

### 测试

- `ComicCacheRobolectricTest` 新增 2 项：按 id 删书清掉该书队列条目与增强目录、别书原样保留；按 origin 删章只清该章条目与产物
- `OfflineEnhanceStoreTest` 新增 2 项：`sweepOrphanTmp` 只清 `.tmp` 保留落盘页与 rejected 标记；根目录不存在幂等返回 0
- `BackupSnapshotKeysTest` 新增 4 项：`SNAPSHOT_RETAIN_KEYS` 非空无空白无重复、20 个已知键均在集合内、默认白名单下保留键不进清理集、非白名单本机多余键进清理集

## [v0.13.381] - 2026-12-20

### 修复

- **上色客户端通用错误提示对空白响应体仍拼悬空冒号**：`serverSkipReason` 通用分支（其它非预期 HTTP 状态码）改为复用 `probeFailureReason` 同一套判定与截断：body 去空白后为空 →「服务端返回 HTTP N（无响应内容）」，非空截断 120（原 80 与「测试连接」的 120 对齐）；`-1`/`204`/`428`/`400`/`413`/`503` 分支文案不变
- **清理重复副本后遗留该书离线预增强产物**：`deleteDuplicates` 删副本成功后除 `TranslateQueue.remove` 外，同步 `OfflineEnhanceStore.clearFor(this, key)` 清掉该书目录下的增强页 jpg、`.rejected` 标记与 Qc 报告（`doRemove` 走的 `ComicCache.removeFor` 内部原本已清）；书不存在时为空操作，只删该书目录不误伤别书
- **备份恢复「只写不删」口径显式化**：确认恢复时只写入备份里有的键、本机新增的偏好/进度保留旧值（不按快照反删，因偏好键空间混杂全局设置/每本进度/运行态/凭据，没有可枚举的被管理键注册表，反删风险大）。恢复确认框补一句说明；`Backup.importJson` KDoc 写明口径与取舍；新增 `keysToRemoveForSnapshot(localKeys, backupKeys, retainKeys)` 纯函数作为将来真快照改造的可测接缝（当前刻意未接入恢复流程）

### 测试

- `ServerColorizeBackendTest` 新增 1 项：通用分支空白 body 不出悬空冒号（`(500, "   ")`、`(500, null)`），非空保留原因
- 新增 `OfflineEnhanceStoreTest`（Robolectric）2 项：`clearFor` 只清该书保留别书、清理不存在的书幂等
- 新增 `BackupSnapshotKeysTest`（纯 JVM）6 项：`keysToRemoveForSnapshot` 清理集/保留白名单（运行态、引导标记、设备 id、凭据、PIN salt/hash）/备份已含键保留/空集/去重

## [v0.13.380] - 2026-12-20

### 修复

- **重复副本批量删除后翻译队列残留死条目**：`LibraryActivity.deleteDuplicates` 删副本成功后按 `ComicCache.keyOfEntry(e)` 联动 `TranslateQueue.remove`（删失败不清，留给 Runner 自愈）；`doRemove` 与新 helper `purgeTranslateQueue(bookKey)` 共用。「取消收藏」只清收藏位、不删文件，刻意不动队列
- **译文缓存键只区分「有无跨页上下文」、不区分上下文内容**：跨页上下文（上一页末两句原文→译文）会拼进译文 prompt，但旧缓存键只记 `h`，同一句原文在不同前序上下文下会命中另一上下文产出的旧译。现在把上下文压成稳定短摘要（FNV-1a 32 位十六进制）拼进变体前缀 `h<digest>`：无上下文场景键与旧版逐字节一致（老缓存继续命中），有上下文的按内容隔离
- **上色「测试连接」提示两处小瑕疵**：响应体为空/全空白时不再拼出悬空冒号（改为「服务端返回 HTTP N（无响应内容）」），超长原因仍截断 120；地址格式提示改为与实际判定一致的「地址要以 http:// 或 https:// 开头」（同步更新 `docs/云端上色自建指南.md` 排错表对应行）

### 测试

- `PageTranslatorCacheVariantTest`：签名更新到新 `cacheVariant(ver, history, suffix)`，新增 `historyDigest` 稳定性/隔离/组合用例（空上下文键与旧版逐字节一致、不同上下文不互命中、带后缀组合稳定）
- `ServerColorizeBackendTest` 新增 2 项：空响应体去掉悬空冒号、保留原因并截断 120

## [v0.13.379] - 2026-12-20

### 修复

- **书正在翻译队列里跑时，阅读器「整章翻译」会对同一本书并发双写**：两个执行器同时写同一 `task.json` 与译文记录，断点/进度可能错位。现在 `TranslateQueueRunner` 暴露 `currentBookKey` 与 `isRunningBook(key)`，阅读器启动章节翻译前若发现队列正在跑同一本书，就直接提示「这本书已在批量翻译队列里，无需重复开始」并拒绝再起第二个执行器（队列在跑别的书照常放行）
- **反向：队列跑到阅读器正在整章翻译的书时也跳过**：`ReaderActivity.chapterTranslatingKey` 进程级信号记录正在整章翻译的书 key（章节任务 finally 清空），`runAll` 对每条目开跑前查重，命中则跳过该条目（保持「等待中」、不移出队列，继续下一本）
- **队列与阅读器两侧的保活服务互相误停**：`TranslateKeepAliveService.start/stop` 改为引用计数，计数 0→1 才启动前台服务、1→0 才真正停止，一侧收尾不再把另一侧还在跑的保活服务停掉
- **章节翻译的进度/通知仍用本轮 `processed` 口径**：断点续跑时显示虚低（16 页续跑只显示 5/16）。现在与队列一致改用累计 `cursor` 口径（`TranslateQueueRunner.queueDoneFor(t)` 提为 public 复用）

### 测试

- `TranslateQueueStatusTest` 新增 5 项（纯 JVM）：章节翻译仅队列在同书时拦截、队列仅章节翻译在同书时跳过、通知页数取 cursor 不取 processed、保活引用计数增减夹非负

## [v0.13.378] - 2026-12-20

### 修复

- **书架删书后翻译队列残留死条目**：`LibraryActivity.removeOffline` 删本地副本成功后，按 `comic.key`（与入队 `bookKey` 同口径）调用新增的 `TranslateQueue.remove` 同步清掉队列条目；执行器跑到书源已删、无法重建的条目时也先移除再报错，不再长期留成「失败 · 书上找不到这本书」的死条目
- **书页数变化后队列 `total` 仍是入队快照**：成功写回时用执行器实际页数（`t.total`）刷新条目总页数，进度显示不再错位
- **上色服务端「服务忙」503 端侧直接跳过整页**：`ServerColorizeBackend` 对「503 且文案以『服务忙』开头」做有界退避重试（最多重试 2 次，间隔 1s → 2s，只重发推理 POST、不重复上传参考页；被中断则恢复中断标志并走原 skip 路径）；其它 503（模型未就绪 / 上色失败）与 428/413/204/400/网络错误不重试；重试耗尽仍 busy 时仍原样提示「服务忙：…」
- **队列读写入口收口**：`TranslateQueue.load/save` 收窄为 `internal`，新增加锁只读入口 `snapshot(ctx)`，Runner 三处直读改走 `snapshot`，不再绕过锁

### 测试

- `TranslateQueueTest` 新增 3 项（Robolectric）：remove 存在条目删除并落盘、remove 不存在无变化、remove 后 update 不重建条目
- `ServerColorizeBackendTest` 新增 4 项：busy 503 重试两次后成功（`/colorize` 共 3 次）、连续 busy 有界重试后仍 skip 且文案原样、非 busy 503 不重试、`isBusy503` 判定边界

## [v0.13.377] - 2026-12-20

### 修复

- **翻译队列 abort 后前台保活服务停不掉**：`v0.13.376` 的收尾归属判定把「abort 已把 job 置空」也算成「不是本次任务」，`finally` 被跳过，`TranslateKeepAliveService.stop` 永不调用，通知栏一直挂着。现在 `shouldFinalizeJob` 对 `current == null`（abort 认领且无新任务接管）返回 true，由本次收尾停掉保活服务；`runAll` 循环守卫改为显式判断 `job !== me || me?.isActive != true`（不复用收尾判定，避免 abort 后旧任务继续翻剩余条目）
- **保活通知的页数/剩余页数是「本轮」口径**：断点续跑时实时通知只显示本轮翻的页数（16 页续跑显示 5/16），「还剩 N 页 · 约 M 分钟」用 loop 开头的旧快照算（续跑已翻页不计、失败条目没翻的页永远算在剩余里，整轮不动或虚高）。现在进度回调用累计 `cursor`（与队列 `done` 同口径），每本开始时按最新队列快照算剩余页（未完成条目 `total - done` 之和，终态条目不占剩余）
- **上色服务端推理排队无上限、无限等待**：`colorize_server.py` 新增准入控制——在途 + 排队总名额 `MAX_INFLIGHT = 2`，超上限的新请求不排队直接回 503「服务忙：已有请求在排队，请稍后再试」；拿到名额后等推理锁最多 `LOCK_WAIT_TIMEOUT = 30` 秒，超时释放名额回 503「服务忙：等待超时，请稍后再试」，不再进入推理。428/413/204 等前置校验仍在排队前完成
- **App 端「服务忙」503 文案被套前缀**：`serverSkipReason` 对「服务忙」开头的 503 原样透出，其余 503（模型未就绪 / 上色失败等）保持「服务端暂不可用：…」

### 测试

- `TranslateQueueStatusTest` 新增 5 项：`remainPagesFor`（空表、全未完成、续跑已翻不计、终态不占剩余、done>total 不为负）
- `ServerColorizeBackendTest` 新增 1 项（3 条断言）：busy 503 原样透出、非 busy 503 带前缀、null 兜底
- `tools/colorize_server_test.py` 新增 `ServerBusyAdmissionTest` 3 项（名额满 503 且不进推理、等锁超时 503 且不进推理、正常 200 且名额释放可续进），合计 **48 项全过**

## [v0.13.376] - 2026-12-20

### 修复

- **队列「停止/清除」后立刻再点「开始」会误伤新任务**：旧协程的 `finally` 原先无条件停保活服务并清 `currentIndex`，abort 后马上重新开始时会把新任务的保活服务停掉、索引清零。现在 `start()` 以 LAZY 方式先登记 Job 再启动，协程体捕获自身 Job，`finally` 只在「当前 job 仍是本次任务」时才收尾；`runAll` 的循环退出、状态写回与收尾通知也做同样的归属判断（写回只认从 RUNNING 回写，不覆盖新任务/已有终态）
- **队列读-改-写竞态与无谓重写**：`TranslateQueue` 的 `update/enqueue/clearFinished/clearAll/pending/hasRunning/reconcile` 全部在进程内锁里串行化（主线程构建设置页与 IO 协程不再互相覆盖丢更新）；无实际变化时不写 SharedPreferences（`reconcile` 以前每次构建设置页都全量重写）

### 测试

- `TranslateQueueStatusTest` 新增 2 项（`shouldFinalizeJob` 同引用才收尾、`mayWriteBackFrom` 只认 RUNNING 基线）
- `TranslateQueueTest` 新增 2 项（无残留 running 时对账不改条目；并发 update 标完成 与 reconcile 30 轮不互相覆盖丢更新）

## [v0.13.375] - 2026-12-20

### 修复

- **「清除全部译文」不联动在途翻译队列**：点击确认时若队列正在跑，后台仍会逐页写译文/断点，出现「已清空但磁盘又长出新译文、通知栏还在跑」。现在先 `TranslateQueueRunner.abort()` 立即取消在途 Job（协作式取消归回 WAITING 而不是 FAILED/DONE），再清译文与队列条目；队列已被整体清空时 `TranslateQueue.update` 不再把条目重建出来，`runAll` 收尾也不再误弹「全部完成 · 0 本」
- **进程被杀后队列条目残留「运行中」**：重启后到再次点「开始」之前界面一直显示「▶ 运行中」，实际没有执行器。新增 `TranslateQueue.reconcileStaleRunning()`：执行器未运行时把残留 RUNNING 回落 WAITING 并标「已停止（可继续）」（保留已翻进度）；执行器在跑时原样返回，不会把在跑条目闪成已停止。设置页队列行与队列对话框统一走 `TranslateQueue.reconcile()`

### 测试

- `TranslateQueueStatusTest` 新增 5 项（残留 RUNNING 对账回落并保留 done、非 RUNNING 不变、在跑时不改、空队列不补发完成通知 / 非空补发）
- `TranslateQueueTest`（Robolectric）新增 3 项（队列清空后 update 不重建条目、对账落盘为 waiting、在跑时对账不改写）

## [v0.13.374] - 2026-12-20

### 修复

- **上色服务端连接失败被报成「服务端返回 HTTP -1」**：`ServerColorizeBackend.post()` 把网络异常记成占位码 `-1`，`serverSkipReason` 原先落进 else 拼出「服务端返回 HTTP -1：Connection reset / 连接超时…」，把「连不上 PC」错报成「服务端返回了状态码」。现在 `-1` 单独分支报「连接服务端失败：<原因>」，参考页上传失败日志同样不再出现 `HTTP -1`
- **上色服务端对挂起/半开客户端没有读超时**：`Handler` 设 30 秒 socket 读写超时（只约束单次 socket 读写系统调用，不影响两次 IO 之间的冷加载/推理耗时），超时由基类收尾关连接，不再让一个不再说话的客户端永久占住线程
- **更多对话框里残留字面 Markdown 星号 `**`**：GlossaryActivity（2 处）、LibraryActivity（2 处）、ImportController（3 处）、NetErrors（明文策略提示）、OnlineActivity（2 处）、Pages（OCR / 压缩离线副本 / 远程添加 3 处）共 13 处纯文本展示文案去掉 `**`。UpdateChecker 里剥 Release 正文 Markdown 的常量保留

### 测试

- `ServerColorizeBackendTest` 新增 1 项：传输失败（`-1`）不再出现 `HTTP -1`、带原因文本与兜底文案
- `tools/colorize_server_test.py` 新增 1 项：挂起客户端（只发头不发 body）在超时后被关连接，随后同端口正常请求仍 200；合计 **45 项全过**
- 新增 `UserFacingTextStarTest`：静态扫描 `app/src/main/java` 的字符串字面量，防回归字面 `**` 再进入用户可见文案

## [v0.13.373] - 2026-12-20

### 修复

- **上色服务端提前回包不读请求体会让客户端 Connection reset**：`/colorize` 无参考页（428）、缺参数（400）、模型未就绪（503）、未知路径（404）等分支在 `_body()` 之前就回包并关连接，HTTP/1.1 下未读完的请求体会触发内核 RST 把响应冲掉。新增 `_drain_body()`，这 6 个提前回包分支回包前先按 Content-Length 把请求体读完丢弃再关连接。真机验证：超 8MP 页面预览不再报「HTTP -1：Connection reset」，改为正确弹出「页面过大（超过 800 万像素）」
- **AI 上色预览结果对话框横屏 720p 下「知道了」被挤出屏幕**：图片高度由固定 70% 屏高改为「屏高 − 220dp 预留（标题/说明/按钮/边距）」与 70% 屏高的较小值
- **翻译队列断点续跑完成后 done 只计本轮页数**：队列条目写回的 done 改用执行器的 cursor（含快进跳过的已有译文页），16 页的书跑到 11 页停止、续跑翻完剩余 5 页后记为「完成 16/16」，不再缩成「完成 5/16」
- **队列对话框里被停止的条目只显示「等待中 · N 页」**：抽出 `TranslateQueue.statusTail()`，WAITING 且带 message 时显示「已停止（可继续） · 已翻 11/16 页」（未翻过则只显示 message）
- **清除全部译文确认框文案带字面 `**`**：去掉 AlertDialog 不渲染的 Markdown 星号

### 测试

- `TranslateQueueStatusTest` 新增 11 项（`queueDoneFor` 首次完成 / 中途停止 / 续跑完成 / 续跑后再停 / 越界夹取；`statusTail` DONE / FAILED / RUNNING / WAITING 三种情形）
- `tools/colorize_server_test.py` 新增 3 项（428、缺 book 400、未知 POST 路径 404 分支回包前排空 body），合计 **44 项全过**

## [v0.13.372] - 2026-12-20

### 修复

- **术语表版本号去掉取模截断**：`GlossaryStore.version` / `composeVersion` 原先把书级术语文件的内容哈希压到 0..99999 再拼版本（理论碰撞会让两条不同术语表得到同一个缓存键）；改为内置版本占高 32 位、完整 32 位内容哈希占低 32 位（Long）。旧缓存键（`v<旧数字>`）与新键字符串永不重合，旧译文自然失效重译、不会误命中
- **云端 LLM / 彩云翻译会吞掉协程取消**：`cloudLlmOnce` 的 `catch (Exception)` 与 `caiyunOnce` 的 `catch (Throwable)` 之前先单独捕获 `CancellationException` 原样重抛（与已修的 gtx / 整章路径口径统一）
- **Google gtx 兜底连接不释放**：`HttpURLConnection` 改为 try/finally `disconnect()`，与云端 LLM / 彩云 / 云端 OCR 的断连口径一致
- **云端 OCR 端点配置重复时会连撞同一 URL 两次**：`cloudOcrEndpoints` 结果保序去重（LAN/WAN 配成同一地址时不再先 3s 再 12s 白等一轮）
- **上色服务端「页面过大」改独立状态码 413**：此前 `/colorize`、`/set_ref` 超 8MP 都回 400，App 端把 400 一律报成「编码异常」；现在超限回 **413**，App 端单独映射为「页面过大（超过 800 万像素）」，与编码异常分开。`/colorize` 解码失败分支补齐 `_close_after()` 收尾
- **两个在途守卫协程结束后未清引用**：单页翻译 / AI 上色预览的 Job 在 finally 里置空，不在 Activity 上长期挂着已完成 Job

### 改进

- **设置页加「翻译诊断日志」开关**：翻译分组内的低调开关（默认关），排查 OCR / 译文问题时不用再改 SharedPreferences

### 测试

- 新增 `GlossaryStoreVersionTest` 碰撞边界用例（同余哈希 100_000 与 0、负哈希、内置版本高位区分）
- 新增 `CloudLlmAssemblyTest` 3 项（硬/软失败记账分流、鉴权冷却与传输三次退避、全硬错误聚合口径）
- 新增 `TermMaskerPropertyTest` 5 项（往返还原、非术语段保留、占位符与 legend 一一对应、同句重复术语、空串/空术语表）
- 新增 `ServerColorizeBackendTest.oversizedPageMapsToSizeErrorNotEncodingError`（413 映射页面过大、400 仍归编码异常）
- `tools/colorize_server_test.py` 新增 2 项（`/colorize` 8MP 上限 handler 桩测回 413 且未触发推理；参考页 LRU 并发逐出后局部引用存活），合计 **41 项全过**；`test_fix_stdio_sets_replace_errors` 测试后还原进程级流设置

## [v0.13.371] - 2026-12-20

### 修复

- **云端 OCR 文本与本机路径归一化口径不一致**：云端 OCR 结果原先只 `trim()` + 判空，装饰符（`>` `|` `^` `` ` ``）、纯标点、中文译文层噪声会一路进译文与缓存；现在云端块与本机路径走同一套闸门（清理噪声 → 判有内容 → 判含假名），抽成纯函数 `MangaOcr.normalizeCloudText`
- **「翻译本页」连点会并发两路翻译**：单页翻译入口增加在途守卫（上次未结束时提示「本页正在翻译中」），不再出现两路 OCR/翻译/落盘交错；「当前页已是译文覆盖时再点 = 切回原文」的分支保持在守卫之前，纯本地切换不受影响。整章入口沿用 `chapterJob` 同款口径
- **「翻译本页」取消被误报成失败**：`catch (Exception)` 前先单独捕获 `CancellationException` 关掉遮罩并重抛，退出阅读器/协程取消时不再弹「翻译失败」
- **「清除全部译文」后待翻译队列残留**：确认清除时一并清空翻译队列的持久化条目（此前译文与断点已删、队列里仍显示已完成/陈旧计数）；确认框文案同步说明
- **上色服务端 `/set_ref` 缺解码像素上限**：与 `/colorize` 页面路径同口径（8MP 上限），超限参考页回 400 且不进 LRU 缓存 —— 此前高压缩比 PNG 可解出几十 MP、按 H×W×3 常驻两个缓存槽位
- **上色服务端主动关连接的响应没带 `Connection: close`**：HTTP/1.1 keep-alive 下客户端可能复用这条即将被服务端关掉的 socket，下一个请求直接撞 EOF/RST；现在 `_close_after` 路径的响应显式下发该头
- **上色服务端日志编码**：启动时把 stdout/stderr 固定为 UTF-8 + `errors=replace`（Windows 下日志重定向到文件会回落 GBK，请求路径里含 GBK 外字符的日志会抛 `UnicodeEncodeError` 把请求打成 500）
- **上色服务端退出不再被在途推理拖住**：工作线程设为守护线程

### 改进

- **LLM 译文清洗热路径正则提成常量**：`LlmPrompt.stripPrefix` / `parseOutput` 的编号前缀、列表符、「译文：」前缀与 `<think>` 块正则不再逐行/逐次重建
- **「AI 上色预览」连点在途守卫**：预览协程提升为 Activity 字段并判活，避免并发两路上色与进度/结果弹窗叠加

### 测试

- 新增 `MangaOcrCloudOcrGateTest` 5 项（云端 OCR 闸门：装饰符清洗放行、纯装饰/纯标点/中文块/纯汉字丢弃、干净日文原样返回）
- 新增 1 项 `LlmPromptTest`（编号 + 列表符 + 「译文：」叠加前缀连续剥离）
- 新增 1 项 `TranslateQueueTest`（`clearAll` 整表清空含完成/失败/等待条目）
- `tools/colorize_server_test.py` 新增 12 项（合计 **39 项全过**）：`/set_ref` 成功/缺参/坏图/加载失败/超限 400 且不入缓存、`/status` 排序与未知路径 404、`/colorize` 加载失败 503、`Connection: close` 头（关连接/保活两路）、`_fix_stdio` 的 `errors=replace`

## [v0.13.370] - 2026-12-20

### 修复

- **多端点云端 LLM 混合失败时，整页降级被跳过**：v0.13.369 把各端点的「配置类硬错误」做了「任一即真」的聚合 —— 首选端点 401/403/404、备用端点只是 503/429/超时时，会被首选的硬错误连累，彩云与 gtx 降级整体跳过，这一页 0 条译文。现在改为**只有所有尝试过的端点都是配置类硬错误**才判定为配置问题、不降级（单端点 401 仍不降级；任一传输类失败或成功就允许降级）
- **OCR 文本清理对多颗行尾顿号/逗号不幂等**：`OcrText.clean` 的尾部句读正则每次只剥一颗（`これ、、、` 要调三次才干净），与「一次清理即可」的约定不符；改为 `+` 一次剥掉整串，与行首清理口径一致
- **Google gtx 兜底会吞掉协程取消**：上轮把「非 IO 异常只跳过本句」改对后，`CancellationException` 也落进了该分支被吞；现在先原样抛出取消
- **翻译队列外部取消后仍继续扫剩余条目**：作用域被取消时当前书异常被捕获后会 `continue`，把后面的书逐个标状态；循环顶部增加协程活跃性检查后即退出
- **「清除本书译文 / 清空全部译文」在目录不存在时没有作废内存快照**：提前返回发生在 `snap = null` 之前，失效窗口里快照仍持有旧页；现在先丢快照再判断目录

### 改进

- **服务端上色省内存**：去掉只写不读的参考页原始字节重复副本 `ref_bytes`（参考页只留解码后的像素数组）；`ensemble` 累加画布由 float64 改 float32（8MP 页省约 96 MB 峰值，8 个 seed 累加上限 2040 在 float32 精确范围内）；解码后增加 8MP 像素上限兜底（与 app 端 `MAX_SOURCE_PIXELS` 同口径，超限回 400，只挡畸形/直连请求）
- **测试卫生**：`ServerColorizeBackendTest` 每个用例前后清空进程级 `refUploaded` 标记，避免用例串扰

### 测试

- 新增 1 项 `OcrTextTest`（整串尾部顿号逗号一次剥掉且幂等）
- 新增 1 项 `PageTranslatorCacheVariantTest`（`cloudFatalAll`：全部端点都是硬错误才 fatal，混合/空列表不 fatal）
- `TranslateStoreSnapTest` 新增 1 项 `clearAllDropsSnapshotAndLoadsEmpty`，并改写 `contentFingerprintDetectsRewriteKeepingMtime` 为**等长**替换串 + 恢复 mtime，真正隔离内容指纹
- `tools/colorize_server_test.py` 新增 `StubEngineTest` 10 项（桩模型/桩处理器：多 seed 平均与全局量还原、异常路径 finally 还原、无参考页 `RefMissingError`、LRU 键一致、像素上限、隐藏 200/428/204/400/缺参分支），合计 27 项全过

## [v0.13.369] - 2026-12-20

### 修复

- **单句翻译的句子缓存键和批量翻译对不上**：单句快速路径固定按 `v0|原句` 查缓存，而批量路径的键带「术语版本 / 跨页上下文 / 风格后缀」前缀 —— 设了翻译风格（或停用了内置术语表）时，批量写回的译文单句路径永远查不到（白走一次网络）；反过来，风格后缀为空时写下的旧条目，在用户改了风格之后仍可能被单句路径命中、交出旧风格下的译文。现在两条入口共用同一套前缀口径
- **云端 LLM「鉴权/配置硬错误」标志是跨批次共享的字段**：并发翻两本书时，批次 B 的入口重置会把批次 A 刚置位的标志清掉（或反向交错），401/403/404 可能被误记成传输失败（错冷却端点 / 错退避），或反之被当成硬错误而跳过彩云与 gtx 降级。现在硬错误分类随本次云端尝试的结果返回，不再读共享可变字段
- **译文快照三处小毛病**：①指纹只有「写代数 + 路径 + mtime + 长度」，外部同毫秒、同长度改写不会失效 —— 补上文件内容哈希；②`manifest.json` 解析失败时把空表也缓存进了快照，坏文件被修好后仍一直返回空表，直到再写一次 —— 解析失败不再进快照；③「清除本书译文」/「清空全部译文」删目录后快照没有作废，可能按旧指纹读到已删页 —— 现在显式丢快照。快照命中时仍然跳过整份 JSON 解析，只多一次顺序读 + 哈希
- **服务端上色：畸形请求体与长连接错位**：`Content-Length` 非整数 / 负数 / 超过 64 MB，或请求体实际字节数不足（客户端中途断开），现在都回 400 而不是把半截 PNG 交给解码器；另外在没读请求体就提前回包的分支（缺 `book`、404、428 无参考页、503 模型起不来）关闭连接 —— HTTP/1.1 长连接下残留的 PNG 字节原本会被当成下一个请求的头解析，冲乱后续请求
- **Google gtx 兜底被单句异常连累整批**：某一句出现非 IO 异常（如畸形响应）时，原先把整批剩余句子一起跳过；现在只记本句失败、继续下一句，只有重试耗尽的网络 IO 异常才判定通道不通
- **翻译队列异常分支一律标「失败」**：外部作用域取消 / 主动停止导致异常上浮时，原先也会落 `FAILED`（界面显示失败、不会续跑）。现在识别协作式取消，退回「等待」并留「已停止（可继续）」，其余不可恢复异常才标失败
- **云端端点熔断状态并发读写**：`CloudFailover` 的失败计数 / 冷却表原本是裸 `HashMap`，手动「翻译本页」与后台整章队列并发进入时可能丢条目或结构损坏；现在读写方法统一加同步
- **异常上浮前补写句子缓存**：翻译执行器只在正常结束与取消时 `flushCache`，其他异常上浮会丢掉节流窗口（≤3 秒）内还没落盘的句子缓存；现在异常路径也补一次

### 改进

- **上色 `res` 档位真 GPU 复测（文档同步）**：在 RTX 5060 Laptop 8GB 上实测同一页 `res=448/512/576` 输出像素差异显著（448 vs 576 平均通道差约 6.1、34% 像素差 >10；512 vs 576 约 3.6 / 17%），非法值 640 按 576 处理且输出与 576 逐字节一致，确认三档真生效。同步修正自建指南里「`ensemble` 只能是 1 或 8」的口径（实际钳制 1–8，app 只发 1 或 8），并补充 8GB 卡显存占用提示（实测 576 推理时整卡占用约 7.8 / 8.15 GB）

### 测试

- 新增 2 项 `PageTranslatorCacheVariantTest`（共享拼键与变体前缀；云端硬错误状态码分类 401/403/404 vs 200/429/5xx）
- 新增 1 项 `CloudFailoverTest`（3 线程并发读写不损坏状态）
- 新增 3 项 `TranslateQueueStatusTest`（`CancellationException`→等待、`stopRequested`→等待、其他异常→失败）
- 新增 1 项 `GlossaryStoreVersionTest`（`composeVersion`：内置表版本与书级内容哈希都参与合成）
- 新增 2 项 `TranslateStoreSnapTest`（同 mtime 同长度改写靠内容指纹检出、坏 JSON 不缓存且修复后可重新加载）
- `tools/colorize_server_test.py` 新增 `BodyReaderTest` 7 项（缺长度/零长度/正常读取/非数字/负数/超上限/短读），合计 17 项 Python 单测全过

## [v0.13.368] - 2026-12-20

### 修复

- **保存一条自定义术语，整张内置术语表对这本书失效**：术语编辑区只列出「本书的自定义覆盖」，内置的两千多条根本不在里面；`GlossaryStore.saveOverrides` 却把「没出现在编辑列表里」当成「用户删掉了」，于是每保存一条自定义术语，就给全部内置词写上「停用」标记 —— 整本内置表瞬间不命中。现在只落用户真正编辑过的差异条目；显式停用（填日文、中文留空）照旧可用
- **改了术语译法，重翻整章却不生效**：翻译缓存键里的术语表版本号原来是 `内置版本 × 100 + schemaVersion`，而 `schemaVersion` 是格式常量（恒为 1），术语内容怎么改版本号都不动 → 每句都命中旧译文。现在版本号 = `内置版本 × 100000 + 书级术语文件内容哈希`，改/加/删任何一条都会让旧缓存失效、那句话重翻
- **服务端上色取不存在的参考页会抛 `KeyError`**：`get_ref` 原先不看这本书在不在缓存里就续命；并发下参考页刚被逐出时直接变成 500/503。现在查不到就走 428 控制流，app 照常重传后重试一次

### 改进

- **术语表每页重新读盘解析**：`version()` / `effective()` 每翻一页都要读一次书级术语 JSON 并解析、`effective()` 还要合并内置表两千多条再整体排序。现在加进程内快照（失效判据：路径 + mtime + 长度 + 内置版本 + 内容哈希），内容不变时一页只做一次字符串比对
- **翻译诊断转储、OCR 二次测量默认关闭**：`ocr_last.txt` 耗时覆盖写、`translate_dump.jsonl` 逐页转储、被丢弃 OCR 块的收集，以及给「第一遍几乎没认到字」的页再跑一遍 ML Kit 的二次测量（只进转储、不参与渲染），之前每页都在生产路径上跑。现在统一收进诊断开关 `Prefs.translateDiag`（默认关），需要复盘时打开即可；正常翻译/渲染结果不受影响
- **本机识别「0 气泡」不再无脑重试**：没配云端 OCR 时，ML Kit 认不到字基本就是这页真的没有文字（跨页插图、纯背景、网点扉页），重试只会再花一次 OCR + 等待；OCR 真失败/超时仍按原逻辑重试，配了云端 OCR 时也仍保留重试
- **气泡底色采样减少 JNI 调用**：`BubbleRenderer` 原来逐像素 `getPixel`（每个采样点一次 JNI 跨层调用），现在按行 `getPixels` 一次取一整行，采样点与结果不变；顺带补了空矩形守卫
- **服务端参考页缓存真正按「只留 2 本」的 LRU 工作**：文档一直写「LRU 留 2 本」，代码里却是无上限的 dict，切书越多内存涨得越多。现在改为 `OrderedDict` LRU（按书计、与质量档 `res` 无关、最近访问的续命），逐出不影响正在推理的那次请求（它持有局部数组引用）
- 翻译质检 `repair` 的正则提成常量，不再每次调用重建；`CjkWrap` 清掉一处不会被读到的死赋值；`RefPage` / `HueRef` 两处损坏的注释修正

### 测试

- 新增 5 项 `GlossaryStoreVersionTest`（改译法/加术语版本失效、内容不变版本稳定、保存后立即可见新译法、未写文件仍返回内置表）
- 新增 2 项 `TranslateGlossaryTest`（保存自定义术语不连带停用内置表、显式停用仍保留）；`DefaultGlossaryTest` 1 项适配新停用语义；`PrefsRobolectricTest` 新增 1 项诊断开关默认关/可往返
- 新增 `tools/colorize_server_test.py`（10 项纯逻辑单测：参考页 LRU 逐出序/续命/重复上传不占槽/逐出后局部引用存活/并发、`res`/`ensemble` 钳制、彩页判定）

## [v0.13.367] - 2026-12-20

### 修复

- **队列里点「停止」，正在跑的那本被标成「完成」**：`TranslateQueueRunner` 跑完一本就无条件写 `DONE`，包括用户按「停止」的情况；而队列只跑未终态的条目 —— 这本书剩下没翻的页从此再也不会被翻（界面上还显示「完成 37/158」），唯一的办法是重新入队从头再来。现在按执行器的真实终态落状态：取消退回「等待」并留一句「已停止（可继续）」（task.json 断点还在，再点「开始」就从断点续上）；停止后的通知也改成「已停止 · 完成 X 本 · 还有 Y 本可继续」，不再误报「全部完成」

### 改进

- **整本翻译越写到后面越慢**：`TranslateStore.savePage` 是「读全表 → 改一页 → 写全表」，`load()` 每页都把整份 `manifest.json` 重新解析一遍（500 页的书第 500 次写入要先解析前面 499 页的全部气泡几何+原文+译文）。现在加进程内快照（失效判据：写代数 + 路径 + mtime + 长度），写成功后直接预填快照；文件被外部改写或删掉仍会重新读盘
- **术语掩码每行都扫整张表**：内置表 2000+ 条，原来对每一行都跑整张表的 `contains` + `replace`（一页 10 行 = 2 万次子串搜索，真正命中的通常不到 10 条）。现在先用整批文本筛一遍（2000 次，与行数无关），逐行只在命中的那几条上替换，语义完全等价（长词优先 + legend/unmask 不变）；`entriesUsed` 同样改为整批查一次
- **句子缓存每页全量落盘**：原来每页都把上限 8000 条的句子缓存（约 1MB JSON）序列化写盘一次，`AtomicWrite` 还要先读旧文件比对。现在 3 秒内的多次写入合并成一次，整章结束/取消时 `flushCache` 补写最后一次。代价：进程恰在节流窗口内被杀，最多丢最近 3 秒的句子缓存（译文本身已逐页写进 `manifest.json`，不会丢）
- **Google gtx 兜底把整页预算烧穿**：国内网络下这个端点几乎每句必超时，原来每句各重试 3 次 × 8 秒 —— 一页 10 句约 4 分钟，直接吃穿 120 秒的单页预算、整页判超时。现在某一句彻底失败就放弃本批剩余句子（已成功的照常返回），最坏情况从 N×24 秒压到 24 秒
- **队列启动少解析一遍书目录**：`runAll` 一次性解析好的 `byKey` 之前算完没用上，`runOne` 内部又各自全表查一遍；现在传入复用

### 测试

- 新增 4 项 `TranslateQueueStatusTest`（取消→等待 / 失败 / 完成 / 非终态兜底）
- 新增 3 项 `TranslateStoreSnapTest`（写完即读、外部改写失效、清除后不读旧快照）
- 新增 4 项 `TermMaskerBatchTest`（只掩码本批出现的词、长词优先+还原、entriesUsed、空输入）

## [v0.13.366] - 2026-12-20

### 修复

- **服务端上色选「快」「标准」档永远 428**：app 上传参考页时不带 `res`，服务端按默认 576 存进 `(book, res)` 桶；`/colorize?res=448/512` 查不到同一个桶就回 428 → app 重传（还是 576 桶）→ 再 428，这本书每页都被跳过。现在参考页按「书」存一份（与 res 无关），四档质量共用
- **服务端上色的 `res` 档位根本没生效**：`cd_colorize` 的 `EVAL_SIZE` 是模块级全局量（`unletterbox` 的默认参数还在 def 时就固化成了 512），`/colorize` 收了 res 却从没传给推理，四档实际都跑 512。现在按 res 临时替换 EVAL_SIZE / LATENT / unletterbox 并在退出时还原，选「快 / 高 / 最高」才真的跑 448 / 576
- **服务端并发请求会同时推理**：`self.lock` 之前只护模型加载，注释写着「串行推理：单卡并发会 OOM」但扩散循环没持锁 —— 整本队列 + 预览并发时会同时占显存。现在锁包住整段推理循环
- **服务端上色永不自愈**：服务端 LRU 只留 2 本，书被挤掉后再上色会回 428；旧代码里 `ensureRef` 看到本地 `refUploaded` 标记就直接返回 true 不重传，第二次请求还是 428，这本书从此每页都跳过直到 App 重启。现在收到 428 先清掉本地标记再重传
- **「测试连接」可能卡三分钟**：探活 `/status` 与上色共用 180 秒读超时的客户端，现在探活用 8 秒超时的独立客户端

### 改进

- **服务端每页少解两次图**：原 `/colorize` 把同一张页解了 3 遍（彩页判定、校验、上色各一遍），现在解一次共用

### 测试

- 新增 2 项 `ServerColorizeBackendTest` 回归（428 清掉本地上传标记、清一本不误伤另一本）
- `tools/colorize_server.py` 协议冒烟（假 `cd_colorize`，不占 GPU）：res 切换/还原、按书参考页、推理持锁、428/204/400/200

## [v0.13.365] - 2026-12-20

### 修复

- **改「翻译风格」后旧译文不生效**：句子缓存的 key 里只有术语表版本与跨页上下文标记，没有风格后缀 —— 用户改了翻译风格再重翻，每句都命中后缀为空时的旧缓存，开关等于完全没生效（App 里也没有清句子缓存的入口）。现在把风格后缀的哈希写进缓存键前缀；后缀为空时不加任何标记，老缓存继续命中

### 改进

- **云端翻译多端点熔断真正接线**：`CloudFailover`（连续 3 次传输失败后指数冷却 90 秒→10 分钟、401/403/404 直接冷却 30 分钟、成功一次退一半、最近成功的端点排最前）早就有却一直是死代码，生产走的是 `cloudLlm` 里没有熔断的简版 —— 端点挂掉后每一页都要重新撞一次 connectTimeout（一章 158 页白等约 20 分钟）。现在 cloudLlm 的候选排序与失败记录全部走它，跨页跨书都记得住

### 测试

- 新增 14 项 `CloudFailoverTest`（轮转排序 / sticky / 三次熔断 / 指数冷却封顶 / 鉴权 30 分钟 / 成功衰减）与 4 项 `PageTranslatorCacheVariantTest`（空后缀向后兼容 / 后缀换键 / 稳定性 / 与 history 组合）

## [v0.13.364] - 2026-12-20

### 改进

- **参考页不再「取第一张合格彩页就停」，改为窗口内择优**：彩页基准色 / 发给服务端的参考图原来停在第一张合格页（通常是封面），而封面多是海报式插画、未必有角色。现在把窗口（前 8 页，重试时依次往后挪 8 页）扫完，按 `sat × col × 主体分`（整页中位饱和 × 高彩占比 × 人物主体分）选最高的一页；同分仍取靠前的页。基准色与参考图走同一个择优函数（不会取到两页），色板 schemaVersion 5→6，升级后每本书的基准会自动重取一次

### 修复

- **服务端上色的参考页重试窗口与端侧对齐**：原来步长/次数另写死为 4 / 4（窗口宽 8），相邻两次重试会重扫半个窗口，还可能把刚被彩度闸拒掉的同一页又送回来。改为直接复用 `PaletteStore.REF_PAGES` / `REF_MAX_TRIES`（步长 8、3 次，覆盖 0..23 页，与端侧一致）

## [v0.13.363] - 2026-12-20

### 修复

- **内置翻译模型下载完真校验内容了**：之前三个可下载模型的 sha256 全留空（没有可信来源，宁可不校验也不编造），下完只查大小 + 文件头。现在补上 HuggingFace LFS 指针里的官方 oid（Qwen2.5 1.5B / 3B、Qwen3 1.7B；同一份元数据里的 size 与清单 approxBytes 逐字节一致），下载完成自动比对，镜像/直连返回损坏或被篡改的文件会被当场删掉重下。本地自制的 Sakura 1.5B 没有官方哈希，仍只做大小 + 文件头校验

## [v0.13.362] - 2026-12-20

### 新增

- **本地翻译模型清单加 Qwen3 1.7B (Q4)**：比 Qwen2.5 1.5B 新的端侧候选（Apache 2.0，约 1.03 GB）。Qwen3 默认开 thinking，本地推理自动在 user 末尾加 `/no_think`（官方 soft switch），并在输出解析里兜底剥掉 `<think>` 块；导入匹配靠文件名与 1.5B 消歧

## [v0.13.361] - 2026-12-20

### 改进

- **本地推理对 Sakura 模型改用官方推荐采样参数**：temperature 0.1 / top_p 0.3 / frequency_penalty 0.1（防长译文退化），通用模型保持 0.2 / 0.95 不变。Sakura 官方 README 明确：不按它的推荐参数不保证与说明一致的质量

## [v0.13.360] - 2026-12-20

### 改进

- **适配 Sakura v2.0（Qwen3 基座）的 user-only prompt 格式**：新版 Sakura（`14B-Qwen3-v2.0beta1` 等）官方 prompt 没有 system message、术语表用 `原文->译文` 格式。现在按模型名/URL 自动识别（含 `v2` / `2.0` 走新格式），不再把 system 塞进模型没见过的 `<|im_start|>system` 段。云端翻译自建指南同步更新：权重表加 Qwen3 新版（8B v1.1 / 14B v2.0beta1）、v2.0 Modelfile 模板、官方推荐采样参数

## [v0.13.359] - 2026-12-20

### 修复

- **模型下载加镜像/直连兜底**：本地翻译模型原先只走 hf-mirror，镜像限流/抽风时下载直接失败（App 内又没有别的路，只剩"从文件导入"）。现在主源失败会自动切 huggingface.co 直连重试（反之亦然），断点续传的 `.part` 跨源保留，取消不会被误判成失败换源。英文 README 同步声明「界面暂为中文」

## [v0.13.358] - 2026-12-20

### 新增

- **译文 manifest 精修工具**：补上「手机出初稿 → 导出 manifest → PC 精修 → 回传重渲染」里缺的 PC 环节。`tools/manifest_refine.py` 支持列出/校验/按 TSV 替换表批量改/改单条译文，校验口径与 App 侧 `ManifestIo` 一致（schemaVersion、bookKey、坐标、长度），改过的页自动置空 rendered 触发重渲，原子写 + 备份。配套 `docs/译文精修工具.md`

## [v0.13.357] - 2026-12-20

### 新增

- **PC 上色服务端脚本 + 自建指南**：`tools/colorize_server.py` 按 `ServerColorizeBackend` 的协议实现 `GET /status`、`POST /set_ref`、`POST /colorize`（含 428/204/400/503 控制流、`(book, res)` 分桶缓存、多 seed 集成、懒加载避免探活等 90 秒），配套 `docs/云端上色自建指南.md`——上色现在和翻译一样「跑个脚本就能用」

## [v0.13.356] - 2026-12-20

### 修复

- **「应用内下载」授权后不用重下 27MB**：首次点「应用内下载」会引导开「安装未知应用」权限，之前授权回来点版本会把已下载校验通过的包清掉、白下第二遍。现在包留在下载目录，授权回来点版本直接安装；同时补上 sha256 校验，避免旧版本残留包（同大小不同内容）被误装成旧版。取消下载保留的断点也不再被清掉，「重新下载会接着下」名副其实

## [v0.13.355] - 2026-12-20

### 修复

- **「翻译失败记录」补上渲染失败留痕**：OCR / 翻译通道失败早就有记录（计入「翻译」分组），但气泡重绘失败一直是静默降级——页面只落文本、不画译文，失败日志里什么都没有。现在整章翻译和手动「翻译本页」两条路径都会记入「渲染」分组（如「重绘失败，本页只落文本（5 个气泡）」），设置页能对上号了

## [v0.13.354] - 2026-12-20

### 新增

- **应用内下载更新包**：「有新版本」弹窗新增「应用内下载」——不再跳浏览器开 Release 页。按设备 ABI 自动挑包（arm64 / x86_64），下载走 gh-proxy 镜像优先、GitHub 直连兜底（27 MB 的包国内直连实测只有 ~50 KB/s，镜像可达 MB/s 级），带进度/速度/取消，中断后重试从断点续传；下完校验 sha256 与精确大小，自动拉起系统安装器。资产里挑不出匹配 ABI 的包（32 位纯设备）时保持原有「浏览器下载页」路径

### 测试

- 新增 7 项 `UpdateCheckerTest`：资产解析（只认 `app-*-release.apk` 命名、缺字段容忍）、digest 剥前缀、按 ABI 选包（精确匹配 / 64 位兜底 arm64 / 32 位纯设备返回 null）、下载 URL 镜像顺序

## [v0.13.353] - 2026-12-20

### 优化

- **「翻译失败记录」弹窗的分组行显示中文**：原来直接拼落盘的英文 key，显示成「共 1 处 · translate 1」；现在映射成「翻译 1 · 断点 1 · OCR 1 · 渲染 1」，未知的 key 原样显示（以后新增分类忘了配映射也不会变成空白）

## [v0.13.352] - 2026-12-20

### 修复

- **「翻译失败记录」在真机上一直为空**：记录格式的正则收尾少写了一个反斜杠，JVM 单测能过，但 Android 的 `java.util.regex` 是 ICU 实现，不认字符类外的裸 `}`，直接抛 `PatternSyntaxException` —— `FailureLog` 类一初始化就失败，`record()` 的写入全部被静默吞掉，设置页永远显示「近 24 小时无」。现在补上转义，并把正则改为延迟编译：就算以后再写坏，也只影响解析，不会连累写入
- 新增单测 `linePattern_noBareClosingBrace`，专门挡住这类只在 Android 上暴露的正则退化

## [v0.13.351] - 2026-12-19

### 修复

- **阅读器顶栏被状态栏压住**：点屏幕中央呼出工具栏（或在阅读设置里打开「显示状态栏」）时，状态栏显示出来了，但窗口仍带着主题的 `FLAG_FULLSCREEN`，内容区从 y=0 开始 —— 顶栏书名与状态栏时间重叠。现在显示状态栏时清掉 `FLAG_FULLSCREEN` 并强制重新分发 insets 让内容让位；收回沉浸阅读时再挂回去，全屏不受影响

## [v0.13.350] - 2026-12-19

### 修复

- **云端构建的 APK 版本号修正**：release 工作流改为完整克隆（`fetch-depth: 0`），`versionCode` 恢复为真实提交数。v0.13.348 / v0.13.349 的云端包 `versionCode` 是 1，装有旧版本的用户覆盖安装会报 `INSTALL_FAILED_VERSION_DOWNGRADE`；产物校验新增 `versionName` / `versionCode` 断言，浅克隆会直接让构建失败
- **更新弹窗正文去掉 Markdown 符号**：`**加粗**`、`` `代码` ``、`[English](#english)`、`---` 不再原样显示，只保留更新要点
- **无直链模型不再误导下载**：Sakura 1.5B（自制量化）在列表里标为「无直链 · 用「从文件导入」」，点按直接提示去导入，不再弹「从 hf-mirror 下载」确认框再失败

### 测试

- 新增 5 项 `formatReleaseNotes` 用例：行内 Markdown 清理、标题 / 语言切换行跳过、分隔线截断、行数上限、空正文

## [v0.13.349] - 2026-12-19

### 新增

- 设置页「版本」行直接显示「有新版本 vX」（检查结果存 Prefs，升级到该版本后自动失效）
- 启动时的新版本提示可点击，点开直接看更新说明

### 改进

- 本地翻译模型下载：进度条 + 百分比 / 已下 / 实时速度；「取消」真正中断下载并保留断点；失败弹窗可「重试」从断点续传

## [v0.13.348] - 2026-12-19

### 新增

- **启动时静默检查更新**：每天最多查一次 GitHub Release（24 小时节流）；有新版本时在底部轻提示；可在 设置 → 关于 →「启动时检查更新」关闭
- **空书架「看示例漫画」**：内置 5 页自制演示图，不准备任何文件也能直接翻页体验阅读器
- **英文 README**（[README.en.md](README.en.md)）：海外用户可直接阅读

### 文档

- 下载说明补充国内镜像直链（`ghfast.top`）
- 使用指南 FAQ 新增「下载慢」「模型下载失败」两条

## [v0.13.347] - 2026-12-13

### 修复

- 检查更新时 API 直连失败会自动走 gh-proxy 镜像兜底

## [v0.13.346] - 2026-12-13

### 新增

- 设置页「版本」一行可点击，手动检查更新

### 修复

- 构建脚本 `fetch_llama.sh` 增加超时并按环境选择下载源，修复 release 构建卡死

### 测试

- 补充版本比较的误报 / 漏报边界用例

## [v0.13.345] - 2026-12-13

### 新增

- 首次导入成功后提示下一步怎么开读

### 文档

- 下载直链 + 面向用户的 Release 说明模板
- 补充「国内下载慢」的具体应对步骤

## [v0.13.344] - 2026-12-13

### 改进

- Release 包移除未使用的 ORT native 库，APK 减重约 33 MB（两个包各约 27–28 MB）
- 主题中散落的颜色字面量收敛到 `colors.xml` token

### 文档

- README 补充英文一句话简介，方便 GitHub 检索

### 构建 / CI

- CI 增加 Gradle 缓存，修复 Robolectric natives 拉取偶发失败
- lint job 补上官方 Maven 源切换与 Gradle 缓存

## [v0.13.343] - 2026-12-06

### 文档

- 新增 5 分钟快速上手指南

### 构建 / CI

- 推 `v*` tag 自动云端构建并发布 GitHub Release
- CI 修正触发条件并切回官方 Maven 源
- `fetch_llama.sh` 支持钉死上游 commit 与官方直连回退

---

更早版本见 [Releases](https://github.com/121922262006/miaoyue/releases)。
