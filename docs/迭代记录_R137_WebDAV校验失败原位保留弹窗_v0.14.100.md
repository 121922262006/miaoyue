# R137 / v0.14.100 · WebDAV 同步弹窗校验失败原位保留与里程碑收官（用户体验与前端/UI 共享里程碑轮）

## 参考
- 用户本轮明确选题：WebDAV「跨设备进度同步」弹窗 `Pages.showSyncDialog` 遗留 UX 刺头——`Builder.setPositiveButton` / `setNeutralButton` 回调结束后框架会无条件 dismiss，即使 `WebDav.Config(u, "", "").validate()` 或 `CleartextPolicy.hint(u)` 已返回错误、页面弹了 toast，弹窗也已关闭，用户只能重开重填。
- 校验提示归位交互参考 `mihonapp/mihon`（Apache-2.0，只借「表单字段内联 `error` 提示 + 校验不通过保留当前对话框上下文」的交互思路，独立实现、不复制代码、不引入第三方依赖）。
- 里程碑背景：R122–R137（v0.14.85–v0.14.100）围绕阅读器与书架/设置弹窗做圆角分组卡、状态原位反馈与轻量纯逻辑抽离；R137 作为 v0.14.100 收官轮收口该 WebDAV 表单刺头，并按用户指令恢复本地个人 APK 与旧钥匙兼容包构建归档。
- 测试契约排查：两仓 `app/src/test` grep `showSyncDialog` / 「保存并同步」/ 「测试连接」均无针对按钮点击关窗的断言；`SyncFormVisualSpecTest` 原有 10 项纯 JVM 用例。本轮不改 `WebDav.kt`、`CleartextPolicy.kt`、`Prefs.kt` 或布局资源。

## 改动
1. **`Pages.showSyncDialog` 接管按钮点击回调（两仓分别修改函数块）**：
   - `AlertDialog.Builder` 的 positive/neutral 改传 `null` 监听，在 `dlg.show()` 后对 `BUTTON_POSITIVE` 与 `BUTTON_NEUTRAL` 显式 `setOnClickListener`，绕开 Builder 默认点击后自动 dismiss 的行为；保留原按钮颜色、`SOFT_INPUT_ADJUST_RESIZE` 与 negative「关闭」按钮。
   - 新增局部 `validateUrlField()`：读取 `url.text.toString()`，依次调用 `WebDav.Config(u, "", "").validate()` 与 `CleartextPolicy.hint(u)`，交 `SyncFormVisualSpec.urlError` 归并；有错误时设置 `url.error = msg`（高亮具体地址字段）并保留原 `Feedback.warn(a, msg, 30)`，直接返回 `false`，**不写任何 Prefs、不调用 `runSync`/`testSync`、不关闭弹窗**。
   - 为 `url` 添加普通 `TextWatcher`（使用文件已导入的 `android.text.TextWatcher` / `Editable`，无匿名 View 子类化）：文本变化时若 `url.error != null` 则清空 `url.error`；其余字段本身不设置 error，无报错残留。
   - 新增局部 `saveSyncForm()`：校验通过后执行与原代码完全一致的 `Prefs.setSyncUrl(a, u)`、`setSyncUser`、`setSyncPass`、`setSyncDir(dir.text.toString().ifBlank { SyncFormVisualSpec.DEFAULT_DIR })`。
   - 「保存并同步」校验通过后先 `dlg.dismiss()` 再 `runSync(a)`，与原行为一致；「测试连接」校验通过后保存配置并调用 `testSync(a)`，**不再关闭弹窗**（本轮体验优化：方便用户对照连接成功/失败结果后直接修改地址或凭据重试，连接进度仍由原有 loading/toast 反馈呈现）。
