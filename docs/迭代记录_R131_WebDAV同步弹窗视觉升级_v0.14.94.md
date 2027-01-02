# R131 / v0.14.94 · WebDAV 进度同步弹窗表单视觉升级（用户体验与前端/UI 共享轮）

## 参考
- 用户本轮明确选题：「跨设备进度同步」（WebDAV 设置）弹窗 `Pages.showSyncDialog(a: LibraryActivity)` 纯 UI/UX 美化，不改同步协议与 `Prefs` / `WebDav` / `SyncEngine` 既有校验语义。
- 表单分组与说明层级参考 `mihonapp/mihon` 与 `komikku-app/komikku`（均 Apache-2.0）设置页「圆角分组卡 + 卡内细分隔线 + 行内标签/输入」与「重要提示独立分组」的版式思路：只借视觉分组与信息分级思路，独立实现、不复制外部代码、不引入第三方依赖；密码显隐按钮图标/文案口径直接复用本仓既有 `RemoteAddActivity` 约定。
- 复用本仓既有 `R.drawable.bg_field_card`（14dp 圆角 `bg_row` 底）、`UiKit.cardGroupContainer`（`bg_card_round` 16dp + `hairline` 描边）、`UiKit.roundedOutline`、`UiKit.text`、`R.drawable.ic_eye` / `ic_eye_off` / `ic_lock` 及 `bg_page` / `bg_row` / `text_title` / `text_value` / `hairline` / `warn` / `danger` / `accent_deep` 设计 token，不新增颜色、dimen 或 drawable 资源。
- 动手前测试契约排查：grep 两仓 `app/src/test` 未发现调用 `showSyncDialog` 或断言「测试连接」「保存并同步」按钮/弹窗文本结构的用例（`RemainingLayoutStringsTest` 针对的是 `activity_remote_add` 等布局资源，与本弹窗无关）。

## 改动
1. **纯逻辑抽离 `SyncFormVisualSpec.kt`（与 `StatsDialogVisualSpec` 同包同目录，归 `core`，零 Android View 依赖）**：
   - 常量与尺寸 token：`FIELD_URL` / `FIELD_USER` / `FIELD_PASS` / `FIELD_DIR` 键、`DEFAULT_DIR = "miaoyue"`、`FIELD_CARD_RADIUS_DP = 14`、`INPUT_SP = 14.5f`、`LABEL_SP = 12f`、`NOTE_SP = 12f`、`EYE_BUTTON_DP = 40` 等。
   - 模型与构建：`FieldSpec(key, label, hint, isPassword)` 与 `fields()` 固定输出「WebDAV 地址」「账号」「密码 / 应用密码」「子目录」4 行描述及友好示例 hint；`PasswordVisual(inputType, iconRes, contentDescription, visible)` 与 `passwordVisual(visible)` 映射掩码 `0x81`（`TYPE_CLASS_TEXT | TYPE_TEXT_VARIATION_PASSWORD`）/ 明文 `0x91`（`TYPE_CLASS_TEXT | TYPE_TEXT_VARIATION_VISIBLE_PASSWORD`）、`ic_eye` / `ic_eye_off`、`显示密码` / `隐藏密码`（默认 `visible=false` 掩码）；`SecurityNote(title, detail, isWarning)` 与 `securityWarnings(unreadable, secretSupported)` / `securityNotes(secretSupported)` 分别生成置顶警示（0~2 条）与底部 4 条常规安全说明（当 `secretSupported=false` 时最后一条如实改为「明文仅存本机、不随备份导出」）。
2. **`showSyncDialog` 视图重构（两仓 `Pages.kt` 各自读上下文替换同一方法区间，改后同步弹窗段一致）**：
   - 外层沿用 `androidx.appcompat.app.AlertDialog`（主题 `bg_dialog` + `radius_dialog` 20dp 圆角窗口，与 R130 一致），内容 `ScrollView` 包纵向根 `LinearLayout` 铺 `R.color.bg_page`（日间暖米白 / 夜间深暖黑），左右 12dp、上 4dp、下 8dp 内边距。
   - **置顶警示卡**：仅当 `warnings` 非空（`Prefs.syncPassUnreadable(a)` 或 `!SecretStore.supported`）时挂在最上方；`bg_row` 圆角底 + 1dp `warn` 描边 + `UiKit.roundedOutline`，头部 `ic_lock`（tint `danger`）+「安全提醒」，每条警示给 `danger` 加粗小标题与 `text_value` 说明。
   - **表单圆角分组卡**：使用 `R.drawable.bg_field_card` + `roundedOutline(14dp)`，4 行之间插入左右缩进 14dp 的 1dp `hairline` 分隔线；每行 `UiKit.text` 12sp `text_value` 标签 + 去默认背景（`background = null`）的 `EditText`（14.5sp、`text_title` 字色、`text_value` hint 色、舒适内边距）。密码行右侧放普通 `ImageView` 眼睛按钮（40dp×40dp、内边距 8dp、`setColorFilter(text_value)` 适配日夜模式、可点击可聚焦），切换时由 `applySyncPassVisual` 设置 `inputType`、`Typeface.DEFAULT`、`setSelection(text.length)` 与图标/`contentDescription`。所有 TextView 均经 `UiKit.text` 构造，**无匿名 `object : ImageView/TextView/EditText` 子类化**。
   - **测试行为明确提示与底部说明卡**：表单卡下方 11.5sp 小字写明「『测试连接』会先保存当前填写的配置再测试」，原「测试连接」先校验再写 `Prefs` 后 `testSync(a)` 的行为完全不变；底部「安全与使用说明」用 `UiKit.cardGroupContainer` 卡片，4 条圆点（`accent_deep`）+ 12sp `text_value`「小标题：说明」逐条排列，保留 http 明文风险、公网仅 https 而局域网/本机可用 http、目录需事先建好（留空默认 `miaoyue`）、密码本机加密存储且不随备份离开本机。
   - **按钮与软键盘**：三个原生按钮文案、校验、`Prefs` 保存、`runSync` / `testSync` 调用保持不变；`show()` 后将主按钮与「测试连接」设为 `accent_deep`、「关闭」设为 `text_value`，并给窗口设置 `SOFT_INPUT_ADJUST_RESIZE` 让弹窗随软键盘缩放、内部 `ScrollView` 滚动避免输入框被挡。`testSync(a)` 私有方法原样保留未改。
