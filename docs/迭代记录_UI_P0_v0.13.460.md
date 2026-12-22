# 迭代记录：UI 专项 P0（v0.13.460）

日期：2026-12-22。本轮主线是 UI 专项 P0：设计 token 落地、书架头图重排 + 状态栏 inset、底部导航抽成共享布局并统一线性图标、阅读器顶/底栏 insets + 底栏滑块、模型弹窗重构、弹窗圆角口径收口。

问题来源是 `docs/UI_现状问题对照表_v0.13.460.md`（20 条逐条源码核实：成立 13 / 部分成立 6 / 部分不成立 1）。小说模式仍停在 N0 方案阶段（`docs/小说模式_N0_设计方案.md` + `docs/小说模式_N0_格式扩展.md`），本轮不动小说代码，只在导航模型里预留第 5 项位（`TAB_NOVEL=4`，`EXTENSION_ENABLED=false`，N1 再开）。

## 一、设计 token（新增 `app/src/main/res/values/dimens.xml`）

- 间距：`spacing_4/8/12/16/20/24`
- 圆角：`radius_tag 6` / `radius_cover 12` / `radius_card 16` / `radius_dialog 20` / `radius_pill 999`
- 字号：`text_display 24` / `text_title 20` / `text_body 16` / `text_secondary 14` / `text_caption 12` / `text_micro 11`
- 图标与导航：`icon_size 24` / `icon_stroke 2` / `nav_height 56` / `nav_label_gap` / `nav_indicator_width 20` / `nav_indicator_height 2` / `nav_indicator_gap 3`
- 触控：`touch_min 48`

约定一条踩坑记录：vector drawable 的 `android:strokeWidth` **不能引用 dimension**（首次门禁报 `'2dp' is incompatible with attribute strokeWidth (attr) float`），改为无单位 `2`（viewport 24 = 24dp，2 单位即 2dp）；`icon_stroke` 只给代码画线用。

## 二、书架头图重排 + 底部导航共享布局

- `LibraryActivity.kt`
  - 新增 `NavModel`（`Entry` / `EXTENSION_ENABLED=false` / `baseEntries` / `extensionEntry` / `build`）：四项导航收敛成数据，第 5 项（小说）留给 N1。
  - 新增 `ShelfHeaderPolicy`：`HEIGHT_WITH_RECORD=188` / `HEIGHT_BOOKS_ONLY=120` / `HEIGHT_EMPTY=96`，配 `headerHeightDp()` / `topPaddingDp()`。
  - 新增 `applyHeaderInsets()`：头图按状态栏 inset 下移，标题块不再压状态栏。
- `activity_library.xml`：四块导航布局替换为 `<include layout="@layout/view_bottom_nav" />`；头图默认高度 250dp → 188dp；新增 `header_title_block`。
- 新增 `view_bottom_nav.xml`（共享底栏）；`ic_shelf` / `ic_discover` / `ic_cache` / `ic_settings` 四个图标统一改 24dp 线性（描边 2）。
- 新增 `ShelfNavHeaderTest`（12 项）。

## 三、阅读器顶/底栏 insets + 底栏滑块

- `ReaderActivity.kt`
  - 删除 `decorFitsApplied` 门控字段，改为 `lastBarInsets`（最近一次分发的系统栏 inset，null = 首帧未拿到）。
  - `attachReaderBarInsets()` / `applyReaderBarInsets()`：首帧 `rootWindowInsets` 为 null 时不直接 `toWindowInsetsCompat(null)`（内部 `checkNotNull` 会 NPE，沿用 `UiKit.padBottom` 的教训），改挂全局布局监听、首次布局后补一次即摘；取不到 inset 就安静返回，不叠凭空空白。
  - `updateBarVisibility()` 改为恒 `WindowCompat.setDecorFitsSystemWindows(window, false)` + `requestApplyInsets()` + 按当前 `barsShown` 重放避让，幂等（沉浸 ↔ 状态栏切换、冷启动、配置变更走同一条重放路径）。
  - `setupSeekThumb()`：代码内画 20dp 椭圆 thumb（`reader_thumb` 色），不引入额外 drawable 资源。
  - 文件尾新增纯计算 `internal object ReaderBarInsets.paddings(statusTop, navBottom, barsShown, baseTopPadPx, baseBottomPadPx)`：null 兜底 0、负值钳 0。
- `activity_reader.xml`：`top_bar` padding → `@dimen/spacing_8`；`bottom_bar` paddingBottom → `@dimen/spacing_4`；`seek` 高 / minHeight / maxHeight → `@dimen/touch_min`（48dp 触控目标），左右内边距 → `@dimen/spacing_16`（见第五节第 1 条）。
- 新增 `ReaderBarInsetsTest`（7 项）：状态栏可见 / 沉浸态 / inset 全 0 / inset 不可用兜底 / 负值钳位 / 大导航栏底部 / base=0 边界。

