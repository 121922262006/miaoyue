# 喵阅 UI 专项 · 现状问题 → 目标对照表（v0.13.460 P0）

- 核实日期：2026-12-22
- 核实范围：公开仓库工作树 `app/src/main/java/com/dsh/comic/`、`app/src/main/res/layout/`、`app/src/main/res/values*/`、`app/src/main/res/drawable/`
- 核实方式：只读源码 + 对照 `docs/screenshots/baseline/`（日间 01–10、夜间 11–20）；本轮未改任何源码 / 资源 / gradle，未做任何 git 写操作，未联网。
- 批次口径（本对照表沿用）：**P0 v0.13.460**（结构性：insets、头图、导航图标、模型弹窗、尺寸 token）／**P1 v0.13.462**（阅读体验打磨：书架层级、空态、阅读器底栏、设置行、译文气泡）／**P2 v0.13.464**（语义徽标、日间校对、大屏适配、无障碍）。
- 目标 token 锚点：间距 4/8/12/16/20/24dp；圆角 卡片 16 / 封面 12 / 弹窗 20 / 胶囊 999 / 小标签 6；字号 页面标题 24 粗 / 分组标题 13 粗 + 字距 0.04 / 行标题 16 / 行值 14 / 副标题 12 / 徽标 11；图标统一 24dp 线性（stroke 2dp）；语义色用于状态徽标；正文对比度 ≥ 4.5:1、大字 ≥ 3:1，日夜都验。

---

## 一、结论先行

20 条逐条回源码核实的判定汇总（详细证据见第三节对照表）：

| 编号 | 一句话判定 | 成立度 | 批次 |
|---|---|---|---|
| 1 | 书架头图从 y=0 起铺，未消费状态栏 inset，标题被状态栏压住 | 成立 | P0 |
| 2 | 封面角标在源码中锚定**右下**，"贴顶边被裁"无源码证据；封面内容被裁来自 centerCrop + 高度策略 | 部分不成立 | P1 |
| 3 | 头图 250dp + 标签行 48dp + 搜索框 40dp，首屏封面被挤压 | 成立 | P0 |
| 4 | 进度表达三套并存：页码行 / 进度胶囊 / 阅读日期（头图），网格卡片另有页码角标 | 成立 | P1 |
| 5 | 三处"+"形态并存属实，但「＋」chip 实为**新建合集**入口，与导入入口不是同一动作；截图位置需复核 | 部分成立 | P1 |
| 6 | 空态说明 13sp 灰字且拼接长提示；次级动作是纯文字链接，触控区小 | 成立 | P1 |
| 7 | 阅读器顶栏未显式消费状态栏 inset，依赖 decorFitsSystemWindows 分支；baseline 未见裁切，需真机复核 | 部分成立（待确认） | P0 |
| 8 | 底栏混排：3 枚状态芯片 + 3 组图标文字动作，样式层级不统一 | 成立 | P1 |
| 9 | 页码两套样式：底栏 `page_info` + 常驻浮层 `page_overlay` 胶囊 | 成立 | P1 |
| 10 | SeekBar 未自定义 thumb，16dp 高、左右 padding 0 贴边；"thumb 偏大"需真机量测 | 部分成立（待确认） | P1 |
| 11 | 设置行高下限 56dp，副标题行自然撑高；未见独立高行硬编码，密度偏低主要来自分组留白与 22dp 图标 | 部分成立 | P1 |
| 12 | 图标风格混杂：58 个图标 55 个面性填充、仅 3 个线性；导航四图标均为面性 | 成立 | P0 |
| 13 | 右侧长值两行折行；分组标题用弱化色，与页面标题层级弱 | 成立 | P1 |
| 14 | 模型弹窗纯文本列表、长句折行，无状态徽标 / 颜色 / 尺寸列；选中仅 ✓ 前缀 | 成立 | P0 |
| 15 | 圆角口径分散（弹窗 20 / 卡片 8 / 按钮 22·24 / 芯片 100 / 角标 9dp），未对齐 token；底部操作按钮分散 | 成立 | P0 |
| 16 | 译文渲染路径有底块 / 圆角 / 内边距，但底色采样自页面、透明度与圆角未走 token；失败兜底路径只落文本无气泡底 | 部分成立 | P1 |
| 17 | 仓库无 `res/values/dimens.xml`；字号 / 间距 / 圆角散落在代码与布局硬编码 | 成立 | P0 |
| 18 | 源码日 / 夜两套色板齐全；规划稿"只有夜间截图"基于更早截图，baseline 已含日间；日间对比度仍待巡检 | 成立（源码侧） | P2 |
| 19 | 语义色（ok/warn/err/info）已定义但界面用得极少，状态反馈不统一 | 成立 | P2 |
| 20 | 无大屏 / 横屏 / 折叠屏适配资源；网格列数为固定整型，不随屏宽变化 | 成立（证据缺失） | P2 |

---

## 二、硬编码普查

### 2.1 统计口径与命令

- 范围：`app/src/main/java/`（251 个 `.kt`）与 `app/src/main/res/`（116 个 `.xml`）；不含测试目录、不含 `mipmap` 位图。
- 计数命令（PowerShell，`Select-String` 正则）：
  - 字号：`setTextSize` 调用；`COMPLEX_UNIT_SP` 出现次数（与 setTextSize 一一对应）。
  - 尺寸：代码内 `dp(` 换算调用次数；布局 XML 内 `dp"` / `sp"` 后缀出现次数（按文件拆分）。注意 `\bdp\b` 在数字连写（如 `16dp`）中不构成词边界，故统一按后缀 `"dp"` / `"sp"` 计数。
  - 色值：正则 `0x[0-9A-Fa-f]{8}` 与 `#[0-9A-Fa-f]{6}`。
  - 无障碍：解析 `layout/` 下全部 `<ImageView>` / `<ImageButton>` 开标签，检查标签内是否含 `contentDescription`。