3. **双登记与硬约束**：
   - 两仓 `scripts/check_areas.py` 分别登记 `ROOT_FILE_AREA["SyncFormVisualSpec"] = "core"` 与 `TEST_FILE_AREA["SyncFormVisualSpecTest"] = "core"`，`docs/区域划分.md` 同步补充主文件与测试条目。
   - `SyncFormVisualSpec.kt` 与 `SyncFormVisualSpecTest.kt` 两仓逐字节一致（`cmp` 通过），`Pages.kt` 同步弹窗区间两仓一致，文件其余分叉未动。
   - 未新增偏好键，未改 `Prefs.kt` / `Backup.kt` / `WebDav` / `SyncEngine` 校验或协议逻辑，未改 `applicationId`、`keystore.properties`、`app/build.gradle`，未引入第三方依赖。

## 验证
- 两仓 `python scripts/check_areas.py`（`[areas] OK` 0 漏归 0 重归）与 `python scripts/check_debt.py`（`[debt] OK`）均通过；新增代码无匿名 View 子类。
- `SyncFormVisualSpecTest.kt` **10 项纯 JVM 单测**（无 Robolectric，两仓 XML 实测 10 tests / 0 failures / 0 errors）：覆盖 4 字段顺序与密码标记、标签单行与友好示例 hint、默认掩码映射、明文状态映射与 class/variation 掩码位、正常态无警示、密码解不开警示、低系统不支持加密警示及双警示并列、4 条核心安全要点齐全、不支持加密时存储文案如实调整、尺寸与圆角 token 合法区间。
- 本地 `:app:lintDebug`（设 `JAVA_HOME` / `ANDROID_HOME` 后在独立终端串行执行）：公开 `BUILD SUCCESSFUL in 1m 25s`（`lint_r131_public.log`），个人 `BUILD SUCCESSFUL in 38s`（`lint_r131_personal.log`）；两份 `lint-results-debug.xml` 中 error 均为 **0**、`AppCompatCustomView` 计数均为 **0**。全程未执行 `assembleRelease`。
- 门禁（设 `JAVA_HOME` / `ANDROID_HOME` 后串行跑 `scripts/gate.ps1` 重定向日志至 CHAT，均 `$LASTEXITCODE=0` 且尾部 `[gate] OK`）：
  - 公开：`gate_r131_public.log` **3591** 项单测全绿（用时 **85s**，较 R130 的 3581 恰增 10 项）。首跑（保留副本 `gate_r131_public_attempt1.log`）因新测试把 `inputType` 的 class 掩码误写为 `0xFF`（`0x91 and 0xFF = 145`）导致 1 项断言失败（3588 项中 1 失败），改为 `TYPE_MASK_CLASS` 值 `0x0F` 并补 variation 掩码断言后重跑全绿。
  - 个人：`gate_r131_personal.log` **3652** 项单测全绿（用时 **115s**，较 R130 的 3642 恰增 10 项），一次通过无重跑。

## 已知边界
- 「保存并同步」「测试连接」按钮点击后的原有行为包含弹窗关闭与 toast 结果反馈（含地址校验失败时原 AlertDialog 自动关闭语义），本轮为不改变既有预期未改按钮回调生命周期，只做了按钮配色与表单内输入体验升级。
- 「公网仅 https」与「密码本机加密存储」规则本身由 `CleartextPolicy` 与 `SecretStore` 决定，本轮只在 UI 上分级呈现；`!secretSupported`（Android 6 以下）时原逻辑本就明文保存密码，底部存储条目同步改为如实提示明文仅存本机、不进备份。
- 外层窗口仍用主题 `bg_dialog`（日间白 / 夜间 `#424242`）20dp 圆角，内部内容铺 `bg_page` 与圆角卡片，与 R130 统计弹窗口径一致；未做本地真机/模拟器截图验证（未跑 `hdc`）。
- 按用户指令本轮本地不构建任何个人 APK、兼容 APK 或 `assembleRelease`，统一待 v0.14.100 后补建（预计个人 vc 640，公开分支 rev-list 计数预计 619）。