## 四、模型弹窗重构（`Pages.kt`）

- 新增 `LlmModelStatus` / `LlmBadgeTone` / `LlmModelRow`（`statusOf` / `badgeText` / `badgeTone` / `sizeText` / `truncateName` / `describe`），`showLlmModelDialog` 重写为卡片列表（标题 + 存储汇总副标题、圆角卡片、状态徽标 pill、尺寸列、长名截断、选中态描边 + 勾），`llmModelOptionRow` / `llmBadgeColorRes` 配套；`dim()` / `sp()` 改走 token。
- 新增 `bg_llm_model_card.xml` / `bg_llm_model_card_selected.xml`。
- 新增 `LlmModelRowFormatTest`（17 项）。
- 区域登记：`scripts/check_areas.py` 的 `TEST_FILE_AREA` 增 3 条，`docs/区域划分.md` 3.2 / 3.3 / 3.6 同步。

## 五、整合阶段的两处实机修正（本轮新增）

1. **滑块 thumb 被自身视图边界裁平**：8dp 内边距小于 thumb 半径 10dp，实机量测 thumb 可见宽仅 27px（x=15..41，左侧被裁 3px 呈平边）。内边距改 `@dimen/spacing_16` 后 thumb 完整可见（x=24..53，30×30px = 20dp，距屏幕左缘 24px = 16dp）。
2. **AppCompat 弹窗一直是直角**：`AlertDialog.Builder` 走 `alertDialogTheme`，不吃 `materialAlertDialogTheme`（那是 `MaterialAlertDialogBuilder` 专用），所以「圆角口径收口」对模型弹窗实际没生效——基线与改后截图四个角都是直角。补齐方式：
   - `themes.xml` 新增 `Theme.Comic.Dialog.AppCompat`（parent `ThemeOverlay.AppCompat.Dialog.Alert`，`android:windowBackground=@drawable/bg_dialog`），并在 `Theme.Comic` 上加 `alertDialogTheme`；
   - 新增 `drawable/bg_dialog.xml`（圆角 `@dimen/radius_dialog`，底色 `@color/dialog_bg`）；
   - `colors.xml` / `values-night/colors.xml` 新增 `dialog_bg`（日间 `#FFFFFFFF` / 夜间 `#FF424242`）——**沿用平台默认底色，只收口圆角**，不动既有弹窗里按默认底色调过的文字与卡片对比。
   - 阅读器主题 `Theme.Comic.Reader` 未改（它走 `Theme.Material3.Dark`，若挂同一个 overlay，白天模式下 `dialog_bg` 会解析成日间白色）。

## 六、门禁

- `python scripts/check_areas.py`：OK，0 漏归 / 0 重归（infra 294 个文件）。
- `pwsh -File scripts/gate.ps1`（默认档，三方改动首次合流）：通过，**2465 项单测全绿**，用时 237s（日志 `translate-eval/gate_460_run2.log`）。
- `pwsh -File scripts/gate.ps1 -Full`（最终代码态，含 APK + lint）：`[debt] OK 0 处标记全部合规`、areas OK、**2465 项单测全绿 + lint（基线之外 0 error）**，用时 274s（日志 `translate-eval/gate_460_full.log`）。
- 单测增量 36 项：`LlmModelRowFormatTest` 17 + `ShelfNavHeaderTest` 12 + `ReaderBarInsetsTest` 7（2429 → 2465）。

## 七、MuMu 12 实机验证（x86_64，1280×720 横屏，密度 1.5，`127.0.0.1:16384`）

用当前工作树 debug 包（`app-x86_64-debug.apk`，`com.dsh.comic`），只读量测 + 截图，未碰 NarutoScript / 用户进程，未卸载 / 清数据 / 删书。

设备口径：`dumpsys window displays` → `init=720x1280 240dpi cur=1280x720`；状态栏源 `ITYPE_STATUS_BAR frame=[0,0][1280,36]`（36px = 24dp）；`InsetsState` 无 `ITYPE_NAVIGATION_BAR` 源，`navigationBars.bottom = 0`。

