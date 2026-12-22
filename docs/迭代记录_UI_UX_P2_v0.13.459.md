# 迭代记录：UI/UX P2 收尾（v0.13.459）

日期：2026-12-22。本轮接续 v0.13.458 的 UI/UX 审查 P2 清单，完成四项高价值低风险改动并补齐单测与模拟器走查：
云端 LLM 就地编辑、本地模型存储汇总与下载进度、单页翻译失败提示与重试、批量导入失败清单与行无障碍。
上色 / 1.7B / 3B 不投入；未改用户进程。

## 一、代码改动

### 1. 云端 LLM 已保存配置就地编辑（`llm/CloudProfileEdit.kt` + `Pages.kt`）

- 新增 `CloudProfileEdit.kt`：`Form` / `prefill` / `keyHint` / `resolveKey` / `apply` / `targetIndex`，
  把「编辑态回填、Key 不回显、留空保持原 Key」做成可测纯逻辑。
- `Pages.kt` 的 `openCloudEditor` 改为 `(Int?) -> Unit`：传下标进入编辑态；
  回填名称 / URL / 模型，Key 输入框留空并显示 hint「API Key（留空保持原 Key 不变）」；
  标题改为「编辑云端 LLM 配置」，保存按钮为「保存修改」，保存后原位替换由 `targetIndex` 保持选中下标。
- 配置列表新增「编辑当前配置」行；新增 / 编辑 / 删除后关闭列表弹窗，避免弹窗内容陈旧。
- 「测试连接」走 `resolveKey`：编辑态 Key 留空时用已保存的 Key，测试也能验证原配置。
- 新增 `CloudProfileEditTest` 覆盖 prefill、Key 保持、targetIndex、表单校验等。

### 2. 本地模型管理：存储占用汇总 + 下载进度（`llm/LlmModelManager.kt` + `Pages.kt`）

- `LlmModelManager.kt` 新增进程级下载状态 `DownloadState` / `activeDownloadState` / `updateDownloadState`；
  存储统计 `StorageEntry` / `StorageUsage` / `storageUsageOf` / `storageUsage` / `fmtStorageSummary`。
- `Pages.llmModelSummary` 优先显示「正在下载 <模型> · fmtProgress」；
  模型对话框用 `setCustomTitle` 同时显示标题与存储汇总
  （如「已下载 1 个模型 · 共 1.1 GB（可在列表里点已下载模型删除释放空间）」；
  存在未完成 `.part` 时补「另有 1 个未完成下载占 962 MB」）。
- `startLlmDownload` 进度回调更新进程级状态并刷新设置页对应行的摘要；`try/finally` 与取消按钮都会清空状态，
  不会把「正在下载」残留在设置行或弹窗标题。
- 说明：本轮只做页内（对话框标题 + 设置行）进度，不额外发系统通知；下载进度在任务进行页可见已满足需求，
  系统通知通道需要额外权限与通知生命周期管理，成本高且收益低。
- 新增/扩充 `LlmModelManagerTest`（存储汇总、`.part` 统计、进度格式等）。

### 3. 单页翻译失败：页内提示 + 重试（`TranslateFailureState.kt` + `ReaderActivity.kt`）

- 新增纯状态机 `TranslateFailureState.kt`（已登记 `scripts/check_areas.py` 为 `reader`）：
  失败页 / 文案、`onRetryRequested`（仅同页且当前无进行中任务才允许，避免叠加任务）、
  `onPageChanged` 清除、`onSuccess` 清除。
- `ReaderActivity.translateCurrentPage` 在取图失败 / OCR 返回 null / bubbles 为空 / 异常分支统一进入失败态，
  显示与既有文案一致的页内卡片；成功或重新发起翻译时清除。
- 新增底部卡片 `renderTranslateFailure`：提示文案 + 「重试」「关闭」，`addContentView` 挂底部（bottomMargin 88dp）；
  翻页走 `onPositionChanged → syncTranslateFailure` 自动清除，失败状态不会跨页残留。
- 新增 `TranslateFailureStateTest`（重试同页防重入、翻页清除、成功清除）。

### 4. 批量导入失败清单可复制 / 查看 + 行无障碍（`ImportController.kt` + `LibraryA11y.kt` + `UiKit.kt`）

- 导入失败弹窗标题「这些没导进来（N 本）」，正文由 `formatImportFailureLines` 生成：默认最多列 20 条，
  超出追加「…另有 N 本失败，点「复制清单」可复制全部」；超过 20 条提供「查看全部」二级弹窗（`formatImportFailureCopy` 全量）；
  「复制清单」写入系统剪贴板并 toast「已复制 N 本失败清单」。