- 口径说明：色值计数**包含**注释、哈希常数、压缩包签名、像素位运算；下文"UI 相关色值"已把这几类剔除后单列。

### 2.2 总体结果

| 类别 | 代码（.kt） | 布局 / 资源（.xml） |
|---|---|---|
| 文本尺寸 | `setTextSize` **53** 次；`COMPLEX_UNIT_SP` **53** 次 | 布局内 `sp` **79** 行（按文件加总，见 2.4） |
| 间距 / 尺寸 | `dp(` 换算 **322** 次 | 布局内 `dp` **394** 行；全 res（含 drawable 图标 24dp 宽高声明）`dp` **490** 行（见 2.4 分文件） |
| 硬编码色值字面量 | **49** 处（含注释 / 哈希 / 位运算；UI 相关见 2.3） | **114** 处（其中 `colors.xml` 60、`themes.xml` 3、`values-night/colors.xml` 28，其余为 drawable / 布局内字面量） |
| 尺寸资源文件 | — | **无 `values/dimens.xml`**（`Test-Path` = False） |
| 缺 `contentDescription` | 代码动态创建的图标未逐一普查（列入 P2 无障碍） | 34 个 ImageView / ImageButton，**0 个漏标**；其中 **9 个**显式 `contentDescription="@null"`（导航四项等，TalkBack 不播报标签） |

### 2.3 代码内 UI 相关硬编码色值清单（已剔除哈希 / 签名 / 像素位运算 / 注释）

| 文件:行号 | 色值 | 用途 |
|---|---|---|
| `ArticleActivity.kt:89-91` | `#EDEDED` / `#1A1A1A` / `#121212` / `#FFFFFF` / `#9A9A9A` / `#7A7A7A` | WebView 文章页 fg/bg/sub 日夜色，未走资源色板 |
| `Feedback.kt:149` | `0x66000000` | 反馈浮层半透明黑底 |
| `LibraryAdapter.kt:92` | `0xE6FF7A59` / `0x99000000` | 多选角标底色（选中 / 未选） |
| `LibraryAdapter.kt:111` | `0xB3000000` | 阅读中角标半透明黑底 |
| `LibraryAdapter.kt:258` | `0x66FFB300` | 搜索命中高亮底色（`HIGHLIGHT_BG`） |
| `LibraryAdapter.kt:261` | `0xB3247A4B` | "已读"角标半透明绿底（`FINISHED_BG`） |
| `ReaderActivity.kt:2124` | `0xCCFFFFFF` | 阅读器某段文字色 |
| `ReaderActivity.kt:3547` | `0xFF000000` | 阅读页黑底（与 `@color/item_page_bg` 重复口径） |
| `ReaderOnboarding.kt:39` | `#99000000` | 引导遮罩半透明黑 |
| `Pages.kt:2077` | 由 hex 字符串解析为 `0xFF000000` 基底 | 色板 / 标签取色，非直接 UI 配色 |

> 注：`LibraryAdapter` 角标底（`0xE6FF7A59`、`0x99000000`、`0xB3000000`、`0xB3247A4B`）与语义色 `ok/warn/err/info` 体系不一致，是 P2 状态徽标收口的重点。

### 2.4 布局 XML 内硬编码 dp / sp 分文件计数

> 口径：按后缀 `dp"` / `sp"` 匹配；一行内多次出现只计一行。下表为各文件行级计数，与 2.2 加总值可能有 ±10% 内的行重复误差，不影响"尺寸未走 dimens 资源"的结论。

| 布局文件 | dp 次数 | sp 次数 | 备注 |
|---|---|---|---|
| `activity_library.xml` | 122 | 17 | 头图 250dp、标签行 48dp、导航 56dp、网格 padding 10dp、卡片 margin 6dp 等 |
| `activity_reader.xml` | 54 | 10 | 顶 / 底栏 padding、芯片 32dp、动作项 44×46dp、SeekBar 16dp |
| `activity_remote_add.xml` | 70 | 22 | 来源表单页 |
| `dialog_onboarding.xml` | 27 | 14 | 首启引导弹窗 |
| `activity_remote.xml` | 31 | 4 | 来源列表页 |
| `activity_feed.xml` | 20 | 3 | 订阅流页 |
| `item_comic.xml` | 22 | 2 | 封面 190dp、卡片圆角 8dp、角标 10sp、书名 13sp |
| `activity_open_file.xml` | 10 | 2 | 文件接收页 |
| `item_article.xml` | 11 | 3 | 订阅文章条目 |
| `item_remote.xml` | 9 | 3 | 来源条目 |
| `item_chapter_header.xml` | 4 | 1 | 章节头 |
| `item_page.xml` | 4 | 1 | 阅读页失败占位 13sp |
| drawable 图标（58 个 `ic_*.xml`） | 各 1（24dp 宽高声明） | 0 | 图标声明尺寸，非间距 |

### 2.5 语义色使用普查

