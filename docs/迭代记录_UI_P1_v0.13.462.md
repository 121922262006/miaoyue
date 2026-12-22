# 迭代记录：UI 专项 P1（v0.13.462）

日期：2026-12-22。本轮主线是 UI 专项 P1：书架卡片信息层级、继续阅读横幅进度口径、空态说明折叠 + 描边次级按钮、设置行高 / 组间距 / 分组标题对比度、阅读器页码与底栏按钮 token 收口。

问题来源是 `docs/UI_现状问题对照表_v0.13.460.md` 的 P1 条目（#2 #4 #5 #6 #8 #9 #10 #11 #13 #16）。本轮**未调用 DeepSeek**（调用 0 次 / token 0）：清单沿用上一轮已逐条回源码核实过的对照表，不需要重新初筛。

## 一、对照表 P1 十条逐条定夺

| 编号 | 对照表目标 | 本轮结论 | 说明 |
|---|---|---|---|
| 2 | 封面圆角 12dp；角标小标签 6dp 圆角 / 11sp | **落地** | `item_comic.xml` 卡片圆角 8dp → `@dimen/radius_cover`；角标 10sp → `@dimen/text_micro`，圆角由 `dp(9)` 改读 `@dimen/radius_tag`；封面 `centerCrop` 裁切未动（属列宽 / 比例策略） |
| 4 | 进度表达收敛：书名 14sp 单行 + 细进度条 + 页码小字；去掉「进度 0%」胶囊与日期混用 | **落地** | 卡片书名 13sp 两行 → 14sp 单行省略；卡片新增 2dp 细进度条（读过才显示）；横幅删掉 `continue_pct` 胶囊，页码行合并为「上次读到 第 12 / 40 页 · 30%」，日期降为 12sp 副行；三处进度口径统一到 `ShelfCardProgress.percent` |
| 5 | 空态合并重复「+」；次级动作改描边按钮；合集入口与导入入口不撞车 | **部分落地** | 次级动作「看示例漫画」由文字链接改 48dp 描边按钮；合集行「＋」chip 是**新建合集**入口（`collections.createEmpty()`），与空态「选文件夹」职责不同，保留不合并；空态大圆图标保留 |
| 6 | 说明最多 2 行 + 展开收纳；次级按钮 ≥ 48dp；灰字对比度复核 | **部分落地** | `UiKit.stateCard` 新增 `moreText`：说明折叠 2 行 + 「了解更多 / 收起」（触控高 ≥ 48dp），空书架长文案（`FirstUseCopy.emptyShelfHint()`）收进展开区；说明文字仍用 `text_value`（日间约 2.8:1，未达 4.5:1，见「未改项」第 6 条） |
| 8 | 底栏统一图标 + 文字按钮组；方向 / 适配 / 翻页移入设置面板 | **部分落地** | 动作按钮：图标 20 → 24dp（`icon_size`）、标签 10 → 11sp（`text_micro`）、触控 44×46 → 48×48dp（`touch_min`）；芯片文字 11.5 → 11sp、间距 6 → 8dp（`spacing_8`）。**芯片移入设置面板未做**（交互结构改动大、无实机回归，见「未改项」第 1 条） |
| 9 | 页码只保留一处；统一字号 / 胶囊底 / 内边距 token | **部分落地** | 底栏 `page_info` 12.5 → 12sp（`text_caption`）；浮层 `page_overlay` 12sp 走同一 token、内边距 12/3 → `spacing_12` / `spacing_4`、下边距 16dp 走 `spacing_16`；「角标可关」开关未做（见「未改项」第 1 条） |
| 10 | 滑块左右留 token 内边距；thumb 尺寸统一；轨道 / 选中态走主题色 | **P0 已做，本轮无新增** | v0.13.460 已改 `paddingStart/End=16dp` + 48dp 触控 + 20dp 自绘 thumb；`progressTint=@color/accent` 已是主题色 |
| 11 | 行高 56 / 64 分档；分组卡片化（圆角 16 + 组间 12） | **部分落地** | `dimens.xml` 新增 `row_height 56dp` / `row_height_sub 64dp`；`UiKit.baseRow` 走 `row_height`，`rowSwitchSub` 抬到 `row_height_sub`；`UiKit.gap` 默认 10 → 12dp（`spacing_12`）。**分组卡片化（圆角 16dp 容器）未做**（见「未改项」第 2 条） |
| 13 | 分组标题色相对比拉开；长值收进副标题 / 弹窗 | **部分落地** | `groupTitle` 颜色 `text_value` → `text_title`：日间 `#9C9490` on `#FAF7F3` 约 2.8:1 → `#2B2B2B` 约 13:1；夜间 `#9A908A` → `#F0EAE5` 约 15:1。字号 / 加粗 / 字距 0.04 不变。长值折行未改（见「未改项」第 3 条） |
| 16 | 译文气泡统一半透明底 + 圆角 8dp + 内边距；字号可调 | **未改（本轮）** | 气泡底 `p.fill` 采样自页面底色、`inkColor` 按底色亮度选黑白字，是为「不遮挡画面」专门调过的方案（`BubbleRenderer.drawBackdrop`）。改统一半透明底需要重新做对比度 / 可读性实验，本轮不冒进（见「未改项」第 4 条） |

