# 迭代记录：UI 专项 P2 + MuMu 走查修复（v0.13.464）

日期：2026-12-22。本轮两件事：① 补做之前因游戏占用而推迟的 **MuMu 实机走查**（v0.13.462 UI P1 + v0.13.463 小说 N3），抓到 2 个真 bug；② **UI 专项 P2** 里本批能落地的部分：日间弱化文字对比度校对、书架角标色资源化。未调用 DeepSeek（0 次 / 0 token）。

## 一、MuMu 实机走查（实例 0，Android 12，1280×720，密度 1.5，debug 包 `com.dsh.comic` 0.13.463）

游戏关闭后 `adb connect 127.0.0.1:16384` 恢复。走查只读量测 + 截图；测试小说（`测试小说.txt` 8 章）经 SAF 导入后用完即删，`/sdcard/Download/测试小说.txt` 已清理。

| 面 | 实机观察 | 结论 |
|---|---|---|
| 书架 · 继续阅读横幅 | 「上次读到 第 1 / 3 页 · 34%」+「阅读日期 2026/12/22 15:10」两行；**没有**「进度 xx%」胶囊 | v0.13.462 生效（`docs/screenshots/v0.13.462/01_shelf_continue_line.png`） |
| 书架 · 卡片 | 书名单行、卡片圆角 12dp；**书名下没有细进度条** —— 但横幅同一本书显示 34% | **bug 1**（`v0.13.462/02_shelf_card_single_line.png`） |
| 设置页 | 分组标题「阅读偏好」改用 `text_title` 后清晰可读，行高一致 | v0.13.462 生效（`03_settings_group_title.png`） |
| 阅读器 · 沉浸态 | 底部浮层页码「1 / 3」胶囊正常 | 正常（`04_reader_page_overlay.png`） |
| 阅读器 · 工具栏 | 顶栏书名+「共 3 页」不被状态栏裁切；底栏滑块 / 页码「1 / 3」/ 三枚芯片 / 自动·书签图标 24dp + 11sp 标签均完整 | v0.13.462 生效（`05_reader_toolbar.png`） |
| 小说书架 | 空态文案 + 导入按钮；SAF 多选（长按选中 → 选择）导入 TXT 成功；有书网格 3 列 + 文字封面 + 「8 章 · 5208 字」；多选删除确认弹窗正常；删除后进度键清掉 | 正常（`v0.13.463/01_novel_shelf_empty.png`、`02_novel_shelf_imported.png`） |
| 小说阅读页 · 滚动 | 顶栏书名、章节标题、正文、底栏「测试小说 · 第 1/8 章 · 0%」正常；无「正在载入…」残留 | v0.13.463 生效（`03_novel_reader_scroll.png`） |
| 小说阅读设置弹窗 | 字号 18 sp / 行距 1.3x / 段距 10 dp / 页边距 20 dp / 背景 跟随日夜 / 翻页方式 / 音量键 开 | 正常（`04_novel_settings_dialog.png`） |
| 小说阅读页 · 翻页 | 切到左右翻页后正文渲染出来了，但**文字是黑色**（夜间主题下黑压黑，几乎不可读）；左滑翻页成功（两页截图哈希不同） | **bug 2**（`05_novel_reader_page_bug_black_text.png`） |

### bug 1：只读到第 1 页（`last = 0`）的书不画卡片进度条

- 根因：`ShelfCardProgress.visible(last, total)` 判 `last > 0 && total > 0`。刚打开停在第一页的书 `Prefs.lastPage` 仍是 0，与「从未打开」无法区分 → 横幅按 `percent(0, 3) = 34%` 显示了进度，卡片却不画条。
- 修复：`visible(last, total, opened)` = `total > 0 && (last > 0 || opened)`；`LibraryAdapter.onBindViewHolder` 传 `opened = Prefs.openedAt(activity, comic.key) > 0`。
- 修复后实机：`docs/screenshots/v0.13.464/01_shelf_card_progressbar_fixed.png`（书名下出现 2dp 橙色进度条，约 1/3 满）。

### bug 2：翻页模式正文恒为黑色（夜间 / 夜间背景档不可读）