- 定义：`values/colors.xml:33-36`（`ok #3DBE7B` / `warn #F0A93B` / `err #EF5B4C` / `info #4A9DF0`）；`values-night/colors.xml:24-27`（夜间对应值）。
- 代码引用：`Feedback.kt:42-45`（OK / ERR / WARN / INFO 浮层）；`ReaderActivity.kt:1982`、`ReaderActivity.kt:2021`（仅 `warn` 用于状态文字）。合计 `ok:1 / warn:3 / err:1 / info:1`。
- 资源引用：`themes.xml:15`（`colorTertiary=@color/info`）、`themes.xml:25`（`colorError=@color/err`）、`drawable/dot_unread.xml:4`（`@color/info`）。
- 结论：除反馈浮层与一个未读圆点外，书架角标、模型下载状态、翻译失败态等均未使用语义色，状态反馈口径不统一。

---

## 三、现状问题 → 目标对照表

> 证据列格式：`相对路径:行号`。"源码现状体现"只描述源码能证实的部分；截图观感与源码不符处已标注。

### 书架 / 空态

#### 1. 顶部「继续阅读」头图区被裁切，标题被状态栏遮挡 —— 成立 · P0

- 源码证据：
  - `res/layout/activity_library.xml:19-27`：`CollapsingToolbarLayout` 固定 `android:layout_height="250dp"`（`:22`），`app:titleEnabled="false"`（`:27`），整幅封面 `continue_cover`（`:32-36`）铺满。
  - `res/layout/activity_library.xml:45-66`：左上标题 `LinearLayout` `layout_marginStart="16dp"`、`layout_marginTop="12dp"`，未预留状态栏高度；`app_title`（`:55`）17sp 粗体。
  - `java/com/dsh/comic/LibraryActivity.kt:538-543`：页面运行时只补了 `UiKit.padBottom`（导航栏避让），**没有**对顶部状态栏 inset 做 padding / 消费。
  - `res/values/themes.xml:39-40`：`statusBarColor=@color/bg_header`、`windowLightStatusBar=false`。
- 源码现状体现：头图根节点从 y=0 开始绘制，12dp 上间距落在状态栏区域内；有阅读记录时头图 250dp（`LibraryActivity.kt:2836` 附近 `setHeaderHeight`），品牌字与副标题被状态栏压住（对照 `baseline/01_shelf_day.png`：副标题一行几乎贴在状态栏下沿）。
- 目标：顶栏正确消费状态栏 inset（不裁切标题）；头图改为固定高度横向卡片，安全区内边距对齐 token（页面水平边距 16dp）；日 / 夜各验一遍。
- 批次：**P0 v0.13.460**。

#### 2. 封面卡片上的「第 1 / 12 页」贴在封面顶边被裁 —— 部分不成立 · P1

- 源码证据：
  - `res/layout/item_comic.xml:79-89`：页码角标 `badge` 的 `layout_gravity="end|bottom"`，`layout_margin="5dp"`，`paddingHorizontal="6dp"`、`paddingVertical="2dp"`，10sp —— **锚定右下，不是顶边**。
  - 左上 `lock_badge`（私密，`:55-66`）、右上 `new_dot`（新书橙点，`:69-76`）是封面仅有的两个顶边视图，均非页码；无第三个顶边角标。
  - `java/com/dsh/comic/LibraryAdapter.kt:102-114`：阅读中角标文案为 `${last + 1}/$total`（`:110`），底色 `0xB3000000`（`:111`）；已读为"已读"（`:105-106`）。
  - `res/layout/item_comic.xml:28-34`：封面 `cover` `scaleType="centerCrop"`，占位 `bg_cover_ph`；`item_comic.xml:31` 固定 `layout_height="190dp"`，实际高度由 `LibraryAdapter.kt:219` 起 `applyCoverHeight` 按列宽 3:4 重算。
- 源码现状体现：源码里不存在"贴顶边"的页码角标；截图封面顶部那行页号属于封面位图本身（测试页自带标题），被 centerCrop 裁切的是封面图内容，而非角标。规划稿"角标贴顶边"在源码中**不成立**；"封面内容被裁切"成立，根因是 centerCrop + 高度 / 列宽策略。
- 目标：封面圆角 12dp；角标统一为小标签 6dp 圆角、11sp 徽标口径；进度表达收敛（见第 4 条）。
- 批次：**P1 v0.13.462**。

#### 3. 头图区约占屏 1/3，网格被挤到折叠线以下，首屏只看到一行多封面 —— 成立 · P0

- 源码证据：
  - `res/layout/activity_library.xml:22`：头图 `250dp`。
  - `res/layout/activity_library.xml:206-215`：标签行 `tab_row` `layout_height="48dp"`。
  - `res/layout/activity_library.xml:370-380`：搜索框 `shelf_search_box` `layout_height="40dp"`（默认 `visibility="gone"`）。
  - `res/layout/activity_library.xml:478-484`：网格 `grid` `padding="10dp"`。
  - `java/com/dsh/comic/LibraryActivity.kt:2836`：无阅读记录时头图收到 124 / 168dp；`:2841` 有记录时 `setHeaderHeight(250)`。
- 源码现状体现：有阅读记录时，头图 + 标签行 + 搜索条合计约 338dp 起，竖屏首屏网格仅露出一行多封面（对照 `baseline/01_shelf_day.png`、`shelf.jpg`）。
- 目标：头图改固定高度横向卡片（继续阅读 1 张、可滑动），保证首屏可见 ≥ 2 行封面；组间距 12dp。
- 批次：**P0 v0.13.460**。

#### 4. 进度表达三套并存：「进度 0%」胶囊 / 「阅读日期 …」/「第 1 / 8 页」 —— 成立 · P1