| 面 | 量测（改后） | 结论 |
|---|---|---|
| 书架头图 | `header [0,36][1280,318]`（282px = 188dp）；`header_title_block [24,54][1184,120]`，`app_title` 顶边 54 > 状态栏 36 | 标题块已在状态栏下方；头图由 250dp 收到 188dp |
| 书架网格 | `grid` 自 y=441 起（改前 y=562），首屏可见封面高度明显变大 | 头图压缩后首屏多出一截网格 |
| 底部导航 | `nav_shelf [0,636][1280,720]`（84px = 56dp）；图标 `nav_*_icon` 36px = 24dp；指示条 `nav_shelf_ind [145,711][175,714]` | 共享布局生效，四项线性图标统一 |
| 阅读器工具栏展开 | `top_bar [0,0][1280,126]`（边到边，内容自 48 起）；`title [90,52][1136,84]`；`bottom_bar [0,567][1280,720]`；`seek [15,570][1172,642]`（72px = 48dp）；`page_info [1187,592][1265,619]`；第二行芯片 `btn_dir [15,655][378,703]` | 顶栏内容不再压状态栏；滑块达 48dp 触控目标；第二行芯片未被挤压 |
| 阅读器滑块 thumb | 亮像素 x=24..53、y=591..620（30×30px = 20dp 圆） | 20dp 自绘 thumb 完整可见，不再被裁平 |
| 阅读器沉浸态 | `top_bar` / `bottom_bar` / `seek` 均 GONE；`page_overlay [604,661][675,696]` | 沉浸态不受影响 |
| 模型弹窗 | 6 行列表可滚动（实测下滑露出 Qwen3 8B / Sakura 1.5B）；卡片 + 徽标（已下载 / 未下载 / 在线）+ 尺寸列 + 长名截断（「Qwen3 4B (Q4) · 强机档（实验，未…」）+ 选中态描边与勾；四个角圆角 20dp 生效 | 结构与圆角均符合预期 |
| 术语表弹窗 | 同样 20dp 圆角、底色与按钮配色不变 | 圆角口径已覆盖 AppCompat 弹窗 |

截图存放在 `docs/screenshots/v0.13.460/`（16 张）：

| 文件 | 内容 |
|---|---|
| `01_shelf_night.png` / `09_shelf_day.png` | 书架（头图重排 + 线性底栏） |
| `02_unread_filter_night.png` | 书架「未读」筛选（标签指示条） |
| `06_discover_night.png` / `12_discover_day.png` | 发现 |
| `07_cache_night.png` / `13_cache_day.png` | 缓存 |
| `08_settings_top_night.png` / `14_settings_top_day.png` | 设置页顶部（复用线性 `ic_settings` 的行图标） |
| `03_reader_toolbar_night.png` / `10_reader_toolbar_day.png` | 阅读器工具栏展开（顶/底栏 insets + 48dp 滑块 + 20dp thumb） |
| `04_reader_immersive_night.png` / `16_reader_immersive_day.png` | 阅读器沉浸态 |
| `05_model_dialog_night.png` / `11_model_dialog_day.png` | 模型弹窗（卡片 / 徽标 / 截断 / 圆角） |
| `15_glossary_dialog_day.png` | 术语表弹窗（圆角口径覆盖到其它 AppCompat 弹窗） |

阅读器截图日夜一致属预期：阅读页背景恒为纯黑，与主题无关（基线 `05_reader_day.png` 与 `16_reader_night.png` 像素级相同）。

## 八、未实机验证与已知风险

- **书架头图另外两档未实机复现**：`HEIGHT_BOOKS_ONLY=120`（有书无阅读记录）与 `HEIGHT_EMPTY=96`（空书架）只由 `ShelfNavHeaderTest` 锁定计算；本机书架只有一本带阅读记录的 `ja_manga`，「未读」筛选仍有 1 本，「私密」标签因未设 PIN 不切换，没能造出这两种状态。
- **竖屏未验证**：MuMu 实例固定横屏（`settings put system user_rotation 0` 后 `cur` 仍为 1280×720），头图三档在竖屏下的首屏可见行数未量测。
- **沉浸 ↔ 状态栏切换 / 冷启动 / 配置变更**的避让重放只验证了「冷启动 + 展开态」与「沉浸态」两条路径；旋转未能在本实例触发。
- **线性图标复用面**：设置行（已截图，描边图标在日/夜都清晰）已验；空状态、通知托盘小图标等复用面未逐一验。
- **模型弹窗既有问题未动**：下载中进度不随回调实时刷新（与旧版一致）；`FAILED` 徽标分支在真机上无触发来源（无持久化失败标记，实际以 `PAUSED` 呈现）。
- **弹窗宽度变化**：换掉 AppCompat 默认窗口背景后，弹窗窗口少了默认 inset，宽度由 655px 变为 703px（1280 宽屏下），内容与配色不变。

## 九、未改项（留给后续 / 主代理决定）

- `dimens.xml` 未补 `header_height_record/books/empty`(188/120/96)、`tab_row_height`(48dp)、`search_bar_height`(40dp)；底栏原有 10dp 水平内边距在现有档位中无对应值，本轮保持原值未动。
- `UiKit.kt` 未抽「顶/底栏系统栏避让」共享 helper（书架与阅读器各自实现），也未补与 `padBottom` 对称的 `padTop`。
- `colors.xml` 未补 `info_soft` / `warn_soft` / `err_soft` 语义浅色档。
- 通知托盘小图标若改线性可能需要 filled 版本，本轮未动。