- 走查中发现并修复两处源码级缺陷：
  - `LibraryScanner` 对损坏 / 文本改名的 ZIP 仍以 `pageCount=0` 收进书架，导致导入成 0 页空书且不进失败清单；
    现 `ComicCache.import` 对 ZIP 且 `pageCount <= 0` 返回 null，不再收空书，交给批量导入计入失败清单（与 RAR 校验、DeviceScanner 过滤口径一致）。
  - `ComicCache.import` 内部 `runCatching` 吞异常返回 null 时，`lastFailure` 为空，失败原因只显示笼统「请求失败」；
    新增 `importFailureReason(Throwable?)`：有异常走归一化原因，否则显示「文件不可读或已损坏」。
- `LibraryA11y.rowDescription(title, value)` 并接入 `UiKit.rowValue` / `rowChevronPair` / `rowActionPair` 的
  `contentDescription`（如「本地翻译模型，Qwen2.5 1.5B (Q4) · 手机推荐 · 已下载，待加载」）；
  `chevron` 图标标 `IMPORTANT_FOR_ACCESSIBILITY_NO`，避免读屏重复念装饰图标。
- 扩充 `ImportControllerTest`（失败清单截断、溢出提示、复制全量、默认失败原因）与 `LibraryA11yTest`。
- 区域规则：`scripts/check_areas.py` 登记 `TranslateFailureState → reader`，`docs/区域划分.md` 同步。

## 二、门禁

- `python scripts/check_areas.py`：OK，0 漏归 / 0 重归。
- `pwsh -NoProfile -File scripts\gate.ps1`：通过，**2429 项单测全绿**（用时 106s）。

## 三、MuMu 12 模拟器验证（x86_64，1280×720 横屏逻辑坐标，`127.0.0.1:16384`）

使用当前工作树 debug 包（`app-x86_64-debug.apk`，`com.dsh.comic`），未触碰 NarutoScript / 用户进程。
截图存放在 `docs/screenshots/v0.13.459/`：

| 项 | 截图 | 结果 |
|---|---|---|
| 云端 LLM 就地编辑 | `01_cloud_edit_prefilled.png`、`02_cloud_config_list.png`、`03_cloud_edit_modified.png` | 打开「编辑当前配置」：标题「编辑云端 LLM 配置」、名称 / URL / 模型已回填、Key 留空且 hint 正确；改模型保存后 prefs 仍为 1 条、`keyPreserved=True`、下标保持 0 |
| 模型存储汇总 / 下载进度 / 断点汇总 | `04_model_dialog_storage.png`、`05_model_download_progress.png`、`06_model_dialog_with_partial.png` | 对话框自定义标题显示「已下载 1 个模型 · 共 1.1 GB…」；下载中同时显示进度对话框与设置行「正在下载 Qwen3 4B (Q4)…3% · 89 / 2382 MB · 13.8 MB/s」；取消后显示「另有 1 个未完成下载占 962 MB」，随后删除 `.part` 恢复干净 |
| 单页翻译失败 / 重试 / 清除 | `07_reader_failure_retry.png`、`08_reader_success_clears_failure.png` | 空白页 OCR 后显示页内卡片「这一页没认到文字 / 重试 / 关闭」；点重试后同页同文案重新出现；翻到下一页翻译成功后卡片自动消失 |
| 批量导入失败清单 / 复制 | `09_import_failure_list.png`、`10_import_failure_copied.png` | 对 `import_test` 中损坏的 `bad3.cbz` 执行批量导入：弹出「这些没导进来（1 本）／bad3：文件不可读或已损坏／关闭／复制清单」；点复制后 toast「已复制 1 本失败清单」（uiautomator 文本可证） |
| 设置行无障碍 | uiautomator dump（无独立截图） | 设置页多行 `content-desc` 带「标题，值」，例如「本地翻译模型，Qwen2.5 1.5B (Q4) · 手机推荐 · 已下载，待加载」 |

验证后已清理测试数据：删除模拟器书架缓存中的 `bad` / `good` / `blank_manga` 测试书及 `import_test*`、`blank_manga`、`import_fail` 等测试目录，`ja_manga` 原图已还原。

## 四、未改项说明

- 模型下载暂未接系统通知栏进度（见上文第 2 项原因）。
- 更广泛的源码级全面审查（Pages 全部页面与弹窗、阅读器手势/缩放、书架导入、翻译/模型、Prefs、主题资源）
  与按用户旅程的 MuMu 全量走查列为下一轮主线，本轮只收尾已确认的 P2 项。