- 源码证据（头图 `continue_row`，`activity_library.xml:96-168`）：
  - 页码行 `continue_page`：`:122-133`，12.5sp，文案"上次读到 第 x / y 页"。
  - 进度胶囊 `continue_pct`：`:143-150`，`bg_pill_accent`，内边距 9dp / 3dp，11.5sp。
  - 阅读日期 `continue_date`：`:158-166`，11.5sp，`on_media_dim`。
  - 网格卡片另有页码角标 `badge`（`item_comic.xml:79-89`，`LibraryAdapter.kt:108-111`）。
- 源码现状体现：同一阅读进度在头图用"页码 + 百分比 + 日期"三种口径同时表达，网格卡片又重复一套页码角标；信息层级冗余。
- 目标：卡片信息层级统一为 书名 14sp 单行省略 + 细进度条 + 页码小字；去掉"进度 0%"胶囊与"阅读日期"混用（日期如需保留，降为副标题 12sp）。
- 批次：**P1 v0.13.462**。

#### 5. 「+」入口重复：左上小胶囊、空态大圆图标、主按钮三处 —— 部分成立 · P1

- 源码证据：
  - 合集行「＋」chip：`java/com/dsh/comic/LibraryActivity.kt:2155-2169`，`MaterialButton` outlined 样式，`text="＋"`，14f，点击 `collections.createEmpty()` —— 这是**新建合集**入口，不是导入漫画入口。
  - 空态大圆图标：`java/com/dsh/comic/UiKit.kt:444-459`（76dp 圆形底 + 34dp 内部图标）。
  - 空态主按钮：`java/com/dsh/comic/LibraryActivity.kt:1529-1533`，`stateCard` 动作"选择漫画文件夹"，图标 `ic_add_folder`。
  - 次级文字链接：`LibraryActivity.kt:1535-1536`，"看示例漫画"；渲染于 `UiKit.kt:494-501`。
  - 另外设置页还有两个导入入口：`java/com/dsh/comic/Pages.kt:1345`（"导入漫画文件"）、`Pages.kt:1347-1348`（"扫描手机上的漫画"）。
- 源码现状体现：三处"+"形态并存属实；但规划稿说的"左上小胶囊"在当前源码对应合集行 `＋` chip（标签行下方，`LibraryActivity.kt:2120-2127`），其功能是新建合集，与空态"选文件夹"不是同一动作。三处是否应合并、合并到哪，需主代理对照截图复核。
- 目标：空态合并重复"+"；说明最多 2 行 +「了解更多」展开；次级动作改描边按钮；合集入口与导入入口职责分开、视觉不撞车。
- 批次：**P1 v0.13.462**。

#### 6. 空态说明 3 行 13sp 灰字，信息过密、对比度偏低；次级动作纯文字、可点区域小 —— 成立 · P1

- 源码证据：
  - `java/com/dsh/comic/UiKit.kt:465-469`：空态说明 `text(desc, 13f, cValue(ctx))`，行距 `dp(5)`，左右内边距 8dp。
  - `java/com/dsh/comic/LibraryActivity.kt:1531`：说明文案 = "选漫画文件夹开始（支持 .cbz / .zip / .pdf 或图片）\n" + `FirstUseCopy.emptyShelfHint()`。
  - `java/com/dsh/comic/FirstUseCopy.kt:59-62`：`emptyShelfHint()` 为一长串翻译模型 / 云端配置说明（三句拼接）。
  - `UiKit.kt:494-501`：次级动作为 14f `accent` 色文字链接，上下内边距 16dp、左右 16dp，无描边 / 底色，触控目标小于 48dp。
- 源码现状体现：空态首屏堆了"支持格式 + 模型清单 + 云端配置"多段信息，13sp 弱化灰字；次级链接点击区域仅限文字行高。
- 目标：说明最多 2 行，展开收纳；次级动作改描边按钮（触控目标 ≥ 48dp）；弱化灰字按 ≥ 4.5:1 复核日夜对比度。
- 批次：**P1 v0.13.462**。

### 阅读器

#### 7. 顶栏书名「test_12」被状态栏裁掉一半，与关闭按钮挤在一起 —— 部分成立（待真机确认） · P0

- 源码证据：
  - `res/layout/activity_reader.xml:40-48`：`top_bar` 横向 `LinearLayout`，`padding="8dp"`，**无** `fitsSystemWindows`、无状态栏顶部 padding；标题 `title`（`:71-78`）15sp，副标题 `subtitle`（`:80-89`）11sp。
  - `java/com/dsh/comic/ReaderActivity.kt:3875-3903`：沉浸 / 状态栏可见切换逻辑；`:3899-3903` 仅在 `decorFitsApplied != wantStatusBar` 时 `setDecorFitsSystemWindows` + `requestApplyInsets`。
  - `ReaderActivity.kt:3881-3883`、`:3897-3898`：代码注释记录过"标题与状态栏时间重叠"的实测问题及修复路径。
  - `res/values/themes.xml:77-83`：`Theme.Comic.Reader` 带 `windowFullscreen`、`windowLayoutInDisplayCutoutMode=shortEdges`。
- 源码现状体现：顶栏自身没有显式消费状态栏 inset，避让完全依赖窗口 `decorFitsSystemWindows` 分支；沉浸态 ↔ 状态栏可见切换后若 insets 未二次分发，标题会压到状态栏。`baseline/06_reader_toolbar_day.png` 当前未见裁切，但旧 `reader.jpg` 与代码注释均记录过重叠，需真机多路径回归确认。
- 目标：顶栏正确处理状态栏 inset 与安全区；书名不被裁切；顶 / 底栏高度统一（行高口径对齐 token）。
- 批次：**P0 v0.13.460**。

