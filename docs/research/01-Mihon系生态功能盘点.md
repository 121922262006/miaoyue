# Tachiyomi / Mihon 生态功能盘点（竞品调研 · 供「喵阅」参照）

> 来源以行内链接给出；网页内容仅作资料引用。「我的推断」单独标注。

## 1. Mihon（原 Tachiyomi）本体

| 模块 | 功能条目 | 来源 |
|---|---|---|
| 书架 | 分类 Categories；过滤（未读/已下/收藏/完成/已追踪/已开始/NSFW，可 include-exclude）；显示模式 + 下载角标；排序与拖拽排序；跳过被过滤章 | [library](https://mihon.app/docs/faq/library) |
| 阅读模式 | Paged RTL / LTR / vertical、Long strip、Long strip with gaps；可按单作品覆盖 Viewer | [reader](https://mihon.app/docs/guides/reader-settings) |
| 页面处理 | crop borders 裁边、split wide pages 宽页拆分、rotate wide pages、scale type（fit screen/width/height/stretch/original/smart）、缩放起点、自动放大宽图、平移宽图 | 同上 |
| 交互 | tap zones 五预设（Default/L 形/Kindle 式/左右/禁用）+ 反转（水平/垂直/两者）、音量键翻页+反转、长条两侧留白、滚动隐藏菜单灵敏度、双击缩放与禁用缩小、页面过渡动画、双击动画速度、模式与点击区提示、长按（设封面/复制/分享/保存/存独立文件夹） | 同上 |
| 显示/设备 | 旋转策略（Free/Portrait/Landscape/锁定）、背景色黑/灰/白/自动、全屏、刘海区显示、常亮、页码、E-ink 翻页闪烁 | 同上 |
| 预加载 | Paged 邻页预加载；Long strip 懒加载/预缓存仍是未实现 issue | [#779](https://github.com/mihonapp/mihon/issues/779) |
| 下载 | 单源**禁止并发**（防 IP 封）+ 最多 5 源并行；队列可拖动排序/取消；边读边下；Downloaded only；落盘 `downloads/源/作品/章(md5_6).cbz` + .nomedia | [downloads](https://mihon.app/docs/faq/downloads) |
| 更新 | Smart update 四条件（已开始/未完结/无未读章/预测到期）；Upcoming 日历；按分类排除；批量更新前告警；电池优化白名单 | [smart](https://mihon.app/docs/faq/updates/smart) |
| 历史/隐私 | History；Incognito mode（暂停记录）；Secure Screen；DNS over HTTPS；三安装器 Legacy/PackageInstaller/Shizuku | [library](https://mihon.app/docs/faq/library)、[settings](https://mihon.app/docs/faq/settings) |
| 备份 | `.tachibk`/`.proto.gz`：书架/章节/追踪/历史/分类/设置/扩展仓库；**不含**扩展、下载文件、自定义封面；自动备份；无云同步（官方建议 FolderSync）；第三方 Backup Viewer 可解 | [backups](https://mihon.app/docs/guides/backups) |
| 追踪 | MangaBaka·MAL·AniList·Kitsu·MangaUpdates·Shikimori·Bangumi·Hikka；单向 App→Tracker、离线补传；Komga/Kavita/Suwayomi 属 enhanced service，可双向同步本地章 | [tracking](https://mihon.app/docs/guides/tracking) |
| 迁移/扩展 | Source migration；扩展=独立 APK（`eu.kanade.tachiyomi.extension.<lang>.<name>`），仓库订阅=一个 index URL；官方不提供任何仓库，并警告第三方扩展拥有 App 全权限 | [extensions](https://mihon.app/docs/faq/browse/extensions) |
| 本地源 | 本机文件夹/cbz 作为 Local source，支持 ComicInfo.xml 与高级编辑 | [local](https://mihon.app/docs/faq/browse/local-source) |

官方认可 5 个分支：J2K、SY、AZ、Yōkai、Komikku（[forks](https://mihon.app/forks/)）。

## 2. 衍生版增量

| 分支 | 比 Mihon 多出来的 |
|---|---|
| TachiyomiSY | Latest/Feed 页（最多 5 源）；自动 webtoon 检测；MAL/AniList 推荐；Lewd 与追踪过滤；自定义源分类；动态分类；书库搜索引擎（排除词/引号精确）；合并多源同作；保存搜索；自动滚动；页预加载自定义 + 图片缓存大小；智能背景；内置 E-Hentai；**自动下载新章**（[#1292](https://github.com/jobobby04/TachiyomiSY/issues/1292)）；SY 专有设置进备份（[README](https://github.com/jobobby04/TachiyomiSY)） |
| Yōkai | 承 J2K：UI 重做、详情页按封面取色、**双页合并（平板）**、扩大工具栏、悬浮搜索、列表式分类、交错网格、动态分类、Recents 页、**Stats 统计页**、桌面动态快捷方式、**批量自动源迁移**、Material You、Android 12 自动更新；自身：NSFW/SFW 过滤、本地源读 ComicInfo.xml 的标题/话数/汉化组、修上游备份不兼容（[README](https://github.com/null2264/yokai)） |
| Komikku | Suggestions 全源推荐；**隐藏分类**；按封面自动主题色；Feed 支持全部源；大书库快速浏览；更新分组 + 带封面通知；**与追踪器双向进度同步**；已保存搜索 chips；全景封面；批量合并；迁移范围选择；**仓库启停**；Update Error 页 + to-be-updated 页；源搜索/NSFW 快速过滤；Feed 备份恢复；同步/恢复/更新进度横幅；自动装 App 更新（[README](https://github.com/komikku-app/komikku)） |
| Aniyomi | 漫画 + **番剧**二合一：mpv 播放器与完整播放器设置（手势/解码器/字幕/音频/自定义按钮）、本地动画源、追踪多 Simkl；阅读器额外有 32-bit color 解码（[README](https://github.com/aniyomiorg/aniyomi)、[reader](https://aniyomi.org/docs/guides/reader-settings)） |
| TachiyomiAZ / J2K | AZ 保留旧汉堡菜单 UI，且是唯一同时支持旧 `.json` 与 `.proto.gz` 备份的分支；J2K 是 Yōkai 多数 UI/功能的上游（[forks](https://mihon.app/forks/)、[backups](https://mihon.app/docs/guides/backups)） |

## 3. 服务端 / 多端方案

| 方案 | 解决什么 | 与手机端配合 |
|---|---|---|
| Suwayomi-Server（原 Tachidesk） | 用 JVM **直接跑 Mihon 扩展**的服务器：库/分类/自动更新/自动下载新章/离线/兼容备份/追踪/FlareSolverr 破 CF/OPDS+OPDS-PSE，WebUI·VUI·多桌面客户端，非 Mihon fork（[README](https://github.com/Suwayomi/Suwayomi-Server)） | 手机装 Suwayomi 扩展读服务器库 + Suwayomi tracker 同步进度（单向，反向需手动开 track 页） |
| Komga | 本地漫画/BD/杂志/电子书服务器：多模式 Web 阅读器、collections/read lists、元数据编辑与内嵌元数据导入、多用户+按库权限/年龄限制、REST API、OPDS v1/v2、Kobo/KOReader Sync、重复文件与**重复页检测移除**、CBL 导入（[README](https://github.com/gotson/komga)） | Mihon/Komikku 以 Komga 源 + enhanced tracking 双向同步本地章（[tracking](https://mihon.app/docs/guides/tracking)） |
| Kavita | 跨平台阅读服务器：cbz/cbr/zip/rar5/7z/图片 + epub/pdf；webtoon/连续/虚拟页阅读器；主题仓库；Collections/Reading Lists(CBL)/Want to Read；角色权限与 OIDC；元数据/评分/推荐走付费 Kavita+（[README](https://github.com/Kareadita/Kavita)） | 浏览器或第三方客户端；与 Mihon 侧同 Suwayomi 式 tracker 同步 |
| LANraragi | Perl+Redis 归档服务器：浏览器内直读压缩包、OPDS+PSE、Client API 供外部阅读器、标签命名空间/页级 overlay、插件自动导入元数据、重复扫描、JSON 备份导出（[README](https://github.com/Difegue/LANraragi)） | 可作为 Tachiyomi 系扩展的源（Komikku 列为内置支持），手机上直接浏览阅读 |

## 4. 扩展架构与源维护生态

- **怎么写（查到）**：Kotlin + OkHttp + Jsoup，每源一个 Gradle module（`src/<lang>/<name>`），`keiyoushi {}` DSL + `@Source` 注解，KSP 生成 name/lang/id/baseUrl；须实现 popular/latest/search/details/chapters/pages 六段；Filter 体系 Select/Text/CheckBox/TriState/Group/Sort；`ConfigurableSource` 存偏好、`UnmeteredSource` 给自建服务器源免限速、`UpdateStrategy.ONLY_FETCH_ONCE` 处理一次性源、`deeplink {}` 接浏览器 URL（[CONTRIBUTING](https://github.com/keiyoushi/extensions-source/blob/main/CONTRIBUTING.md)）。
- **怎么发版（查到）**：monorepo + CI 编译出各源 APK，索引推到 repo 分支；keiyoushi 现行索引用 protobuf `index.pb`（旧式 `index.min.json`），App 订阅该 URL（[repo](https://github.com/keiyoushi/extensions)）。
- **怎么发现失效（半查到）**：没有官方「源体检」服务。做法是 ①用户按 issue 模板报坏源 ②App 侧暴露更新错误（Komikku 的 Update Error 页）③规范强制「必需字段宁可抛异常、不要静默兜底」让坏源早暴露 ④Smart updates 压低请求量避免被封。**推断**：自动化可用性巡检是生态空白，正是规则引擎方案的机会点。

## 5. 可借鉴清单（本地优先 + 规则引擎 + 离线缓存）

| 做法 | 成本 | 判断 |
|---|---|---|
| 5 种阅读模式 + 单作品覆盖视图 | 中（阅读器起初就要抽象成 Viewer 策略） | **必抄**，及格线 |
| crop borders / split wide / rotate wide / scale type | 中低 | 抄，性价比高 |
| tap zones + 反转 + 音量键 + 长条留白 | 低 | 抄，纯配置 |
| 跳已读/过滤/重复章 + 阅读进度 | 低 | 抄，规则源尤其需要去重 |
| Smart update 四条件 + Upcoming 日历 | 中 | 抄思路，降抓取频率防封 |
| 下载队列（拖动/取消）+ 单源不并发 | 中 | 抄，离线体验核心 |
| 扩展=独立 APK + 仓库订阅 | 高 | **不抄**：无生态维护不动，规则源热更新更轻 |
| 备份（书架+进度+设置，不含文件）+ 自动备份 | 低 | 抄，本地优先刚需 |
| 追踪 / enhanced tracking | 中高 | 换成本地导出或 WebDAV 更划算 |
| 隐藏分类、封面取色、更新错误页、进度横幅 | 中低 | 抄，Komikku 的高性价比项 |
| Komga 重复页检测移除 | 中 | 本地库导入时值得做 |
| LANraragi 压缩包内直读 + 页级 overlay | 中低 | 与 cbz/zip 本地阅读天然契合 |

## 6. 声明

- **查到的**：第 1–4 节条目均出自上列官方文档 / README / issue。
- **我的推断**：① Mihon 的动态取色（Material You）等外观项未逐条比对官方文档，各分支可能不一致；②「自动下载新章」我仅在 SY 语境确认（#1292），Mihon 本体应以「边读边下」为主；③ 源可用性自动巡检属生态空白。
