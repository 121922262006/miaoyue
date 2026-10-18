# 任务调度表：comic_reader 低配 → 中配 → 高配

> 本目录下的任务卡都是**自包含**的，可整篇复制给外部 AI。
> 本表只解决一件事：**哪些能同时派，哪些必须排队**。

## 一、核心约束：文件冲突

所有任务并行度的唯一依据是**文件占用**。同一时刻，一个文件只能被一个任务改。

| 文件 | 被谁占用 | 说明 |
|---|---|---|
| `ReaderActivity.kt` | **T1 独占** | 全项目最热的文件（2600+ 行）。任何要动它的任务必须排在 T1 合并之后 |
| `MangaOcr.kt` | **T2 独占** | |
| `Pages.kt` | T3 | 只加一个入口，≤30 行 |
| `tasks/TranslateTask.kt` | T4 | 只允许新增字段 |
| `ColorizeBackend.kt` | **暂无人动** | 里面有三个实测修复不许回退，接线由交付方自己做 |

新建文件的目录（`llm/`、`color/`、`GlossaryActivity.kt`）互不重叠，天然可并行。

## 二、批次 A：现在就能同时派（6 张，零冲突）

| 卡 | 名称 | 改/建的文件 | 档位 | 为什么在这个批次 |
|---|---|---|---|---|
| **T1** | 接渲染链 | `ReaderActivity.kt` | 中配 P0 | 不接就永远看不到气泡覆盖 |
| **T2** | OCR 加固 | `MangaOcr.kt` | 中配 P1 | 内存泄漏 + OOM 崩溃 + 缓存并发 |
| **T3** | 术语表管理 | `GlossaryActivity.kt`(新)、`Pages.kt` | 中配 P1 | 术语表当前是死代码，掩码恒空转 |
| **T4** | 后台翻译执行器 | `tasks/TranslateRunner.kt`(新)、`TranslateTask.kt` | 中配 P1 | 现在只能一页页手点 |
| **T5** | 本地 LLM 接口层 | `llm/*.kt`(新 ×3)、测试 | **高配 P0** | 高配第一步：接口 + Prompt + 模型管理 |
| **T6** | 上色调色板 | `color/*.kt`(新 ×2)、测试 | **高配 P1** | 跨页串色的根因是逐页独立推理 |

**验证过的冲突情况**：T1 碰 `ReaderActivity`，T2 碰 `MangaOcr`，T3 碰 `Pages` + 新文件，T4 碰 `tasks/`，T5 碰 `llm/`，T6 碰 `color/` —— 六个集合两两不相交。

## 三、批次 B：等批次 A 全部合并、编译通过后再派

| 卡 | 名称 | 依赖 | 说明 |
|---|---|---|---|
| **T7** | 译文/原文切换开关 | T1 合并后 | 改 `ReaderActivity.kt`，要基于 T1 的新结构写 |
| **T8** | LLM native 集成 | T5 合并后 | CMake / NDK / JNI / 推理循环。**不建议外包**，构建系统风险高，交付方主导 |
| **T9** | 钉色约束 + 吸附接线 | T6 合并后 | 改 `ColorizeBackend.kt`，必须在已有三个修复之上加，不能重写 |
| **T10** | 文本硬编码抽取 | 全部合并后 | 1656 处中文字面量，纯机械活，**但会碰所有文件**，必须最后做 |

## 四、验收流程（每张卡回来后）

1. **查越界**：`git status` 对比，确认只改了卡里允许的文件。越界直接打回，不进入下一步
2. **读关键改动**：不看全文，只看卡里「自检」问到的那几处
3. **编译**：`:app:assembleDebug`（约 60 s）
4. **单测**：`:app:testDebugUnitTest`（约 70 s）
5. **端到端**（中配相关）：装机到 `emulator-5556` → 开 `test_rawbw12.cbz` → 翻译本页 → 看气泡覆盖 / 竖排 / 术语一致
6. **合并**：`cp` 到项目目录 → 再跑一次编译确认 → 分块 commit

## 五、环境备忘

```bash
export JAVA_HOME=/c/Users/17003/android-dev/jdk17/jdk-17.0.20+8
GRADLE=/c/Users/17003/android-dev/gradle-8.7/bin/gradle.bat
```