#### 8. 底栏混排：3 枚下拉芯片（左→右 / 整页 / 翻页）+「自动」「书签」图标文字，样式层级不统一 —— 成立 · P1

- 源码证据：
  - 状态芯片：`res/layout/activity_reader.xml:180-197`（`btn_dir` 右→左）、`:198-215`（`btn_fit` 整页）、`:216-233`（`btn_mode` 翻页），均为 32dp 高、`bg_reader_chip` 胶囊底、11.5sp、带 `ic_chevron_down`。
  - 图标文字动作：`:234-261`（目录 `btn_chapters`，20dp 图标 + 10sp 文字）、`:262-288`（自动 `btn_auto`）、`:289-315`（书签 `btn_bookmark`），44×46dp 竖排。
  - 配色：芯片文字 `reader_chip_text`、图标 `reader_icon`（`res/values/colors.xml:65-67`）。
- 源码现状体现：同一底栏里"当前状态（芯片）"与"动作（图标+文字）"两种视觉层级并排，芯片 11.5sp、动作标签 10sp，图标 20dp，口径不一；目录 / 自动 / 书签与三个芯片混在一行。
- 目标：底栏统一为图标 + 文字按钮组（目录 / 翻译 / 书签 / 自动 / 设置）；方向 / 适配 / 翻页方式移入阅读设置面板；按钮与芯片圆角统一到胶囊 999dp。
- 批次：**P1 v0.13.462**。

#### 9. 页码两套样式：底栏「1 / 12」与页面角标「1 / 3」胶囊 —— 成立 · P1

- 源码证据：
  - 底栏页码 `page_info`：`res/layout/activity_reader.xml:161-170`，12.5sp，`minWidth="52dp"`，`reader_slider_text`。
  - 常驻浮层 `page_overlay`：`activity_reader.xml:21-37`，`page_badge_bg` 半透明胶囊底，12sp 粗体，左右 12dp / 上下 3dp 内边距；显隐由 `ReaderActivity.kt:3871-3874` 控制（工具栏收起时显示）。
- 源码现状体现：工具栏可见时底栏有 `page_info`，收起后浮层 `page_overlay` 出现；两套字号、底色、内边距口径不同（对照 `baseline/05_reader_day.png` 与 `06_reader_toolbar_day.png`）。
- 目标：页码只保留一处（角标可关）；统一字号 / 胶囊底 / 内边距 token。
- 批次：**P1 v0.13.462**。

#### 10. 进度滑块 thumb 偏大且贴边 —— 部分成立（待真机确认） · P1

- 源码证据：
  - `res/layout/activity_reader.xml:148-159`：`SeekBar` `seek`，`maxHeight="16dp"`、`minHeight="16dp"`，`paddingStart="0dp"`、`paddingEnd="0dp"`，槽色 `reader_progress_track`，thumb 色 `reader_thumb`。
  - 代码内未设置自定义 thumb drawable / 尺寸（`ReaderActivity.kt:414`、`:537-542`、`:686` 仅绑定进度与监听）。
- 源码现状体现：滑块左右 padding 为 0，thumb 紧贴屏幕两边；thumb 尺寸跟随系统 / 主题默认值，源码无显式缩放。"thumb 偏大"需真机量测确认；贴边在源码层面成立。
- 目标：滑块左右保留 token 内边距；thumb 尺寸按触控目标统一；轨道 / 选中态配色走主题色。
- 批次：**P1 v0.13.462**。

### 设置 / 模型弹窗

#### 11. 设置行高偏大（旧截图约 110px），信息密度低，一屏仅 8 行左右 —— 部分成立 · P1

- 源码证据：
  - `java/com/dsh/comic/UiKit.kt:163-182`：`baseRow`，`minimumHeight = dp(ctx, 56)`，上下 `dp(8)`、左右 `dp(18)` / `dp(14)`。
  - `UiKit.kt:184-191`：前导图标 22dp。
  - `UiKit.kt:199-215`：行标题 16sp 单行省略；`UiKit.kt:222-231`：右侧值 14sp、最多两行、半屏宽。
  - `UiKit.kt:288-321`：`rowSwitchSub` 副标题行，标题 + 12sp 副标题竖排，自然撑高。
- 源码现状体现：单行下限 56dp，副标题行随内容两行撑高；源码未见"110px 高行"的独立硬编码。密度偏低更多来自分组间隔（`UiKit.gap`，`:84-89`）、22dp 图标与上下 8dp 留白。对照 `baseline/04_settings_top_day.png`：每行视觉高度约 66–70dp。
- 目标：行高分档 56dp（单行）/ 64dp（带副标题）；分组卡片化（圆角 16dp、组间 12dp）；长值改副标题或弹窗选择。
- 批次：**P1 v0.13.462**。

#### 12. 图标风格混杂（线性 / 面性混用，视觉重量不一）；底部导航四图标四种风格 —— 成立 · P0

- 源码证据（普查口径：`drawable/ic_*.xml` 共 58 个，按是否含 `strokeColor` / `strokeWidth` 区分线性 / 面性）：
  - 面性填充 **55** 个；线性 **3** 个：`ic_bookmark.xml`、`ic_eye.xml`、`ic_eye_off.xml`。
  - 导航四图标均为面性填充：`drawable/ic_shelf.xml:5-6`、`ic_discover.xml:5-6`、`ic_cache.xml:5-6`、`ic_settings.xml:5-6`（`fillColor=@android:color/white` 实色路径）。
  - 导航绑定：`res/layout/activity_library.xml:689-714`（书架）、`:722-747`（发现）、`:756-781`（缓存）、`:790-815`（设置）；选中态颜色 / 透明度在 `LibraryActivity.kt:945-962` 处理。