## 二、改动清单

### 1. 书架卡片（`res/layout/item_comic.xml`、`LibraryAdapter.kt`）

- 卡片圆角 `8dp` → `@dimen/radius_cover`（12dp）。
- 书名：`13sp` / `maxLines=2` / `minHeight=38dp` → `@dimen/text_secondary`（14sp）/ `maxLines=1` / 去掉 `minHeight`；同一排卡片等高，长书名末尾省略。
- 右下角标：`10sp` → `@dimen/text_micro`（11sp），内边距 6/2dp → `spacing_8` / `spacing_4`；`LibraryAdapter.setBadgeColor` 圆角由写死 `dp(9)` 改为读 `R.dimen.radius_tag`（6dp）。
- 新增 2dp 细进度条 `card_progress`（`ProgressBar` horizontal，`progressTint=accent`、`progressBackgroundTint=divider`）：`LibraryAdapter.onBindViewHolder` 第 ⑤ 步绑定，`ShelfCardProgress.visible(last, total)`（读过且总页数已知）才显示，多选态隐藏。
- 新增 `internal object ShelfCardProgress`（`LibraryAdapter.kt` 文件尾）：
  - `percent(last, total)` = 已读页数 `last + 1` 占 `total` 的百分比，**向上取整**、夹 0..100（读过就至少 1%）；
  - `visible(last, total)` = `last > 0 && total > 0`。

### 2. 继续阅读横幅（`res/layout/activity_library.xml`、`LibraryActivity.kt`）

- 删除 `continue_pct` 胶囊（「进度 xx%」）及所在行；`continue_page` 与 `continue_date` 改为竖排两行。
- `continue_hint` 字号 `19sp` → `@dimen/text_title`（20sp）；`continue_page` `12.5sp` → `@dimen/text_caption`（12sp）、上边距 `5dp` → `spacing_4`；`continue_date` `11.5sp` → `text_caption`、上边距 2dp。
- `updateContinueHint` 用 `ContinueCopy.progressLine(lastPage + 1, c.pageCount)` 生成「上次读到 第 12 / 40 页 · 30%」；百分比复用 `ShelfCardProgress.percent`，与卡片进度条 / 角标页码同源（旧实现 `last * 100 / total` 在读完第一页时显示「进度 0%」）。
- 新增 `internal object ContinueCopy`（`LibraryActivity.kt` 文件尾）：`progressLine(page, total)`，总页数未知时只显示「上次读到 第 12 页」，`page` 下限钳 1。

### 3. 空态组件（`UiKit.kt`、`LibraryActivity.kt`）

- `UiKit.stateCard` 新增可选参数 `moreText: String? = null`（默认 null，不影响其它空态）：
  - 传了 `moreText` 时：说明 `maxLines = DESC_COLLAPSED_LINES`（2）+ `ellipsize = END`，下方追加「了解更多」文字按钮（`minimumHeight = 48dp`）；点击展开为 `desc + "\n" + moreText`、`maxLines = Int.MAX_VALUE`、去掉省略，按钮文案切「收起」，再点还原。
  - 常量：`UiKit.DESC_COLLAPSED_LINES = 2`、`MORE_TEXT = "了解更多"`、`LESS_TEXT = "收起"`。
- 次级动作（`secondaryText` / `onSecondary`）：由 14sp 纯文字链接改为 `MaterialButton` outlined（`materialButtonOutlinedStyle`），accent 字色，高 48dp（`touch_min`）、上边距 12dp。
- `LibraryActivity.renderEmpty(NO_FOLDER)`：说明只留「选漫画文件夹开始（支持 .cbz / .zip / .pdf 或图片）」，`FirstUseCopy.emptyShelfHint()` 移入 `moreText`。

### 4. 设置行（`UiKit.kt`、`dimens.xml`）