- 内存：开工前确认空闲 ≥ 2 GB（`vmmemWSL` 空闲时会自己回收，不必强行 `wsl --shutdown` —— 那个命令被安全策略拦着）
- 设备：`emulator-5556`（mumu，无 GMS）+ `2HMYD22331403589`（华为真机）
- 交付目录：`C:/Users/17003/.zcode/workspace/default/glm_outbox/<任务号>/`，保持 `app/src/main/java/...` 相对结构

## 六、已知但**不在**本批任务里的问题

以下问题审查时发现了，但修复会跨越文件边界，故意留到后续：

- `TranslateStore` 的 manifest 没有任何 UI 读它 → 落盘了但没人看（T7 一起解决）
- `Prefs.caiyunToken()` 清空输入会回落到公开测试 Token，用户无法关掉在线翻译
- 整页气泡一次塞进一个彩云请求，数组条数上限未验证（需真机）
- 跨章批量翻译（T4 只做单章）
- `PageLoader` 在后台任务里如何重建会话（T4 通过复用调用方的 loader 绕过）

## 七、执行记录

### 批次 A：2026-10-19 01:22 全部合并完成 ✅

| 项 | 结果 |
|---|---|
| 合并 | T1–T6 六个目录全部并入 `app/`，原文件已备份 |
| 编译 | `:app:compileDebugKotlin` 通过（3 个良性 warning） |
| 单测 | **1081 条，0 失败**（新增 33 条：T4 16 / T5 10 / T6 7） |
| 打包 | `:app:assembleDebug` 通过，APK 177 MB |
| 端到端 | ⚠️ 未做（装机被中断） |

**外部 AI 交来的代码全部没有编译过**，五处编译期错误是合并后才发现并修的：

| 文件 | 错误 | 修法 |
|---|---|---|
| `MangaOcr.kt:365` | block body 最后一句 `synchronized{}` 缺 `return` | 加 `return` |
| `Palette.kt:105` | `Float` 累加进 `DoubleArray` 用 `+=` → No set method | 显式 `a[j] = a[j] + x` |
| `LlmPrompt.kt:88` | 3 个字符 `」→「` 塞进单引号 char 字面量 | 改双引号字符串 |
| `TranslateProgressTest.kt` | 9 处 `p.method().state.xxx` 多取一层 `.state` | `sed 's/)\.state\./)./g'` |

> **下次派活必须加一条约束**：「交付前自己编译一遍，交编译不过的文件视为未交付。」
> 它们有本机文件读写权限，完全有能力自检。

**人工补的真 bug（卡里没写、审查发现）**
- `ReaderActivity.showTranslatedPreview`：`rendered == null` 时提示「点一下看译文」，一点画面全黑。已加空值保护 + 提示改为「这一页没能渲染，仅显示原文」，并在 `setOnDismissListener` 里回收渲染位图（原来每页漏一张整页图）。

**已知未修（下一批）**
- `GlossaryStore.save` 内部吞异常 → `GlossaryActivity` 保存失败也会提示「已保存」。修法：保存后回读校验条数
- `GlossaryActivity` 的 `saved` 标志在保存后继续编辑时不会重置，返回不弹确认框
- 端到端验证（OCR 认字率、彩云 token 有效性、竖排渲染、术语掩码是否真生效）

### 真机端到端：2026-10-19 02:10 完成 ✅

| 项 | 结果 |
|---|---|
| 设备 | mumu `127.0.0.1:5555`，**无 GMS** |
| ML Kit bundled 日文 OCR | ✅ 可用（logcat 有 `Selected local version of ...japanese`） |
| 横排页 | ✅ 4/4 气泡原文与译文全对 |
| 竖排页 | ✅ 渲染方向正确；**P0 阅读顺序已修** |
| 预览/切原文/对照面板 | ✅ 全部正常 |
| 源书 | ✅ 零改动 |
| 术语掩码 | ❌ **未验证**（术语表为空） |

**竖排 P0 的修复踩了两次坑**（详见 `docs/design/真机端到端验证-20261019.md` §三）：
第一版只加重排逻辑但 `isVertical()` 判 false（ML Kit 把整列识别成一个 line，
`boxes.size < 2` 让投票总数 0），**重排代码从未执行**；第二版补「lines 排列方向」仍失效
（单列气泡只有 1 个 line）；第三版补「整块宽高比」判据才判对。

> **给后续派活的追加约束**：判据类改动必须验证「它到底有没有被执行」，
> 不能只看结果有没有变 —— 结果不变可能是判据没命中，而不是算法错了。

**完整交接见** `docs/交接-20261019-中配收尾实测.md`（本文的 §七 只是执行流水）。