- 源码现状体现：导航与设置页图标以面性填充为主，仅书签 / 眼睛为线性；线宽、视觉重量不统一，选中态只靠颜色 + 透明度。
- 目标：图标统一 24dp 线性（stroke 2dp），选中态用 accent + 面性版本；替换现有混杂图标。
- 批次：**P0 v0.13.460**。

#### 13. 右侧长值折行；分组标题层级弱 —— 成立 · P1

- 源码证据：
  - 右侧值 `value`：`UiKit.kt:222-231`，`maxLines=2`、`maxWidth=屏宽×0.5`，14sp，右对齐。
  - 分组标题 `groupTitle`：`UiKit.kt:99-109`，13sp 粗体、字距 0.04，颜色 `cValue`（弱化灰）；页面标题 `pageHeader`：`UiKit.kt:130-153`，20sp 粗体。
  - 设置分组调用示例：`Pages.kt:210`（"外观"）、`:243`（"性能"）、`Pages.kt:3486` 附近（"订阅缓存"等）。
- 源码现状体现：长值在半屏宽内折两行；分组标题用弱化灰 + 粗体，与 20sp 页面标题、16sp 行标题之间的层级对比偏弱，分组边界主要靠间隔条（`bg_row_card.xml` 底边 1dp divider）。
- 目标：分组标题 13sp 粗 + 字距 0.04，色相对比拉开；长值优先收进副标题或弹窗选择；组间距 12dp、卡片圆角 16dp。
- 批次：**P1 v0.13.462**。

#### 14. 模型弹窗纯文本列表、长句折行、括号间距混乱；无状态徽标、无尺寸列；选中态只有 ✓ —— 成立 · P0

- 源码证据：
  - 弹窗主体：`java/com/dsh/comic/Pages.kt:1732-1786`（`showLlmModelDialog`）。
  - 列表渲染：`Pages.kt:1780`，`AlertDialog.Builder.setItems(items.map { it.first })` —— 纯文本条目，无卡片 / 徽标 / 颜色区分。
  - 条目文案拼接：`Pages.kt:1747-1755`：
    - 已就绪：`"✓ ${m.name}（已就绪）"`；
    - 已下载：`"${m.name}（已下载，点按启用）"`；
    - 无直链：`"${m.name}（无直链 · 用「从文件导入」）"`；
    - 未下载：`"${m.name}（未下载 · ${fmtGigabytes(m.approxBytes)}）"`。
  - 选中标记：`Pages.kt:1737`（不使用项 `✓ 不使用（走在线翻译）`）、`:1749`（已就绪前缀 `✓`）；无独立选中视图。
  - 标题区：`Pages.kt:1760-1775`，17sp 粗体标题 + 12sp 存储汇总副标题。
- 源码现状体现：模型名 / 档位 / 状态 / 体积全挤在一行文本里，长标签折到第二行（对照 `baseline/09_model_dialog_day.png`："（未下载 · 2.5 GB）"折行、"（无直链 · 用「从文件导入」）"折行）；"推荐 / 强机 / 实验"只以括号文字出现，不是徽标；无尺寸列、无状态色。
- 目标：卡片式行（名称 + 徽标「推荐 / 强机 / 实验」+ 尺寸 + 状态），单选选中态；状态徽标用语义色（已下载 / 下载中 / 失败 / 实验）。
- 批次：**P0 v0.13.460**。

#### 15. 弹窗圆角与全局卡片 / 按钮圆角不一致；底部「从文件导入…」与「取消」分散 —— 成立 · P0

- 源码证据（现有圆角口径普查）：
  - 弹窗：`res/values/themes.xml:53-56`（`Shape.Comic.Dialog` `cornerSize=20dp`）；`res/drawable/bg_dialog_card.xml:5`（`radius=20dp`）。
  - 书架卡片：`res/layout/item_comic.xml:16`（`cardCornerRadius="8dp"`）。
  - 按钮：`themes.xml:94`（`Widget.Comic.Button` `cornerRadius=24dp`）、`:100`（Outlined 24dp）、`:107`（Text 22dp）。
  - 阅读器芯片：`res/drawable/bg_reader_chip.xml:9`（`radius=100dp`）。
  - 书架角标：`LibraryAdapter.kt:176-179`，`cornerRadius = dp(9)`。
  - 弹窗底部按钮：`Pages.kt:1783`（`setNeutralButton("从文件导入…")`）、`:1784`（`setNegativeButton(取消)`）—— 系统对话框按钮分列两端，无固定操作区。
- 源码现状体现：圆角共有 8 / 9 / 20 / 22 / 24 / 100dp 六套口径，未对齐 token（卡片 16 / 封面 12 / 弹窗 20 / 胶囊 999 / 小标签 6）；模型弹窗主操作 / 次操作 / 取消分散在系统按钮槽位。
- 目标：圆角按 token 收口；弹窗底部固定操作区（主按钮 + 次按钮 + 取消），层级清晰。
- 批次：**P0 v0.13.460**。

### 译文 / 全局

#### 16. 译文直接压在页面上，缺气泡底与内边距；字体与漫画气泡不协调；页脚「第1页」样式随意 —— 部分成立 · P1