- `dimens.xml` 新增 `row_height 56dp`、`row_height_sub 64dp`。
- `baseRow`：`minimumHeight = dp(ctx, 56)` → 读 `R.dimen.row_height`；`rowSwitchSub` 把行下限抬到 `R.dimen.row_height_sub`（64dp）。
- `UiKit.gap` 默认高度 `10` → `12`（显式传值的调用点不受影响，如 `gap(a, 6)`）。
- `groupTitle`：颜色 `cValue` → `cTitle`（理由见第一节 #13）。

### 5. 阅读器（`res/layout/activity_reader.xml`）

- `page_info`：`marginStart 10dp` → `@dimen/spacing_12`，`textSize 12.5sp` → `@dimen/text_caption`。
- `page_overlay`：`textSize 12sp` → `@dimen/text_caption`，内边距 `12/3dp` → `@dimen/spacing_12` / `@dimen/spacing_4`，`marginBottom 16dp` → `@dimen/spacing_16`。
- 底栏动作按钮（`btn_chapters` / `btn_auto` / `btn_bookmark`）：`44×46dp` → `@dimen/touch_min`（48dp×48dp）；图标 `20dp` → `@dimen/icon_size`（24dp）；标签 `10sp` → `@dimen/text_micro`（11sp）。
- 状态芯片（`btn_dir` / `btn_fit` / `btn_mode`）：文字 `11.5sp` → `@dimen/text_micro`，`layout_marginEnd 6dp` → `@dimen/spacing_8`。

### 6. 单测与区域登记

- 新增 `ShelfCardStyleTest.kt`（7 项，纯 JVM）：`ShelfCardProgress.percent`（已读计当前页、向上取整、钳位、非空书永不为 0）、`visible`、`ContinueCopy.progressLine`（含合并 / 无总页数 / page 下限）。
- 新增 `UiKitStateCardTest.kt`（10 项，Robolectric）：说明折叠与「了解更多 / 收起」往返、无 `moreText` 不折叠、展开按钮触控高度 ≥ 48dp、次级动作为 48dp 描边 `MaterialButton` 且点击生效、主按钮 46dp 保持、**尾随 lambda 绑定回归**（见第三节）、单行行高 56dp / 副标题行 64dp、`gap` 默认 12dp 且显式值仍生效、`groupTitle` 用 `text_title` 色 + 字距 0.04 + 13sp。
- `scripts/check_areas.py` `TEST_FILE_AREA` 增 2 条（`ShelfCardStyleTest` → library、`UiKitStateCardTest` → core）；`docs/区域划分.md` 增「新增测试（v0.13.462 UI P1）」小节。
- 说明：`UiKitStateCardTest` 用 `ContextThemeWrapper(base, R.style.Theme_Comic)` 包一层，因为 `MaterialButton` 要求 Material 主题而 `ApplicationProvider` 的 context 不带应用主题。

## 三、顺手修复的回归：空态主按钮从 2026-12-19 起消失

- **发现**：本轮给 `stateCard` 加 `moreText` 时，`LibraryActivity.renderEmptyFiltered` 的尾随 lambda 报编译错误「actual type is '() -> Unit', but 'String?' was expected」。回查发现这不是本轮引入。
- **根因**：`ff98f98`（2026-12-19，空书架「看示例漫画」）在 `UiKit.stateCard` 的 `onAction` **之后**追加了 `secondaryText` / `onSecondary` 两个参数。Kotlin 的尾随 lambda 永远绑定到**最后一个形参**，于是全仓用「6 个位置参数 + 尾随 lambda」传主按钮回调的调用点全部静默改绑到 `onSecondary`；而 `secondaryText` 为 null 时 `onSecondary` 分支根本不渲染 —— 主按钮整块消失、回调永不触发，且没有任何编译错误。
- **影响面**（`grep stateCard(` 全仓 12 处尾随 lambda 调用）：
  - `LibraryActivity`：`NOT_FOUND`（重新选择）、`FAILED`（重试）、`FILTERED`（看全部）、`renderEmptyFiltered`（看全部）—— 4 处；
  - `FeedActivity`：筛选无结果（看全部）、源无内容（重新加载）、加载失败（重试）—— 3 处；
  - `OnlineActivity`：无书源（导入书源）、搜索无结果 / 源报错（管理书源）—— 2 处；
  - `RemoteActivity`：无来源（添加服务器）、读不到目录（重试）、空目录（上一级）—— 3 处。
  - 唯一正常的是 `LibraryActivity.NO_FOLDER`，因为它用的是具名 `onAction = { ... }`。