- 根因：`NovelPaging.paintOf` 把 `color` 写死成 `0xFF000000`；`NovelPageView` 虽存了 `textColor`（`setColors` / `loadChapter` 都设了）却从未用到 `onDraw` —— 滚动模式走 TextView 用 `colors.text` 所以白天看着正常，翻页模式一直是黑字。白天底色 #FAF7F3 上黑字看不出问题，夜间（跟随日夜 · 夜间 #121212）就是黑压黑。
- 修复：`NovelPaging.Config` 增加 `textColor: Int = 0xFF000000.toInt()`（默认黑字，既有单测/调用不受影响），`paintOf` 用 `cfg.textColor`；`NovelPageView.loadChapter` 用 `cfg.copy(textColor = colors.text)` 构建布局。
- 修复后实机：`docs/screenshots/v0.13.464/02_novel_page_night_text_fixed.png`（夜间主题下正文 #C9C2BC 浅色，清晰可读；底栏「1/3 页」）。

## 二、UI P2 落地项

### 1. 日间弱化文字对比度（对照表 #18，含 v0.13.462 遗留 #6）

- `values/colors.xml`：`text_value` 日间 `#9C9490` → `#6E655F`。
  - 旧值：对 `bg_page #FAF7F3` 2.79:1、对 `bg_row #FFFFFF` 2.98:1（13sp 说明、14sp 行值、12sp 副标题全部低于正文 4.5:1）。
  - 新值：对 `bg_page` **5.33:1**、对 `bg_row` **5.69:1**。
  - 夜间 `#9A908A` 实测 5.84:1 / 5.31:1 已达标，未动。
- 受益面：`UiKit.stateCard` 说明文字（462 遗留的空态说明对比度）、`UiKit.value` 行值、`rowSwitchSub` 副标题、`pageHeader` 副标题、书架/小说书架副标题等所有走 `text_value` 的弱化文字。

### 2. 书架角标 / 搜索高亮色收口（对照表 #19 部分）

- `LibraryAdapter` 里的硬编码色值（`0xE6FF7A59` / `0x99000000` / `0xB3000000` / `0xB3247A4B` / `HIGHLIGHT_BG 0x66FFB300`）抽成 `colors.xml` 命名资源，代码统一走 `badgeColor(R.color.*)`，删掉 companion 里的 `HIGHLIGHT_BG` / `FINISHED_BG`：
  - `badge_selected` `#E6FF7A59`（多选已选）、`badge_unselected` `#99000000`（多选未选）、`badge_reading` `#B3000000`（进行中）、`badge_finished` `#B3247A4B`（已读）、`search_highlight` `#66FFB300`（搜索命中）。
  - 日夜同值（压在封面 / 卡片上的恒定 chrome，与 `reader_*` 同口径）。
  - `badge_finished` 保持 ok 色相压深一档：白字压 `ok #3DBE7B` 仅 2.37:1，压 `#247A4B` 5.30:1（注释已写明，不直接换成 `@color/ok`）。

## 三、测试与门禁

- `ShelfCardStyleTest`：`visible` 改三参；新增 `openedButStillOnFirstPageStillShowsBar`（last=0 + opened → 画条）。
- `NovelReaderCoreRobolectricTest`：新增 `pageModeLayoutUsesConfiguredTextColor`（默认黑字；夜间 #C9C2BC / 夜间背景档 #B8B1AA 进 layout paint）。
- `python scripts/check_areas.py`：OK，0 漏归 / 0 重归。
- `pwsh -File scripts/gate.ps1 -Full`（`translate-eval/gate_464_full.log`）：`[debt] OK`、areas OK、**2556 项单测全绿 + lint（基线之外 0 error）**，用时 149s。单测增量 2 项（2554 → 2556）。
- 实机复验：修复后重新安装 debug 包，`ja_manga` 卡片出现进度条；翻页模式夜间正文为浅色（见第一节截图）。

## 四、未改 / 未验证

- **大屏 / 横屏 / 折叠屏（#20）**：漫画书架列数仍是 `Prefs.spanCount` 默认 3、不随屏宽变化（小说书架已按宽度 ≥600dp 切 4 列）；横屏 1280×720 下 3 列封面高 544px，书名与进度条要滚动才可见（实机走查所见），本轮未动列数策略。
- **语义徽标（#19 剩余）**：模型弹窗徽标 P0 已用语义色；翻译失败态徽标、浮层以外的状态色未继续收口。
- **无障碍巡检**：图标 `contentDescription` / 触控目标 ≥ 48dp 的逐项核对未做（P0/P1 已顺手补过一部分）。
- **日间模式实机截图未取**：模拟器当前是夜间主题；日间对比度为计算值（公式见第二节）。
- **未在真机（手机）验证**；桌面走查仍受 MuMu 横屏 1280×720 限制。

## 五、DeepSeek 初筛统计

- 调用次数：0；token：0。本轮问题来自实机走查 + 对照表 #18/#19，不需要初筛。