- 源码证据：
  - 渲染入口：`java/com/dsh/comic/translate/BubbleRenderer.kt:130-167`（`renderPage`：采样底色 → 擦原文 → 排版 → 先铺底后写字）。
  - 气泡底块：`BubbleRenderer.kt:593-606`（`drawBackdrop`）：内边距 `pad = max(2f, p.size × 0.22f)`，圆角 `radius = min(宽,高) × 0.22f`，底色 `p.fill`（从原图众数采样，`:182-215`）。
  - 文字配色：`BubbleRenderer.kt:625-626`（`inkColor`：底色亮用黑字、暗用白字）；字号 `p.size`（`:615`，上下限见 `:628` 起）。
  - 失败兜底：`ReaderActivity.kt:1535` 渲染失败时 `runCatching { renderPage(...) }` 取空；`:1542` 提示"重绘失败，本页只落文本"——该路径**无气泡底**。
  - 页脚页码：见第 9 条（`page_info` 12.5sp / `page_overlay` 12sp 胶囊两套）。
- 源码现状体现：渲染路径**并非没有气泡底**，但底色取自页面采样（非半透明统一底），圆角 / 内边距随字号比例浮动、未走 token；失败兜底路径只落文字；译文字体为默认 SANS_SERIF（`BubbleRenderer.kt:612`），与漫画气泡质感不协调。
- 目标：统一气泡底（半透明底 + 圆角 8dp + 内边距），字号可调；页脚页码样式统一（见第 9 条）。
- 批次：**P1 v0.13.462**。

#### 17. 缺尺寸 token：字号 / 间距 / 圆角散落在代码里，没有 `dimens.xml` —— 成立 · P0

- 源码证据：
  - `res/values/` 下**无** `dimens.xml`（目录清单仅 `colors.xml` / `ids.xml` / `strings.xml` / `themes.xml`）。
  - 代码硬编码字号 / 间距（`UiKit.kt` 为主）：
    - 字号：13sp（`:102`）、20sp（`:142`）、12sp（`:149`、`:307`）、16sp（`:202`）、14sp（`:225`、`:474`、`:495`）、17f（`:461`）、13f（`:465`）。
    - 间距：18/14/6dp（`:105`）、18/18/8dp（`:135`）、18/8/14/8dp（`:166`）、22dp（`:187`）、16dp（`:209`）、18dp（`:236`）、12/8/16/14dp（`:401-404`）、30/44dp（`:438`）、76/34dp（`:449`、`:454`）、26/46/24dp（`:477-480`）。
  - 布局硬编码统计见 2.4；代码 `dp(` 322 次、`setTextSize` 53 次（见 2.2）。
- 源码现状体现：同一间距 / 字号在 `UiKit`、`Pages`、`ReaderActivity`、`LibraryAdapter` 与各布局里重复写死，无法统一调整。
- 目标：新增 `res/values/dimens.xml`，沉淀间距 4/8/12/16/20/24、字号 24/20/16/14/12/11、圆角 16/12/20/999/6；`UiKit` 与各页面改引用；日 / 夜两套都截图验证。
- 批次：**P0 v0.13.460**。

#### 18. 色板有日 / 夜两套，但现有截图只有夜间，日间浅色主题无证据 —— 成立（源码侧） · P2

- 源码证据：
  - 日间色板：`res/values/colors.xml:4-95`（`bg_page #FFFAF7F3`、`bg_row #FFFFFFFF` 等）。
  - 夜间色板：`res/values-night/colors.xml:3-37`。
  - 主题：`themes.xml:5-47`（`Theme.Comic` DayNight）；暗黑模式三态切换在 `Pages.kt:212-229`。
- 源码现状体现：源码侧日 / 夜两套齐全；规划稿"截图只有夜间"基于更早截图。本轮 baseline 已含日间 01–10、夜间 11–20，但日间浅色下的封面阴影、分隔线、灰字对比度尚未做巡检记录。
- 目标：日间主题整体校对（封面阴影 / 分隔线 / 灰字）；正文 ≥ 4.5:1、大字 ≥ 3:1，日夜都验并留截图。
- 批次：**P2 v0.13.464**。

#### 19. 语义色（ok/warn/err/info）已定义但界面用得少，成功 / 失败反馈不统一 —— 成立 · P2

- 源码证据：
  - 定义：`colors.xml:33-36`；夜间 `values-night/colors.xml:24-27`。
  - 代码引用极少：`Feedback.kt:42-45`（浮层四态）；`ReaderActivity.kt:1982`、`:2021`（仅 `warn`）。
  - 资源引用：`themes.xml:15`、`:25`、`drawable/dot_unread.xml:4`。
  - 反例（未走语义色）：`LibraryAdapter.kt:92,111,258,261` 角标底为硬编码半透明黑 / 绿 / 琥珀；模型下载状态、翻译失败态（`TranslateFailureState` 相关视图，`ReaderActivity.kt:1597-1638`）未挂语义徽标。
- 源码现状体现：成功 / 警告 / 错误 / 信息反馈主要靠 Feedback 浮层，列表角标与下载状态各自用硬编码色，口径不统一。
- 目标：语义色统一用于状态徽标（已下载 / 下载中 / 失败 / 实验）；浮层与徽标共用同一套 ok/warn/err/info。
- 批次：**P2 v0.13.464**。

#### 20. 无大屏 / 横屏 / 折叠屏适配证据 —— 成立（证据缺失） · P2