2. **纯逻辑扩展 `SyncFormVisualSpec.urlError`**：
   - 签名 `urlError(rawUrl: String, validateError: String?, cleartextError: String?): String?`，零 Android View 依赖；优先返回非空 `validateError`（trim 后），其次对 `rawUrl.isBlank()` 做防御性兜底返回 `"WebDAV 地址不能为空"`，最后返回非空 `cleartextError`（trim 后）；上游空白字符串错误视为无错误。
   - `SyncFormVisualSpecTest.kt` 在原 10 项上新增 **7 项**纯 JVM 单测，总数 **17 项**，覆盖双通过返回 null、形态错误优先于明文提示、validate 为 null/空白时采用明文提示、忽略空白明文提示、空白 rawUrl 防御兜底、显式 validate 错误优先于空地址兜底、多行明文提示正文完整保留。
3. **文件登记与边界**：
   - 未新增源码/测试文件，只扩既有 `SyncFormVisualSpec` 与既有测试，因此**无需改动 `scripts/check_areas.py` 或 `docs/区域划分.md`**（两仓 `check_areas.py` 实测 `[areas] OK`，`SyncFormVisualSpecTest` 两仓 XML 实测 17 tests / 0 failures / 0 errors）。
   - 未新增偏好键、未改 `Prefs.resetReadingSettings` / `Backup.ALL_GLOBAL_PREFS_KEYS` / `Prefs.seedBookSettings`，未引入第三方依赖，未改 `applicationId`、签名或版本号硬编码（版本与 vc 由既有 tag 推导）。

## 验证
- 两仓 `python scripts/check_areas.py` 与 `python scripts/check_debt.py` 均通过；`showSyncDialog` 函数块、`SyncFormVisualSpec.kt`、`SyncFormVisualSpecTest.kt` 两仓 `cmp` 逐字节一致。
- 门禁与 lint（PowerShell 工具设 `JAVA_HOME=C:\Java\temurin-17`、`ANDROID_HOME=C:\Users\17003\AppData\Local\Android\Sdk`）：
  - - 公开：`gate_r137_public.log` 退出码 0、尾部 `[gate] OK`，**3657** 项单测全绿（用时 **133s**，较 R136 的 3650 恰增 7 项），一次通过；`lint_r137_public.log` `BUILD SUCCESSFUL in 1m 46s`，`lint-results-debug.xml` 中 `severity="Error"` 为 **0**、`AppCompatCustomView` 为 **0**。
  - 个人：`gate_r137_personal.log` 退出码 0、尾部 `[gate] OK`，**3718** 项单测全绿（用时 **134s**，较 R136 的 3711 恰增 7 项），一次通过；`lint_r137_personal.log` `BUILD SUCCESSFUL in 1m 44s`，`lint-results-debug.xml` 中 `severity="Error"` 为 **0**、`AppCompatCustomView` 为 **0**。
- 本地 APK 构建归档：里程碑轮恢复 `assembleRelease` 与旧钥匙兼容包（arm64）构建，严格在 commit/tag 完成后、HEAD 精确位于 `v0.14.100-personal.153` 且工作区干净时执行；兼容包使用本轮实时备份后缀 `.orig.r137` 和 Python `try/finally` 保证恢复。实测结果记入 `rounds_progress.md` 与发版汇报。全程未执行 `hdc`、未安装或推送任何 APK 到设备。

## 已知边界
- 公网明文错误文案本身为多行说明，显示在 EditText 原生 `error` 浮泡中时会带换行（与 `Feedback.warn` 文案一致）；输入任意新地址后浮泡立即清除。
- 「测试连接」保持弹窗打开期间若用户再次点击测试或修改表单，连接测试仍读取点击保存时写入 `Prefs` 的那份配置（沿用 `SyncEngine.test(a)` 既有机制）；未做真机/模拟器截图或网络连通验证（不执行 `hdc`）。
- 兼容包临时把 `applicationId` 改为 `com.dsh.comic` 仅存在于本地未提交构建阶段，构建后由 `finally` 恢复并核验 `git status`/`git diff` 干净，绝不 commit 或推送。
