# 喵阅

**简体中文** | [English](README.en.md)

[![CI](https://github.com/121922262006/miaoyue/actions/workflows/gate.yml/badge.svg?branch=public)](https://github.com/121922262006/miaoyue/actions/workflows/gate.yml)
[![Release](https://img.shields.io/github/v/release/121922262006/miaoyue)](https://github.com/121922262006/miaoyue/releases)
[![License](https://img.shields.io/badge/license-Apache--2.0-blue)](LICENSE)
![MinSdk](https://img.shields.io/badge/minSdk-24-green)
[![快速上手](https://img.shields.io/badge/5分钟-快速上手-orange)](docs/使用指南.md)

**MiaoYue** — a local-first Android manga reader. Import your own ZIP/CBZ/RAR/PDF/folder collections and read them your way: Japanese OCR translation, an organized shelf, offline enhancement, and bring-your-own sources. No built-in sources, no accounts, no telemetry.

本地优先的 Android 漫画阅读器。内容到手之后，把它变成读得舒服的样子——生肉变熟肉、散图变有序的库、黑白变彩色（最后这条目前只在 PC 上成立）。

**它不做什么**：不内置、不分发任何书源或扩展——在线书源与 Mihon 扩展都由你自己导入。喵阅管的是「内容已经有了，然后呢」。也不读取其他 App 的私有缓存/下载目录——导入只接受你自己选的文件或文件夹。

| 书架 | 阅读 | 阅读工具栏 | 设置 |
|---|---|---|---|
| ![书架](docs/screenshots/shelf.jpg) | ![阅读](docs/screenshots/reader.jpg) | ![阅读工具栏](docs/screenshots/reader_toolbar.jpg) | ![设置](docs/screenshots/settings.jpg) |

---

## 下载安装

**绝大多数手机直接点这个**（Android 7.0+，arm64，约 27 MB）：

[![下载 arm64 APK](https://img.shields.io/badge/下载-Android%20arm64%20APK-2ea44f?style=for-the-badge)](https://github.com/121922262006/miaoyue/releases/latest/download/app-arm64-v8a-release.apk)

PC 上的安卓模拟器（MuMu 等）用 [x86_64 APK](https://github.com/121922262006/miaoyue/releases/latest/download/app-x86_64-release.apk)（约 28 MB）。两个链接永远指向**最新版**。

- 想自己挑版本 / 看历史：[Releases](https://github.com/121922262006/miaoyue/releases)（逐版本变更见 [CHANGELOG.md](CHANGELOG.md)）
- 系统要求 **Android 7.0+**（minSdk 24），无需 Google 服务
- 不上色、不本地翻译的话，装完即用，**不需要下载任何额外模型**——翻译模型和上色模型都是 App 内按需获取的（见下方「模型」）

装完怎么用：[`docs/使用指南.md`](docs/使用指南.md)（5 分钟最短路径）。

遇到问题 / 提建议：[Issues](https://github.com/121922262006/miaoyue/issues)；随便聊聊、晒书架：[Discussions](https://github.com/121922262006/miaoyue/discussions)。

> ⚠️ **国内下载慢怎么办**：GitHub Releases 在国内经常只有几十 KB/s。按顺序试：
> 1. 换个网络（手机流量常常比 WiFi 快很多）
> 2. 用镜像直链（`github.com` 换成 `ghfast.top`，同样永远指向最新版）：
>    - 手机 arm64：<https://ghfast.top/https://github.com/121922262006/miaoyue/releases/latest/download/app-arm64-v8a-release.apk>
>    - 模拟器 x86_64：<https://ghfast.top/https://github.com/121922262006/miaoyue/releases/latest/download/app-x86_64-release.apk>
> 3. 上面都不行就用支持 GitHub 加速的下载工具
> APK 只有 27 MB——如果速度低于 50 KB/s，说明是网络问题不是包的问题，换个方式就行。

---

## 功能

### 阅读

- **容器**：ZIP / CBZ / RAR / CBR / PDF / 普通文件夹
- **图片**：jpg / jpeg / png / webp（含动画）/ bmp / gif / avif / heic / jfif
- **三种阅读方式**：左右翻页、连续滚动、纵向条漫
- **适配**：适应宽度 / 完整页面 / 裁剪白边
- **其它**：双指缩放、页内书签、音量键翻页、亮度与状态栏独立控制
- **离线预增强**：充电时后台跑超分 / 锐化，阅读时直接读增强版，不再实时算

### 书架

- 网格 / 瀑布流、合集分组、置顶、6 种排序
- **私密库**：PIN 解锁（PBKDF2-HMAC-SHA1，120,000 轮）。未解锁时不进书架、不进搜索、不进统计；进程切后台自动重新上锁
- 缓存管理、查重、阅读统计

### 翻译（主攻方向）

- **OCR**：ML Kit 日文识别（端侧）
- **四级兜底**：本地 llama.cpp（CPU 初稿级）→ 云端 OpenAI 兼容接口 → 彩云小译 → Google
- **本地模型档位**：默认推荐 Qwen2.5 1.5B（约 1.1 GB，4 GB 内存）；强机档 Qwen3 4B（约 2.33 GB，8 GB+）；旗舰档 Sakura 7B / Qwen3 8B（约 4–5 GB，16 GB 建议，实验未真机验证）；3B / 1.7B 不推荐。详见下方「模型」与[翻译质量评测报告](docs/翻译质量评测报告.md)
- **本地译文是初稿级**：质量闸门会拦下假名残留、照抄、英文漂移、空输出等硬伤；约 **1–2% 的语句**本地重问后仍不合格，需要在线通道兜底（自建云端 LLM → 彩云 → Google），**没有在线通道时这些行保留原文显示**，不会硬塞坏译文
- 术语表、跨页上下文、竖排排版（`CjkWrap`）
- 每页译文写进 `manifest.json`（逐气泡 `{l,t,r,b,ja,zh}` + `schemaVersion` + 原子写），可导出到 PC 精修后回传（批处理脚本见 [`tools/manifest_refine.py`](tools/manifest_refine.py) / [`docs/译文精修工具.md`](docs/译文精修工具.md)）
- 想要接近汉化组的译文质量：在局域网 PC 自建 Sakura 端点，见[云端翻译自建指南](docs/云端翻译自建指南.md)

### 上色

- **端侧 ONNX**：实验状态，**默认关闭**，详见「已知限制」
- **PC 服务端**：局域网内 PC 跑扩散模型（ColorizeDiffusion，8 GB 显存起，**必须以书内一张彩页为参考**），质量最好（服务端脚本和搭建步骤见 [`docs/云端上色自建指南.md`](docs/云端上色自建指南.md)；模型横向评测见[上色模型对比评测报告](docs/上色模型对比评测报告.md)）
- **出书自检（BookQc）**：纸白 / 暗部 / 页边三项任一项超标 → 该页不落盘，阅读时退回原图

### 其它

- 在线书源：自备规则（CSS / JSONPath / JS），不预置任何源；支持 legado 系平铺或嵌套 JSON，格式见 [`docs/书源格式.md`](docs/书源格式.md)
- **Mihon 扩展（实验）**：导入 Mihon/Tachiyomi 扩展 APK，搜索/章节/取图走扩展自己的实现；详见 [`docs/Mihon扩展.md`](docs/Mihon扩展.md)
- RSS 订阅
- WebDAV 跨设备进度同步
- 整库备份 / 恢复（JSON）

---

## 翻译与上色：自己怎么选

**只有手机、想离线用** → 在 App 里下载本地模型，按内存档位选：

| 档位 | 模型 | 下载体积 | 建议 | 质量（600 句评测 chrF） |
|---|---|---|---|---|
| 手机推荐（默认） | Qwen2.5 1.5B (Q4) | 1.1 GB | 4 GB 内存即可，最快 | 14.80，约 1.2% 语句需在线兜底 |
| 强机档（实验） | Qwen3 4B (Q4) | 2.33 GB | 8 GB 以上内存，质量/体积最平衡 | 16.72，交付 100%（v0.13.452 10 行大模型批） |
| 旗舰档（16 GB 档，实验未真机验证） | Sakura 7B (iQ4_XS) | 3.96 GB | 16 GB 内存建议，ACGN 专调，本评测最高分 | 17.97，约 0.2% 需兜底 |
| 旗舰档（16 GB 档，实验未真机验证） | Qwen3 8B (Q4) | 4.68 GB | 16 GB 内存建议，正式/长句备选 | 16.89*，交付 100% |
| 不推荐 | Qwen2.5 3B / Qwen3 1.7B | 2.0 / 1.0 GB | 3B 易照抄且不再默认推荐；1.7B 质量弱于 1.5B、易残留假名/繁体 | 15.11 / 14.02 |

> *Qwen3 8B 的 chrF 来自评测机 Ollama `qwen3:8b` 打包，上架权重为 Qwen 官方 Q4_K_M，哈希已核对但全量复测未完成。所有速度/质量为 PC Ollama 等价口径，手机真机 llama.cpp 表现未验证。

**有电脑、想更高质量或手机内存不够** → 在 PC 上自建服务，手机走局域网调用（手机不用下模型，隐私不出局域网）：

- **翻译**：PC 跑 Sakura / Ollama / 通用 OpenAI 兼容端点（推荐 RTX 8 GB 显卡或纯 CPU 慢跑），App 设置 → 云端 LLM 翻译填地址即可。步骤、模型选择、局域网与排障见 **[云端翻译自建指南](docs/云端翻译自建指南.md)**。
- **上色**：PC 跑 ColorizeDiffusion 服务端（**NVIDIA 8 GB 显存起**，需要 Python 环境，模型首载 90–100 秒）；**必须使用书内的一张真彩页作为参考**，没有参考页不会上色。步骤、质量档与接口见 **[云端上色自建指南](docs/云端上色自建指南.md)**。

**通道优先级**（App 代码实际顺序）：本地模型（启用且已下载时）→ 云端 LLM（自建或第三方 API）→ 彩云小译 → Google gtx；本地未通过闸门的剩余行才交给云端，云端配置类硬错误（401/403/404）会停止后续降级并提示。全部失败或未配置时显示原文，不崩溃。

云端配置页内置**主流 OpenAI 兼容服务商预设（不含任何 Key）**：DeepSeek、通义千问 DashScope、智谱 GLM、月之暗面 Kimi、火山方舟豆包、硅基流动、OpenAI、自建 Sakura（Ollama）——点选自动填 URL 与模型名，只需粘自己的 Key（地址填基址或完整 `/chat/completions` 均可）。设置里可切换**「翻译优先：云端大模型」**（默认关闭 = 本地优先；开启后顺序为 云端 LLM → 本地 LLM → 彩云 → Google，401/403/404 只跳过云端且仍可回落本地）；云端同样走质量闸门与坏行单句重问，通用大模型整页输出 `max_tokens` 上限 4096（Sakura 保持 2048）。

> **云端实测参考**：同一 600 句冻结评测集（10 行整页批 + 质量闸门 + `max_tokens` 4096，温度 0.2 / top_p 0.95），DeepSeek `deepseek-chat` 端到端 chrF **19.66**（过滤后 19.77）、交付 **100%**、0 行需降级、约 100 ms/行（PC 网络环境；服务端实际返回模型名 `deepseek-flash`）。云端数字受服务商版本/网络影响，仅作参考，不构成质量承诺。

---

## 构建

### 1. 环境

| 项 | 版本 | 备注 |
|---|---|---|
| JDK | 17 | 项目用 `temurin-17` 验证过 |
| Android SDK | compileSdk 34 / targetSdk 34 / minSdk 24 | |
| NDK | 26.3.11579264 | llama.cpp 的 JNI 需要 |
| CMake | 3.22.1 | 同上 |

### 2. 先拉 llama.cpp（**跳过这步构建必失败**）

`app/src/main/cpp/llama.cpp/` 是 vendored 源码，约 100 MB，**不进版本库**：

```bash
./scripts/fetch_llama.sh
```

脚本优先走 `gitclone.com` 镜像，失败再试 `ghfast.top`。版本策略是**钉在克隆时的 master 快照**，不追上游——JNI 贴的是 C API，上游改头文件会直接编译失败。

### 3. 拉上色模型（可选，不影响编译）

`app/src/main/assets/models/*.onnx` 同样**不进版本库**（61.6 MB）：

```bash
./scripts/fetch_colorize_model.sh
```

不跑也能编译、能正常阅读，只是「AI 上色」不可用——设置页会显示「模型不可用」，
`ColorizeBackend.available()` 返回 false。脚本带 sha256 校验，先走 `ghfast.top` 镜像再试直连。

> ⚠️ **只对 debug / probe 变体有效**：`release` 构建排除了 `libonnxruntime.so`（减重 33 MB），
> 所以哪怕拉了模型，`assembleRelease` 出来的包也跑不了端侧上色。要在手机上试上色，请用
> `./gradlew assembleDebug` 或 `assembleProbe`。

### 4. 构建

```bash
export JAVA_HOME=/path/to/jdk17
export ANDROID_HOME=/path/to/android-sdk

./gradlew assembleDebug
```

**国内网络注意**：`gradle-wrapper.properties` 里的发行包地址已换成腾讯云镜像
（`mirrors.cloud.tencent.com`）。官方源在国内经常连不上，海外环境可以改回
`https://services.gradle.org/distributions/gradle-8.7-bin.zip`。

**首次构建较慢**：要编 llama.cpp 的 native 库（只编 `libllama` core，examples/tools/server 全关）。

### 5. 提交前跑门禁

```bash
pwsh -File scripts/gate.ps1          # 编译 + 全量单测（2380+ 项）
pwsh -File scripts/gate.ps1 -Full    # 额外构建 APK，发布前用
```

`.githooks/pre-commit` 和 `pre-push` 会自动调用它。紧急绕过：`git commit --no-verify` 或 `SKIP_GATE=1`。

---

## 模型

| 模型 | 体积 | 来源 |
|---|---|---|
| 上色（ONNX） | 61.6 MB | **不入库**，`./scripts/fetch_colorize_model.sh` 下载。**官方 Release 包不含它**（连 ORT 运行库也一并排除了，见下） |
| 翻译（llama.cpp GGUF） | 1.1–4.68 GB（按档位） | App 内按需下载，不入库。Qwen2.5 1.5B（默认推荐，1.1 GB）/ Qwen3 4B（2.33 GB，8 GB+）/ Sakura 7B（3.96 GB）/ Qwen3 8B（4.68 GB），后两者为 16 GB 旗舰档、实验未真机验证；3B / 1.7B 不推荐。直链走 hf-mirror.com 或 ModelScope 官方源，带 sha256 校验 |
| OCR | 由 ML Kit 提供 | 随依赖分发（已含在 APK 里） |

不上色、不本地翻译的话，只装 APK 即可，不需要额外下载。模型清单与完整评测数据见[翻译质量评测报告](docs/翻译质量评测报告.md)。

> **关于官方 Release 包的端侧上色**：为了让 APK 从 60 MB 降到 27 MB，发布构建
> 排除了 ONNX Runtime 的 native 库（`libonnxruntime.so`）。端侧上色本就是实验性、
> 默认关闭、且实测质量不行（见「已知限制」），所以这不影响任何正常使用。
> 真要试端侧上色，自己 clone 源码跑 `fetch_colorize_model.sh` 后出 **debug 包**；
> 生产可用的上色方式是 PC 服务端（`ServerColorizeBackend`，纯 HTTP，不依赖 ORT）。

---

## 权限

| 权限 | 用途 |
|---|---|
| `INTERNET` / `ACCESS_NETWORK_STATE` | RSS、在线书源、云端翻译、WebDAV |
| `POST_NOTIFICATIONS` | 追更新章通知 |
| `FOREGROUND_SERVICE` + `DATA_SYNC` | 整章翻译保活 |
| `READ_EXTERNAL_STORAGE`（≤ API 32） | 读本地漫画 |
| **`MANAGE_EXTERNAL_STORAGE`** | 见下 |

### 关于「所有文件访问」

这个权限用于两件事：

1. 按路径扫描迅雷 / 夸克 / 浏览器等下载目录与外插 SD 卡（Android 11+ 直接按路径读需要它）
2. 让「分享 / 打开」过来的 `file://` 文件也能收进来

**为什么不能降级成 SAF**：SAF 只能让用户逐个手动授权目录，没法做「一键扫描下载目录 / 外插卡」。
降级 SAF 等于砍掉这条扫描路径，不是换个写法。

**代价要认**：这个权限在 Google Play 需要单独申请豁免且大概率被拒。
所以**本项目不上架 Google Play**，只通过 GitHub Release 分发。介意的话，可以在系统设置里
不给这个权限——除了上面两条路径，其它功能不受影响。

---

## 隐私

- **默认全本地**：书库、进度、译文、上色结果都在应用私有目录，不经过任何服务器
- **凭据加密**：WebDAV 地址 / 用户名 / 密码、彩云 Token 全部用 Android Keystore
  里不可导出的 AES 密钥加密（`SecretStore`）。密钥设备绑定，**换机后解不开，需重填** ——
  这是刻意的：凭据不该跟着备份跑
- **系统备份**：`allowBackup=true`，但 `backup_rules.xml` / `data_extraction_rules.xml`
  排除了离线增强结果、漫画缓存、模型、译文、RSS 缓存，以及外部存储
- **没有统计、没有埋点、没有账号**
- **更新检查**：启动时最多每天一次静默查 GitHub Release 的最新版本号（只发一个 GET，不带设备标识）；
  设置 → 关于 →「启动时检查更新」可关。除此之外不联网上报任何东西

---

## 已知限制

**手机端 AI 上色不可用。** 实测问题是结构性的：单一基准色相统一涂抹 → 「发色对了，肤色陪葬」。
真正能看的方案（ColorizeDiffusion，6.8 GB）在 16 GB 内存的 PC 上都勉强，手机无解。
代码保留但默认关闭，标注为实验；要用就接 PC 服务端。

**翻译是半自动，不是全自动。** 到不了人工收尾的水平——竖排排版的断行与标点至今仍是行业难题。
目标形态是：手机出初稿 → 导出 manifest → PC 精修 → 回传重渲染。

**PDF 支持有限。** 逐页渲染，不做文本层提取。

**私密库不是保险柜。** 它防的是「借手机时书架直接露出来」，不加密漫画文件，不防 root / ADB / 文件管理器，
也不防知道 PIN 的人。

---

## 项目结构

```
app/src/main/java/com/dsh/comic/
  ├── PageLoader.kt         页面解码 + 自适应 LruCache
  ├── ReaderActivity.kt     阅读器
  ├── Pages.kt              书架 / 缓存 / 设置 / 发现页的视图构建
  ├── translate/            译文存储与渲染
  ├── color/                上色后端与出书自检（BookQc）
  ├── llm/                  llama.cpp JNI 与翻译器
  ├── source/               在线书源规则引擎
  └── mihon/                Mihon 扩展加载器与宿主服务

app/src/main/java/eu/kanade/tachiyomi/   Mihon/Tachiyomi 扩展宿主 API（extensions-lib 1.6 面）

app/src/main/cpp/           llama_jni（vendored llama.cpp 不入库）
scripts/                    门禁、模型拉取
docs/                       使用指南、自建指南与评测报告（翻译质量 / 上色模型）
tools/                      PC 侧联调脚本（假漫画站 / 最小 WebDAV / OCR 服务 / 上色服务端）
```

- 区域划分：[`docs/区域划分.md`](docs/区域划分.md) —— 全部源码的 MECE 归属地图；`python scripts/check_areas.py` 校验 0 漏归、0 重归。
- 评测报告：[翻译质量评测报告](docs/翻译质量评测报告.md)（模型档位、chrF 对照、质量闸门与迭代记录）、[上色模型对比评测报告](docs/上色模型对比评测报告.md)（Cobra / ColorFlow / CD-XL）
- 自建指南：[云端翻译自建指南](docs/云端翻译自建指南.md)、[云端上色自建指南](docs/云端上色自建指南.md)

---

## 致谢

- [llama.cpp](https://github.com/ggml-org/llama.cpp) — 本地推理
- [ONNX Runtime](https://onnxruntime.ai/) — 端侧上色
- [Anime4K](https://github.com/bloc97/Anime4K) — 超分着色器
- [ML Kit](https://developers.google.com/ml-kit) — 日文 OCR
- [junrar](https://github.com/junrar/junrar) / [jsoup](https://jsoup.org/) / [Rhino](https://github.com/mozilla/rhino)

---

## License

**Apache-2.0**，全文见 [`LICENSE`](LICENSE)，第三方组件与模型清单见 [`NOTICE`](NOTICE)。

意思是：你可以自由使用、修改、分发，包括闭源商用，只要保留版权声明与 `NOTICE`，
并对修改过的文件作出说明。不提供任何担保。

「喵阅」这个名字不在授权范围内（Apache-2.0 第 6 条明确不授予商标权）。
基于本项目的衍生作品请另起名字，避免用户混淆。