- 源码证据：
  - `res/` 下无 `layout-land`、`layout-sw600dp`、`layout-w600dp`、`values-sw600dp` 等适配目录（目录清单：`anim/color/drawable/layout/mipmap-*/values/values-night/xml`）。
  - 网格列数：`java/com/dsh/comic/Prefs.kt:1239`，`spanCount(c)` 固定整型默认 3；`LibraryAdapter.kt:227-229` 按列宽算封面高，列数本身不随屏宽 / 折叠状态变化。
  - 清单：`AndroidManifest.xml` 各 Activity `configChanges="orientation|screenSize|keyboardHidden|uiMode"`（仅防止重建，不做布局自适应）。
- 源码现状体现：没有大屏 / 横屏 / 折叠屏的专用资源或列数自适应逻辑；阅读器双页 / 宽屏适配未见配置分支。
- 目标：大屏 / 横屏 / 折叠屏自适应（网格列数随屏宽、阅读器双页）；补对应截图证据。
- 批次：**P2 v0.13.464**。

---

## 四、P0 必须先动的文件清单（按改动风险从低到高）

| 顺序 | 文件 | 改动内容 | 风险说明 |
|---|---|---|---|
| 1 | `app/src/main/res/values/dimens.xml`（新建） | 沉淀间距 / 字号 / 圆角 token；纯新增资源，不改既有引用 | 最低：不影响现有渲染，后续逐项替换 |
| 2 | `app/src/main/java/com/dsh/comic/UiKit.kt` | 行高 56/64 分档、字号 / 间距 / 图标尺寸改引 dimens；分组卡片化参数收口 | 中低：构件被设置页 / 缓存页 / 空态复用，改动局部但影响面广，需回归各页 |
| 3 | `app/src/main/res/layout/activity_library.xml` | 头图区重排（固定高度横向卡片）、状态栏 inset 占位、导航指示条与图标位 | 中：布局结构调整，需配合代码里头图高度策略 |
| 4 | `app/src/main/java/com/dsh/comic/LibraryActivity.kt` | 头图高度策略（`setHeaderHeight`）、合集行 ＋ chip、空态入口合并；顶部 inset 避让 | 中：涉及书架首屏渲染与交互，需真机截图对比 |
| 5 | `app/src/main/res/layout/activity_reader.xml` + `java/com/dsh/comic/ReaderActivity.kt` | 顶 / 底栏 insets 与安全区；页码 / 芯片 / 动作项口径对齐 | 中高：沉浸态与状态栏可见切换路径多，需多场景回归 |
| 6 | `app/src/main/java/com/dsh/comic/Pages.kt`（模型弹窗段 `:1732-1786`） | 卡片式模型行（徽标 + 尺寸 + 状态）、单选选中态、底部固定操作区 | 中高：弹窗结构重构，需核对下载 / 启用 / 删除 / 导入各路径 |
| 7 | `app/src/main/res/drawable/ic_*.xml`（导航四项及常用图标） | 统一 24dp 线性、stroke 2dp，选中态 accent + 面性版本 | 中：纯视觉替换，不碰逻辑；逐图标核对辨识度 |

> 风险排序原则：纯资源新增 < 公共构件 < 布局 < 业务 Activity < 弹窗重构 < 图标替换；实际执行每轮只动 3–6 个高价值低风险项，改完补单测、过 `gate.ps1` 并留前后截图。

## 五、需要先确认的疑点

1. **问题 1 / 7 的裁切根因**：书架头图与阅读器顶栏的标题遮挡，究竟是 insets 未消费、还是 padding / 头图高度策略造成？`baseline/06_reader_toolbar_day.png` 当前未复现阅读器裁切，旧 `reader.jpg` 与代码注释（`ReaderActivity.kt:3881-3883`、`:3897-3898`）记录过重叠；需真机走一遍"沉浸 ↔ 状态栏可见"切换并用布局边界复核。
2. **问题 2 顶边标签来源**：截图封面顶部那行页号来自封面位图本身，还是某条角标 / 浮层？源码角标锚定右下（`item_comic.xml:83-85`），需真机核对后再定封面裁切与角标方案。
3. **问题 5 入口口径**：规划稿"左上小胶囊"在当前源码对应合集行 `＋` chip（`LibraryActivity.kt:2155-2169`，新建合集），与空态"选文件夹"主按钮、"看示例漫画"次级链接是否算重复入口、应收敛到哪，需主代理对照截图确认。
4. **问题 10 滑块 thumb 尺寸**：源码未自定义 thumb，"偏大"需真机量测；贴边（padding 0）在源码成立，拇指触控目标是否 ≥ 48dp 一并复核。
5. **问题 16 译文气泡可读性**：当前缺译文样本截图；气泡底色采样自页面，日间 / 复杂网点上的对比度、圆角与内边距是否达标，需出译文后日夜各验。
6. **问题 18 日间对比度巡检**：日间浅色主题尚未做正文 ≥ 4.5:1、大字 ≥ 3:1 的量化巡检；封面阴影、分隔线、弱化灰字在浅色下是否可读，需补记录。
7. **阅读器状态栏切换的二次重叠**：`decorFitsApplied` 分支（`ReaderActivity.kt:3899-3903`）只在状态变化时重发 insets；冷启动、配置变更、从沉浸切回状态栏等路径是否都能正确避让，需回归确认。
8. **空态长提示归属**：`FirstUseCopy.emptyShelfHint()`（`FirstUseCopy.kt:59-62`）是翻译模型 / 云端配置说明，出现在空书架首屏是否合适，属信息架构取舍，需产品确认后再精简。