- **修复**：把 `onAction` 挪回参数表最后一位（`verticalPaddingDp` / `secondaryText` / `onSecondary` / `moreText` 在前），并在签名处加醒目注释；12 处调用点无需改动即恢复原语义。
- **回归测试**：`UiKitStateCardTest.trailingLambdaBindsToOnAction` —— 用 6 个位置参数 + 尾随 lambda 调 `stateCard`，断言主按钮渲染出来且点击触发回调。

## 四、门禁

- `python scripts/check_areas.py`：`[areas] OK：0 漏归，0 重归`（infra 302 个文件）。
- `pwsh -File scripts/gate.ps1`（第 1 次，`gate_462_run1.log`）：**编译失败** —— 暴露第三节的参数顺序回归（`LibraryActivity.kt:2837` 类型不匹配）。
- `pwsh -File scripts/gate.ps1`（第 2 次，`gate_462_run2.log`）：2544 项，4 项失败 —— 均为本轮新增测试自身问题（`percent(0, 200)` 整数除法得 0；Robolectric 里 `MaterialButton` 缺 Material 主题）。
- 定向 `testDebugUnitTest --tests UiKitStateCardTest --tests ShelfCardStyleTest`（`gate_462_targeted.log`）：通过（13s）。
- `pwsh -File scripts/gate.ps1 -Full`（最终代码态，`gate_462_full.log`）：`[debt] OK`、areas OK、**2547 项单测全绿 + lint（基线之外 0 error）**，用时 224s。
- 单测增量 17 项：`ShelfCardStyleTest` 7 + `UiKitStateCardTest` 10（2530 → 2547）。

## 五、未验证（如实记录）

- **MuMu 实机本轮未做**：`adb devices` 为空（实例 0 未启动），同时本机 VALORANT 占用约 2.5GB、按「不碰用户进程 / 不干扰」规矩没有启动模拟器。`docs/screenshots/v0.13.462/` 为空，无前后截图。
- 因此以下视觉改动只有 Robolectric 结构断言 + 源码证据，**没有真机像素量测**：卡片 2dp 进度条的粗细与配色、14sp 单行书名在 2/3 列下的截断位置、空态折叠两行 + 描边按钮的实际观感、分组标题改用 `text_title` 后的层级、阅读器 24dp 图标 + 11sp 标签在 48dp 按钮里的排版、`page_overlay` 新内边距。
- 空态主按钮回归的修复同样只有单测证据（`trailingLambdaBindsToOnAction`），未在真机逐个空态页面点验。

## 六、未改项（留给后续，附原因）

1. **阅读器底栏结构重排**（#8 芯片移入设置面板、#9 页码角标可关）：涉及 `btn_dir` / `btn_fit` / `btn_mode` 三个快捷入口的交互迁移与 `ReaderActivity` 多处文案同步（`btnDir.text` / `btnMode.text` / `btnFit.text` 等），需要真机多场景回归，本轮只做了视觉口径统一。
2. **设置页分组卡片化（圆角 16dp 容器）**：`Pages.kt` 数十处 `groupTitle` + `row*` 直接 `addView` 到 `box`，要圆角只能把每组包进容器，改动面大；本轮只做了行高分档 + 组间距 12dp。
3. **设置右侧长值改副标题 / 弹窗选择**（#13）：`UiKit.rowValue` / `rowChevron` 的 `value` 仍是半屏宽最多两行，需要逐个调用点判断改成副标题还是弹窗，属内容结构调整。
4. **译文气泡统一半透明底 + 圆角 8dp + 字号可调**（#16）：现有 `BubbleRenderer.drawBackdrop` 底色采样自页面、`inkColor` 按底色亮度选黑白字，是「不遮挡画面」的可读性方案；要改统一半透明底需重新做对比度 / 可读性实验（`BubbleReadabilityTest` / `BubbleRealPagePreview`），本轮不冒进。
5. **封面 `centerCrop` 裁切**（#2 的剩余部分）：与列宽 / 瀑布流比例策略相关，本轮未动。
6. **空态说明文字对比度**（#6 的剩余部分）：`UiKit.stateCard` 说明仍是 13sp `text_value`（日间约 2.8:1，未达 4.5:1）。改色会牵动所有空态 / 错误态卡片的观感，归入 P2「日间主题整体校对」统一处理。
7. **主按钮 46dp 高度**：`stateCard` 主按钮沿用 46dp（`Widget.Comic.Button` 的 minHeight 口径），本轮只把次级按钮提到 48dp，未改主按钮。

## 七、DeepSeek 初筛统计

- 调用次数：0；token：0；采纳：不适用。原因：本轮问题清单直接沿用 `docs/UI_现状问题对照表_v0.13.460.md` 中已逐条回源码核实的 P1 条目，不新增初筛调用。
