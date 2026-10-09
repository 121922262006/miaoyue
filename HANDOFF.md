# 喵阅（com.dsh.comic）— 项目交接文档

> 最后更新：2026-10-10　当前版本：0.11.11（versionCode 22）
> 位置：`C:\Users\17003\.zcode\workspace\default\comic_reader`
>
> 📄 相关文档：
> - [`docs/功能对比与改进建议-20261009.md`](docs/功能对比与改进建议-20261009.md) ——
>   **喵阅 vs 皮皮猫 vs 主流漫画软件**的功能对比与 P0/P1/P2 改进路线图（含落点文件）
> - `docs/research/` —— 三份原始调研：Mihon 系生态 / 中文漫画 App 与用户评价 / 可借鉴开源项目（含许可红线）
> - [`docs/皮皮猫功能对照与实现方案.md`](docs/皮皮猫功能对照与实现方案.md) —— 皮皮猫 0.9.0 逐屏实测与逐项实现记录

---

## 一、这是什么

**喵阅**是一个**本地漫画阅读器**，起因是作者用皮皮猫（皮皮喵）看漫画，广告太多，
想有个干净、无广告、离线可读的阅读器。

### 定位与边界（重要，别越线）

| | |
|---|---|
| ✅ 做 | 读**本机已有**的漫画文件；整理、缓存、离线化；订阅公开 RSS 看文章 |
| ✅ 做（2026-10-09 起，用户明确决定） | **规则引擎 + 用户自备书源**：移植 comic-forge 引擎，搜书/按章抓图，抓下来的章节落成本地缓存后再用现有阅读器读 |
| ❌ 不做 | **预置 / 内置 / 分发任何社区源规则快照**（comic-forge 里那 493 条）；不做聚合站，不托管内容 |

**边界在 2026-10-09 被用户明确移动过一次**（原表格写的是「❌ 不做：从在线漫画网站抓章节图、
写书源/来源抓取规则、复刻 Legado 那类聚合器」，理由是那条路的开发者已被判刑——侵犯著作权罪 2 年）。
当时的对话里，助手把这条红线与「跨语言只能整包重写、不能直接迁」两条并列摆出来后，
用户选择「**确认越线，开始移植**」。所以现在：

- 引擎（解析/求值/请求编排）**可以做**，它是中立的软件能力；
- **源规则一律由用户自己导入**（`SourceStore` 只存用户粘进来的 JSON，
  仓库里没有任何源快照，App 也不联网拉源清单）——这条是新的红线，别松；
- 「从皮皮猫导入」依然**只读本机文件**，不联网、不解析站点。

---

## 二、现在能做什么

### 书架（本地漫画库）
- 扫描用户选的文件夹（SAF），支持 `.cbz / .zip / .pdf / 图片文件夹`
- **离线副本**：长按 → 缓存到本地，复制进应用私有目录，原目录失效也能读
- **大横幅继续阅读**（仿皮皮猫）：整幅封面 + 渐变压暗 + 书名/页码/进度胶囊/阅读日期，点一下续读
- 排序（名称↑↓ / 最近阅读 / 文件大小）、每行 2/3 本、瀑布流、标签筛选、封面磁盘缓存

### 阅读器
- ViewPager2 横向翻页 + RecyclerView 纵向滚动（条漫）
- 4 种适配（整页/适宽/适高/原始）、双指缩放拖动
- 沉浸全屏、点击三分区翻页、到边界给提示、进度自动记忆

### 发现（订阅源管理）
- 内置 18 个公开 RSS/Atom 源 + 自由添加 + OPML 批量导入
- 搜索、分类、**锁定**（防误删）、启用/禁用、批量增删
- 文章列表带筛选（未读/已读/今天/近 7 天）与搜索；阅读页注入阅读模式 CSS

### 缓存
- 订阅源 XML / 文章正文 / 漫画离线 / 封面磁盘，分项统计与清理，自动清理策略

### 网络来源（自己的服务器）
- **WebDAV**（PROPFIND 列目录）与 **HTTP 目录**（autoindex HTML）
- 浏览 → 下载到本地 → 直接阅读；带进度、失败回落、会说人话的报错

### 在线漫画（书源，2026-10-09 新增）
- 入口：**设置 → 更多 → 在线漫画（书源）**（`OnlineActivity`）
- **书源由用户自己导入**：粘贴 JSON（单个源 / 数组 / `{"sources":[…]}`）或从网址导入；
  支持**开关 / 删除 / 单个源搜索**，并记录每个源的健康状态（连续失败 ≥3 标「可能失效」）
- 搜索是**跨源聚合**（顺序跑，边跑边显示进度），结果带来源标注、封面缩略图
- 详细页给章节列表；**点一章 = 抓图并落进 `filesDir/comics/<id>/`**，
  登记进 `ComicCache` 后即成为一本本地书：**书架能列、断网可读、标记「已缓存」**
- 引擎能力：CSS / legado 简写（`class.x` `tag.a.0`）/ XPath 子集 / JSONPath 子集、
  `||` 备选、`&&` 合并、`##正则##替换`、`{{key}}/{{page}}` 与算术偏移、
  UrlNext 翻页、ppcat `@` 请求语法（POST form / PostJson / `@Header:`）、`{{js}}` 静态子集

### 导入
- **从皮皮猫导入**：读 `/sdcard/皮皮喵/DownData/`，多章节合并成一本；**增量**、**可选清理源**
- **扫描手机上的漫画**：迅雷/夸克/UC 下载目录 + 外插 SD 卡
- **导入漫画文件**：SAF 选任意文件夹整批导入
- **文件关联 + 分享接收**：任何 App 里「用其他应用打开」/「分享到」喵阅

### 设置
- 阅读偏好 / 外观（暗黑模式三态、瀑布流、顶栏封面）/ 性能（分辨率、自动清理）/ 数据 / 更多 / 关于

---

## 三、工具链与构建

```powershell
# 构建（CWD 必须是项目根目录）
cd C:\Users\17003\.zcode\workspace\default\comic_reader
& C:\Users\17003\.zcode\workspace\default\legado_fork\build.cmd assembleDebug
& C:\Users\17003\.zcode\workspace\default\legado_fork\build.cmd assembleRelease

# 产物
app\build\outputs\apk\debug\app-debug.apk      (~11 MB)
app\build\outputs\apk\release\app-release.apk  (~5.4 MB，用 debug 签名，可直接 adb install)
```

| 组件 | 路径 |
|---|---|
| JDK | `C:\Java\temurin-17`（17.0.20.1） |
| Android SDK | `C:\Users\17003\AppData\Local\Android\Sdk`（platforms;android-34, build-tools;34.0.0） |
| Gradle | `C:\Java\gradle-8.7`（**不能用 wrapper**，services.gradle.org 不通） |
| adb | `C:\Users\17003\platform-tools\adb.exe` |
| 依赖源 | `settings.gradle` 里配了阿里云镜像 + google() + mavenCentral() |

`build.cmd` 包着 `build.ps1`（避免执行策略拦截），**注释必须是 ASCII**（cmd.exe 按 GBK 读 UTF-8 会乱码）。

**技术栈**：Kotlin / AGP 8.5.2 / minSdk 21 / targetSdk 34 / namespace `com.dsh.comic`
依赖：core-ktx, appcompat, material, recyclerview, viewpager2, documentfile,
constraintlayout, activity-ktx, lifecycle-runtime-ktx, coroutines-android, **okhttp 4.12.0**

---

## 四、代码地图

```
app/src/main/java/com/dsh/comic/
├── Comic.kt            数据模型 + LibraryScanner（SAF 目录扫描）
├── ComicSession.kt     打开一本漫画（ZIP/FOLDER/PDF），出页流
├── ZipArchive.kt       自研 ZIP 中央目录随机读取（含 openFile/open 两种入口）
├── ZoomImageView.kt    缩放拖动 + 单击回调
├── PageLoader.kt       页解码（inSampleSize 子采样）+ CoverLoader（封面内存/磁盘缓存）
├── PageAdapter.kt      ViewPager2 / RecyclerView 共用的页适配器
├── NaturalOrder.kt     自然排序（页码 2 < 10）
│
├── LibraryActivity.kt  书架主页面（tab 切换、多选批量、导入、网络来源入口）★最大
├── LibraryAdapter.kt   书架网格
├── Pages.kt            发现 / 缓存 / 设置 三个页面的 UI 构建（代码生成视图）
├── UiKit.kt            皮皮猫风格列表构件（行/开关/值/箭头/状态卡）+ 空错状态
├── Feedback.kt         统一反馈：底部提示条（语义色）+ 全屏加载遮罩 + 按压/切换动画
├── ReaderActivity.kt   阅读器
├── Prefs.kt            所有持久化（SharedPreferences）
├── H.kt                日志开关（tag = MiaoYue，`adb logcat -s MiaoYue:*`）
│
├── ComicCache.kt       漫画离线副本：索引、复制、增量登记、远程/本地/目录三种导入
├── DeviceScanner.kt    ★按文件路径扫描手机（迅雷/夸克/SD 卡）+ safeList（见坑 1）
├── PpcatImporter.kt    ★从皮皮猫 DownData 导入（增量 + 清理源）
├── OpenFileActivity.kt 文件关联 / 分享接收
│
├── RemoteSource.kt     网络来源模型
├── RemoteClient.kt     WebDAV/HTTP 目录客户端（OkHttp）
├── RemoteActivity.kt   服务器管理 + 目录浏览 + 下载
│
├── source/             ★规则引擎（移植自 comic-forge engine/，纯 Kotlin + Jsoup）
│   ├── Rule.kt / RuleSet.kt / ComicSource.kt / Content.kt   规则与内容模型
│   ├── RuleAnalyzer.kt  规则串解析（CSS/简写/XPath/JSONPath/`##`/`{{js}}`/`@put:`/@js:）
│   ├── RuleEvaluator.kt 求值（HTML 用 Jsoup，JSON 走内置 Json）
│   ├── JsLite.kt / JsRuntime.kt / Arithmetic.kt / UrlTemplate.kt
│   │                    `{{js}}` 静态子集 + **真 JS 引擎注入点** + 算术 + URL 模板
│   ├── SourceRequest.kt / Fetcher.kt                        ppcat `@` 请求语法 + OkHttp 抓取
│   ├── SourceRuntime.kt ★搜索/发现/详情/章节/取图 编排（引擎的对外主入口）
│   ├── RepoClient.kt   ★源仓库订阅（RepoRef/StoreMeta/明文解析/加密 store 明文分片提取）
│   └── Urls.kt          RFC 3986 相对地址解析（**别用 java.net.URI.resolve**，见坑 14）
├── SourceStore.kt      ★书源仓库（filesDir/sources.json；**只存用户导入的源**）
├── SourceSubs.kt       ★源订阅表（仓库 → 已应用版本；检查更新只拉 meta）
├── SourceEngine.kt     ★引擎 ↔ 本地仓储的桥：抓一章 → ComicCache 目录副本
├── OnlineActivity.kt   ★在线漫画 UI：书源管理 / 并发搜索 / 体检 / 订阅 / 详情章节 / 批量下载
├── RhinoJs.kt          ★规则 JS 引擎（Rhino + 沙箱 + 指令看门狗 + java.ajax 桥）
├── App.kt              进程初始化（装 JS 引擎）
│
├── RssSources.kt       内置 RSS 源
├── RssParser.kt        RSS 2.0 / Atom 解析
├── FeedRepository.kt   抓取 + gzip + 磁盘缓存 + 离线兜底
├── FeedActivity.kt     文章列表（筛选/搜索/已读）
├── ArticleCache.kt     正文离线缓存
├── ArticleActivity.kt  文章阅读页（WebView + 阅读模式 CSS）
├── OpmlParser.kt       OPML 解析/生成
```

资源：12 个 layout、31 个 drawable、10 个 anim、4 组 values、15 个 mipmap PNG。
配色令牌在 `values/colors.xml` + `values-night/colors.xml`（**22 个名字两套必须齐**）。

---

## 五、踩过的坑（按重要性排序）

### 1. ⚠️ `File.listFiles()` 遇到非法 UTF-8 文件名会 **SIGABRT 整进程崩溃**

**现象**：真机上点「扫描手机上的漫画」，App 直接消失，logcat 里没有 `FATAL EXCEPTION`。

**根因**：用户手机里有个文件名是截断的非法 UTF-8（`出包王女三维?`）。
Android 的 `UnixFileSystem.list0` 在 native 层用 `NewStringUTF` 解文件名，
非法字节直接触发 JNI 中止：

```
Fatal signal 6 (SIGABRT)
Abort message: 'JNI DETECTED ERROR IN APPLICATION: input is not valid Modified UTF-8:
    illegal continuation byte 0 ... in call to NewStringUTF
    from java.lang.String[] java.io.UnixFileSystem.list0(java.io.File)'
```

**这是硬中止，`try/catch` 拦不住。**

**解法**：用 `DeviceScanner.safeList(dir)` 代替 `File.listFiles()`。
它走 `java.nio.file.Files.newDirectoryStream`（Java 层 CharsetDecoder 解码，
非法字节最多替换或抛可捕获异常）。API < 26 退回原方式。

**教训**：**扫外部目录一律用 `safeList`**。以后新增任何遍历用户目录的代码都要注意。

---

### 2. Android 的 `HttpURLConnection` **不支持自定义 HTTP 方法**

写 WebDAV 时 `setRequestMethod("PROPFIND")` 抛：

```
Expected one of [OPTIONS, GET, HEAD, POST, PUT, DELETE, TRACE, PATCH] but was PROPFIND
```

**解法**：引入 OkHttp（`Request.Builder.method("PROPFIND", body)` 支持任意方法）。
顺带把超时、重定向、连接复用都接管了。

---

### 3. 「所有文件访问」也读不到其他 App 的 `/sdcard/Android/data/<pkg>`

实测（华为 JLN-AL00 / Android 12）：

```
allFilesAccess=true
diag /sdcard/Android/data/com.gentle.ppcat  canRead=false   ← 读不到
diag /sdcard/皮皮喵/DownData                 canRead=true    ← 能读
diag /sdcard/Download                       canRead=true
```

华为在 Android 11+ 之上又加了一层。**别指望这条路**。
（皮皮猫真正的下载内容在 `/data/data/com.gentle.ppcat/`，只有 root 能读。）

---

### 4. `android:noHistory="true"` 会杀掉协程

`OpenFileActivity` 一开始设了 `noHistory` + 透明主题，结果活动一失去焦点就被系统销毁，
`lifecycleScope` 里的导入协程被一并取消，**文件永远搬不进来**。
去掉 `noHistory` 即可。

---

### 5. `apply { }` 里的 `this` 不是 Activity

```kotlin
GradientDrawable().apply {
    setColor(ContextCompat.getColor(this, R.color.accent))   // ❌ this 是 drawable
}
```
要先 `val ctx = this` 再进 `apply`。同样地，`Intent(...).apply { ... this ... }` 与
`lifecycleScope.launch { ... this ... }` 都要用 `this@Activity`。

---

### 6. Kotlin **局部函数必须先声明后使用**

在 `Pages.buildDiscover` 里先写 chip 的点击回调、后声明 `styleChips()` —— 编译不过。
顺序要改成：**先建容器 → 声明函数 → 再创建视图**。

---

### 7. Material3 的 surface container 角色不覆盖，对话框会发紫

只改 `colorSurface` 不够，`colorSurfaceContainerHigh` 等 9 个层级要一起映射到暖色，
否则 M3 自动调出的紫色调会跟暖色主题打架。
另外 `colorScrim` **不是** M3 属性，写进主题会 `failed linking references`。

---

### 8. 翻页方向默认 RTL，第 1 页点右侧"没反应"

`Prefs.rtl` 原本默认 `true`，中文条漫/国漫都是左→右，用户会以为坏了。
已改默认 `false`；并且到首/尾页时给「已经是第一页了」提示，不再静默。

---

### 9. 重装 APK 会**重置运行时权限**

`adb install -r` 之后 `MANAGE_EXTERNAL_STORAGE` / `READ_EXTERNAL_STORAGE` 的授权会掉，
需要重新 `appops set` 或让用户再授一次。排查时别忘了这一条。

---

### 10. `run-as <pkg> ls /sdcard/...` **不是**有效的权限测试

`run-as` 只换 UID，不带 App 的挂载命名空间与附加组，
连公开目录都会报 `Permission denied`。要验证 App 的真实访问能力，
**必须在 App 里打日志**（`H.log`）。

---

### 11. 模拟器/真机行为差异

| 坑 | 说明 |
|---|---|
| 模拟器 `/sdcard` 建不了中文名文件 | `adb push` 报成功但文件不出现；测试素材用 ASCII 名（`tools/push_to_device.py`） |
| 华为「快速休眠」 | 后台的 App 会被直接杀掉（`AppFastHibernation`），不是崩溃 |
| 华为 `am start` 不支持 `-g` | 只有长参数 `--grant-read-uri-permission`，而且 shell 无法替别的 App 授权 |
| `/sdcard/Android/data` 在 Android 11+ 屏蔽其他 App | 见坑 3 |

---

### 12. PowerShell 的编码问题（工具链层面）

- **中文参数传给原生 exe 会按 ANSI 编码**，`adb push` 中文名会坏 → 用 Python `subprocess` 传列表参数
- **内联 `python -c "..."` 里的转义引号会被 PowerShell 吃掉** → 稍微复杂就写成 `.py` 脚本文件
- 读 adb 输出要 `$env:PYTHONIOENCODING='utf-8'` + 写文件 + `Get-Content -Encoding utf8`，
  否则中文控制台会乱码（曾因此误判过 `有/无`）

---

### 13. 皮皮猫（皮皮喵）的数据布局（实测）

```
/sdcard/皮皮喵/                        ← 公共目录（可读）
    Crash/  Backups/  DownData/
        DownData/<漫画哈希>/
            Cover                      封面 JPEG
            <章节哈希>/
                .download              清单 JSON：noteName / chapterIndex / chapterName / source
                .content
                0 1 2 3 …              每页 JPEG（无扩展名，magic = ff d8 ff e0 … JFIF）
/sdcard/Android/data/com.gentle.ppcat/  ← 不可读（坑 3）
/data/data/com.gentle.ppcat/            ← 私有内部，只有 root 能读
```

**必须让用户先在皮皮猫里操作**：设置 → 缓存管理 → 打开「外部储存位置」+ 点「迁移数据到外部储存」，
内容才会出现在 `DownData`。迁移是**边跑边出现**的（实测体积持续增长），没迁完的章节会被跳过。

---

### 14. ⚠️ 相对地址解析别用 `java.net.URI.resolve`（Dart↔Java 语义分歧）

**现象**：漫画页里最常见的 `<a href="?page=2">下一页</a>` 解析出来是
`https://host/comic/1/?page=2` —— 末段被砍掉了，请求 404，取图链路直接断。

**根因**：`java.net.URI.resolve` 走 **RFC 2396**：引用只有 query/fragment（路径为空）时，
它把 base 的最后一段当文件名丢掉。Dart 的 `Uri.resolve` 走 **RFC 3986 §5.3**，保留完整路径。
移植时「照着写」就会带上这个差异（单测 `images_followUrlNext` 抓到了）。

**修法**：`source/Urls.kt` 自己实现——只对 query/fragment-only 与协议相对地址特判，
其余仍委托 `URI.resolve`；`HttpFetcher.resolveUrl` 与引擎都走它。

---

### 15. 引擎移植的三个「照抄就错」点（2026-10-09）

| 现象 | 根因 | 修法 |
|---|---|---|
| `$.data.list[0].name` 之类**全部读空** | `JTok.index` 写成非空 `Int = 0`，键 token 被当成「下标 0」；Dart 侧是 `int? index` | 改可空 + 键/下标互斥 |
| `//a/@href##/comic/(\d)##$1` 求值为空 | `##` 剥离外面套了 `if (!startsWith("//") && !startsWith("$."))`，与注释「先剥离再判断类型」自相矛盾；**且 xpath/json 的提前 return 又丢掉了 postRegex** | 对所有形态先剥 `##`；xpath/json 的 Seg 也带上 regex/replacement |
| `noFollow` 参数没人用 | `exchange()` 里仍用自动跟随重定向的 client，策略逐跳校验形同虚设 | 用 `followRedirects(false)` 的客户端副本 |

**通用经验**：跨语言移植时，「加个默认值」「提前 return」这类**看似无害的改写**最容易丢语义；
验收要靠**原项目的单测逐条对照**，而不是「跑起来看着对」。

---

### 16. Kotlin 字符串模板 + 中文会吞变量名（2026-10-09）

`"$mode完成"` 编译不过（`Unresolved reference: mode完成`）——**中文是合法的 Kotlin 标识符字符**，
`$mode` 后面紧跟汉字时模板会把它们连成一个标识符。**凡是变量名后面接中文，一律写 `${}`**。
（同类：`"$name的"`、`"$count个"`。）

---

### 17. 「设置改了但画面不变」= 值被缓存在对象里（2026-10-09）

裁边开关拨了以后画面**逐字节一模一样**。根因：`PageLoader` 的裁边标志是构造参数、
页面解码结果又在 LruCache 里 —— 改设置既没更新 loader 也没失效缓存。
修法：`PageLoader.setCropBorders()` 改标志 **并 `cache.evictAll()`**，`ReaderActivity.applyReaderSettings()`
里检测到变化就重绘。

**通用经验**：凡是「解码/渲染产物」带开关（裁边、分辨率、滤镜、双页），
都得回答一个问题：**开关变化时谁负责让缓存失效**。只改 Prefs 不改内存对象，
用户看到的就是「设置没反应」。

---
### 18. 备份/恢复：JSON 数字类型靠不住，必须自己带类型标记（2026-10-09）

**现象**：备份里存的浮点偏好，恢复后**静默消失**（键没了）。
**根因**：`SharedPreferences` 把 Int/Long/Float 分开存（读错类型直接 `ClassCastException`），
而 JSON 解析器对数字的还原**不统一** —— 实测 `org.json:json:20240303` 把小数解析成
**`java.math.BigDecimal`**（Android 自带实现是 Double）。靠「猜类型」必然丢值。
**修复**：`BackupValues` 改成**带类型标记**编码 `{"__t":"i|l|f|s","v":…}`，
解码按标记还原成精确类型；对无标记的旧备份保留兜底分支。

---

### 19. 嵌套结构别用 `JSONObject.opt()` 拼 Map（2026-10-09）

**现象**：从备份恢复后，483 个源**全都在、但一个都搜不出东西**；
`sources.json` 从 5.2 MB 缩成 114 KB。
**根因**：恢复时用 `JSONObject.opt(k)` 逐键拼 `Map`，嵌套的 `rules` 拿到的还是 `JSONObject`，
而 `ComicSource.fromJson` 只认 `Map` → 规则被**静默丢弃**（没有异常、没有日志）。
**修复**：统一走项目自己的 `Json.decode(obj.toString())` 把 JSON 还原成 `Map/List`，
并加单测锁住「嵌套 rules 完整还原」。

**通用经验**：**「静默丢数据」比「抛异常」危险得多**。凡是「读一份外部 JSON → 转成内部模型」的路径，
都要有一条**往返（round-trip）验证**：导出 → 改一个已知值 → 恢复 → 断言值回到原样。
这次正是这条验证把两个 bug 同时照出来的。

---
### 20. 点击区/切段这类「方向映射」必须用矩阵单测钉住（2026-10-09）

**现象**：点击区重构后，左→右阅读时**左侧变成了「下一页」**（应与右侧互换）。
真机上要「按一下、看页码」才能发现，靠肉眼审代码极易漏。
**根因**：把「左侧动作」写成了 `if (forwardLeft) tapNext() else tapPrev()`，
而调用处又按 `左→prev()/右→next()` 命名 —— 命名与语义拧了一次，方向就反了。
**修复**：把映射抽成纯函数 `TapZones.resolve(zone, rtl, fx, fy)` 返回 `PREV/NEXT/MENU/NONE`，
调用处只做 `when(action) { NEXT -> tapNext() ... }`；配 11 项单测覆盖
「6 预设 × 两种方向 × 反转 + 边界值」。

**通用经验**：**凡是「同一个手势在不同设置下含义相反」的逻辑，别写在事件回调里**，
抽成纯函数 + 矩阵测试。肉眼审查对「取反」类错误几乎无效。

---

### 21. 切段绘制要裁剪到当前段（2026-10-09）

**现象**：宽页拆分成左右两屏后，**两个半页同时出现在屏幕上**（左半居中、右半从右侧渗进来）。
**根因**：适配缩放由「另一边」决定时（这里 `min(sx, sy)` 取到了高度方向的 0.8），
当前段在屏幕上只有 640 px 宽，而整张图仍按 0.8 画满 1280 px —— 相邻段自然露出来。
**修复**：`resetToFit()` 记下当前段的屏幕矩形，`onDraw()` 用 `canvas.clipRect()` 只画这一段。

**通用经验**：**「只显示其中一部分」的绘制，裁剪要和缩放一起考虑**；
纵切时没暴露只是因为长条图恰好让段高填满了视图高度（巧合，不是设计）。

---
### 22. 新功能要按「模式」区分开关，别全局生效（2026-10-09）

**现象**：手机上（**连续滚动 + 适高**）打开一本漫画，画面看起来被切了一半。
**根因**：宽页拆分在**连续滚动**模式下也生效了。滚动模式里「按段高适配」会把半页
横向撑出屏幕（半页宽 1200 × 适高倍数 1.33 = 1592 > 屏宽 1080），于是看起来像被裁掉。
**修复**：宽页拆分只在**翻页模式**下自动生效（`Prefs.wideSplit() && !continuous`）；
连续滚动交给滚动本身，不做拆分。

**通用经验**：**同一个功能在「翻页/滚动」两种阅读模式下语义不同**。
加开关时先问一句：这个模式下的主要交互是什么（点击翻页 vs 滚动）？
凡是为「点击翻页」设计的东西（段位、拆分、点击区），都该在滚动模式下让位。

---
### 23. 「刮不到」先怀疑自己的查询词（2026-10-10）

**现象**：元数据刮削对着一本 `Berserk vol.1` 搜，**两个源都返回 0 条**；日志里 Bangumi 是超时（预期），
AniList 却"成功但为空"——看起来像两个源都不认识这本书。
**根因**：清洗标题时无脑 `substringBeforeLast('.')`。书架里的标题**本来就不带扩展名**，
于是 `Berserk vol.1` 被切成了 `Berserk vol`；而"卷号规则"要求 `vol` 后面跟数字，
匹配不到就把孤立的 `vol` 留在了查询词里 → AniList 对 `Berserk vol` **确实**返回 0 条，对 `Berserk` 返回 3 条。
**修复**：只在后缀**确实是已知扩展名**（cbz/zip/pdf/jpg…）时才去扩展名；
另加一条"孤立单位词"清理兜底。补单测 `volumeNumberIsNotMistakenForExtension`。

**通用经验**：
1. **搜索类功能失败时，先打印"查询词 + 每个源各返回几条"**——一行日志就能把
   「源挂了 / 源里真没有 / 查询词自己坏了」三种情况分开，否则全靠猜。
2. **字符串裁剪要带上"这真的是我要裁的吗"的判断**：`substringBeforeLast('.')` 看着无害，
   对 `vol.1` 就是灾难。

---

### 24. 多源设计要按"并行 + 合并"来，不要按"主备"（2026-10-10）

刮削最初写成「Bangumi 没有才查 AniList」，后来实测发现两件事：
- **Bangumi 的搜索接口不返回 infobox** → 拿不到作者，而 AniList 的 `staff` 有；
- **网络路径不同源可达性不同**（同一台机器上：主机能连 `api.bgm.tv`，模拟器连不上，
  但模拟器能连 AniList）。

所以改成**两个源并行发、结果合并去重**：延迟是 `max(t1,t2)` 而不是 `t1+t2`，
任何一个源挂了也不影响整体，且同一部作品会留下信息更全的那条。

**通用经验**：多源聚合时「主备」是最省事也最脆的写法；**并行 + 合并**才既有速度又有韧性。

---
### 25. 「最后阅读时间」必须在翻页时刷新（2026-10-10）

**背景**：跨设备同步靠一个时间戳判断"哪边的进度更新"。原本这个 `opened_at_` 只在**打开书**时写。
**后果**：在 A 机读到第 50 页（时间戳是打开那一刻），B 机只是**刚打开**同一本书（时间戳更晚）
→ 合并时 B 的"第 1 页"会赢，A 的进度被回退。
**修复**：`onPositionChanged`（每次翻页）里同时刷新 `last_page_` 与 `opened_at_`。

**通用经验**：**给"最后修改时间"这类字段定语义时，要问"什么操作算修改"**。
"打开"和"改动"是两件事；同步/备份/冲突解决依赖的是后者。

---

### 26. 合并策略只比时间，不比数值大小（2026-10-10）

用户的阅读位置**不是单调递增**的：往回翻两页、跳章、重读都是正常操作。
所以合并只能按时间戳取新，一旦图省事写成"取页码大的那个"，用户往回翻的进度就会被静默纠正回去——
而且这种 bug 很难被发现（用户只会觉得"进度偶尔会跳"）。

单测里专门钉了这个场景：`readingBackwardsIsRespected`。

---
### 27. PowerShell：单元素数组会塌缩成字符串，splat 时按字符拆开（2026-10-10）

**现象**：门禁脚本调用 `gradle @tasks`，Gradle 报 `Task 't' is ambiguous`。
**根因**：`$tasks = if (...) { @('testDebugUnitTest') } else { ... }` —— PowerShell 会把 `if` 输出的
**单元素数组塌缩成字符串**；而 `@tasks` 展开字符串时按 **IEnumerable\<char\>** 枚举，
于是 Gradle 收到的是一个一个字符（第一个就是 `t`）。
**修复**：显式声明类型 `[string[]]$tasks = ...`，数组就不再被塌缩。

**通用经验**：**给原生命令传参数时，永远用 `[string[]]` 或显式 `@(...)` 包住**。
这类 bug 的错误信息（`Task 't'`）看起来毫无关联，会让人往 Gradle 上找半天。

---

### 28. 门禁的"跳过条件"要覆盖脚本本身（2026-10-10）

第一版门禁用 `\.(kt|java|xml|gradle|pro)$` 判断"是否只改了文档"，结果**改 `scripts/gate.ps1`
和 `pre-commit` 时门禁自己被跳过**——门禁脚本改了却不验证门禁。
**修复**：把 `ps1|sh|py|json|yml|yaml` 也算代码。

**通用经验**：写"跳过/缓存/增量"这类优化时，**先问一句"这个条件会不会把该跑的情况也跳掉"**，
尤其是配置文件与脚本本身。

---
### 29. Kotlin 的块注释**会嵌套**（2026-10-10）

**现象**：`SecretStore.kt` 编译报 `Unclosed comment`（指向文件末尾），连带 `Prefs.kt` 报 `Unresolved reference`。
**根因**：KDoc 里写了一行路径 `` `/data/data/<pkg>/shared_prefs/*.xml` `` —— 其中的 `/*` 打开了
**嵌套块注释**，而 Kotlin 的块注释是可以嵌套的，于是它一直没闭合，把后面整个文件吞了。
**修复**：注释里避免出现 `/*`（改写成"应用私有目录里的 shared_prefs XML"）。

**通用经验**：在 KDoc 里贴**路径、glob、正则**时要小心 `/*` 与 `*/`。报错指向文件末尾时，
先往上找"谁开了个注释没关"。

---

### 30. 纯逻辑别依赖 Android API——单测里它们是桩（2026-10-10）

`SecretEnvelope` 一开始用 `android.util.Base64` 做编码，结果 JVM 单测里它返回 null / 抛 "Stub!"。
改成**自己写的十六进制**（40 行，显然正确，还能用已知向量断言 `"hello" → 68656c6c6f`）。
同理：`android.graphics.*`、`android.text.*` 都不该出现在可单测的模块里。

---

### 31. 从"被管道驱动"的环境跑 Gradle：守护进程会拖住调用方（2026-10-10）

**现象**：门禁脚本本身在终端里跑 2~8 秒就结束；但从自动化（CI / 脚本 / Agent）里
`pwsh -File gate.ps1 | Select-Object ...` 调用时，**永远不返回**。
**根因**：Gradle 拉起的**守护进程**继承了调用方的 stdout 句柄，上游等不到 EOF 就一直挂着。
另外 `Start-Process -Wait` 等的是**整棵进程树**，而守护进程长期存活 → 同样永不返回。
**可行写法**：`Start-Process -FilePath gradle.bat -NoNewWindow -PassThru -RedirectStandardOutput <文件> -RedirectStandardError <文件>`
然后**只** `$proc.WaitForExit()`（等客户端，不等树）。

**通用经验**：任何"启动常驻后台进程"的工具，在 hook/CI 里都要显式重定向 stdout/stderr，
否则"命令跑完了但调用方不返回"会非常难查。

---

### 32. `Start-Process` 不会替你给参数加引号（2026-10-10）

用 `Start-Process git -ArgumentList @('commit','-m','带 空格 的消息')` 时，参数被**拆成多个**，
git 把消息的每个词当成了 pathspec（报 `pathspec 'Keystore' did not match`）。
**修复**：提交信息写进文件，用 `git commit -F <文件>`（也顺便避免中文/换行的引号问题）。

---
### 33. 门禁只跑单测、不建 APK —— 验证新行为前必须自己装一次（2026-10-10）

**踩到的**：给同步引擎加好"密码解不开就提前中止"的守卫后，我直接跑设备验证 —— 结果**守卫没生效**
（服务端仍收到一次 PUT，当然是 401）。原因是**门禁只跑 `testDebugUnitTest`，不构建 APK**，
而我在加守卫之后只跑过门禁，没跑 `assembleDebug`，于是设备上装的是**旧包的旧逻辑**。
重新构建安装后，守卫按预期拦住了请求（服务端零新请求）。

**通用经验**：**单测绿 ≠ 设备上是新代码**。凡是"验证刚写的运行时行为"，
必须 `assembleDebug` + `install` 之后再做；这类假失败/假通过最容易浪费时间。

---
### 34. 华为 EMUI：`input swipe` 被禁、日志缓冲只有 256 KiB（2026-10-10）

- `adb shell input swipe` → `SecurityException: Injecting to another application requires INJECT_EVENTS permission`
  （`input tap` 却正常，`input roll` 也不行）。长列表/需要滚动的 UI 验证在华为上做不了。
- App 日志会被系统噪声几秒内挤出环形缓冲，看起来像"没打日志"。
  先 `adb shell logcat -G 8M` 扩容，再复现 → 日志就稳定了。

**通用经验**：把"这台设备能不能做 UI 自动化"当成**前置假设去验证**，别默认和模拟器一样。

---

### 35. 外部改 SharedPreferences 在华为上不生效（2026-10-10）

**做法**：`run-as` 把配置写进 App 的 `shared_prefs/*.xml`，冷启动 App 让它读取。
**结果**：App 读到的仍是旧值 —— 用文件探针证明 `dataDir`/`spFile`/`spKeys` 全对，就是那个键读出空串；
即使 `am force-stop` 后再 `am start -W`（报告 COLD）也一样。

**教训**：**"注入配置"这条快捷路径不要当成通用手段**。验证"配置类功能"要用 App 自己的 UI
（配置界面本身就是被测对象的一部分）；外部注入只适合做**只读观测**。

---

### 36. Android 的空字符串 prefs 是开闭标签形态（2026-10-10）

`<string name="k"></string>`（空串）≠ `<string name="k" value="" />`。
自写脚本若只匹配自闭合标签，就会**追加重复键**而不是替换 —— 而 Android 对重复键的取值行为
不是你能依赖的东西，于是出现"我明明写了值，App 读到空"这种极难排查的现象。
`tools/set_pref.py` 现已两种形态都匹配，并在替换时清理历史重复键。

---
### 37. RecyclerView 的 item 高度要改**根容器**，不是子 View（2026-10-10）

做条漫"整页撑开"时，我先改了 item 里 `ImageView` 的高度 —— 完全没效果。
因为 `item_page.xml` 的**根 FrameLayout 是 match_parent**，RecyclerView 按父容器把每一项量成一屏，
子 View 撑高只会被裁掉。改成设置 `holder.itemView.layoutParams.height` 才生效。

**另一个坑**：`uiautomator dump` 的 bounds 会**裁剪到屏幕**，
所以"item 是不是真的 9600 高"从 dump 里看不出来（永远显示 0~720）。
可靠的验证方式是**看截图**（长条页只显示第一段）或**看日志里的目标高度**。

---

### 38. 同一个正则坑犯了两次：改 prefs 的脚本必须覆盖两种标签形态（2026-10-10）

`tools/set_pref.py` 是"外部改 SharedPreferences 做验证"的小工具。它踩了两次同一个坑：

1. 第一次：只匹配自闭合 `<string name="k" value="v" />`，而 **Android 写空串用的是
   `<string name="k"></string>`**（开闭形态）→ 没替换、追加了重复键；
2. 第二次："修好"后写成 `<tag name="k"\s*(?:/>|>.*?</tag>)` —— 自闭合分支要求 `name` 后**紧跟 `/>`**，
   而真实标签中间还有 ` value="v"` → 又没匹配上。
   顺带还发现"先替换、再循环删重复"的写法会把**刚写进去的那条也删掉**（替换结果本身匹配模式），
   正确写法是「全部删掉、再插一条」。

现在四种情形都有回归验证：自闭合 / 空串开闭 / 有重复键 / 键不存在。
**教训：一次性写工具也要有最小验证**，否则它会在你最需要它准确的时候给出错误结论。

---
### 39. "恢复位置"必须在数据就绪之后再做一次（2026-10-10）

**现象**：页内进度存了 0.5，打开后却只跳到 1/16 的位置（360px 而不是 5952px）。
**根因**：恢复时用的是 `itemHeightOf()`，而那一刻**页尺寸还没预热**（读头部 16KB 是 IO，
放在后台协程里），于是 item 高度只能退回"一屏 720" → 偏移 = 0.5×720 = 360。
**修复**：预热完成后再定位一次；并且用 `userTouched` 标记判断"用户是否已经开始自己滑"，
碰过就不再动他。定位完把修正后的比例写回存储，否则里面留着第一次算出的错值。

**通用经验**：**依赖异步数据的"恢复/回填"操作，要么等数据到齐，要么允许做第二次**。
一次性的初始化路径里混进异步数据，就会出现"看起来生效了、其实差了十倍"这类错误。

---

### 40. 缩略图按"最长边"缩，会毁掉长条的左右留白检测（2026-10-10）

**现象**：长条页的左右白边裁不掉（普通页没问题）。
**根因**：裁边检测跑在缩略图上，缩略图按**最长边**缩到 256 —— 800×6000 的条漫页变成
**34×256**，左右各 10px 的留白只剩 **0.4 个像素**，列检测必然失效。
**修复**：长条页改按**宽度**缩（→ 256×1920），留白有 3 像素可判；再用像素总数上限
（200 万）兜住极端条漫（800×20000 会得到 160 万像素，一次性可接受）。

**通用经验**：**缩放采样时要问"我要检测的特征在哪一维"**。留白宽度是相对宽度的，
按最长边缩等于把这个特征抹掉。

---

### 41. 验证前先核对 pref 的**键名**（2026-10-10）

**现象**：给模拟器写了 `crop_borders=true`，截图里裁边完全没生效，一度怀疑是算法/改动的问题。
**根因**：真正的键叫 **`reader_crop_borders`**（我的脚本写成了 `crop_borders`）——
App 读的是前者，值是 false。
**教训**：注入配置前**先从代码里确认字面键名**（`grep` 出 `K_*` 常量的值），
不要凭印象拼。这类"键名写错"的表现和"功能坏了"一模一样。

---
### 42. 状态机的"退出路径"要和"进入路径"一样认真（2026-10-10）

自动滚动实现了"开始"，却漏了"在什么情况下必须停"：**切模式、切双页**时没人停它，
于是它继续给一个已经 `GONE` 的列表发滚动指令。加上"重新开始时重置计时基准"
（否则第一帧会把暂停时长算成位移，画面猛跳）。

**通用经验**：写"持续运行的状态"（定时器、轮询、动画）时，**先把"退出条件清单"列出来**：
用户切走、模式变了、界面不可见了、数据没了 —— 逐条落实，再写"开始"。

---

### 43. 由"谁"改用户设置，决定了要不要用书籍级覆盖（2026-10-10）

自动识别条漫原本写全局 `continuous`，实测后果是：打开一本条漫之后，
**所有页漫也跟着变成连续滚动**（用户完全莫名其妙）。
改成本书覆盖（`bk_<key>_*`）后，只有那一本被改动，而且用户在设置里能看到并关掉它。

**通用经验**：**"系统替用户做的决定"要落在最小作用域上**，并且要可撤销、可发现。
写全局等于替用户改了所有书的默认。

---

### 44. `ConcurrentHashMap`：跨线程共享的缓存别用 `HashMap`（2026-10-10）

页尺寸缓存被后台协程写、被 `onBindViewHolder` 在主线程读。`HashMap` 并发读写可能
抛 `ConcurrentModificationException`，扩容时甚至死循环（CPU 100%）。
换 `ConcurrentHashMap` 即可 —— 这类问题**在单测里几乎不会出现**（时序太短），
但线上会偶发，且现场极难复现。

---
### 45. 用户数据的 JSON 必须原子写（2026-10-10）

`ShelfMeta`（书架合集/标签/显示标题）、`ComicCache` 索引（离线副本）、`Follow`、`SourceStore`
原来都是 `file.writeText(...)`。写到一半被系统杀进程 / 存储写满 → 留下**截断的 JSON** →
下次解析失败 → 用户的合集和标签**全没了**。

修法：`AtomicWrite.write(target, text)`（临时文件 + `rename`）。顺带处理三件事：
父目录自动建、内容没变不写（省闪存）、同一文件并发写用一把锁 + 唯一临时名
（否则两个线程共用 `.tmp` 会互相踩，甚至把别人写了一半的内容 rename 成正式文件）。

**通用经验**：**凡是"用户手工积累"的数据（合集、标签、书源、追更），落盘都要原子**。
这类文件不大、写入不频繁，成本几乎为零，但丢一次用户就再也不信任这个 App 了。

---

### 46. 合并不只要看"谁更新"，还要看"时间戳可不可信"（2026-10-10）

跨设备同步按"最后阅读时间"取新。但如果某台设备**时钟错乱**（或被手动改到未来），
它的时间戳会**永远**大于其它设备 → 那台机器的旧进度会永久压住别人的真实进度，
而且用户完全看不出原因（"我在另一台读到 50 页，怎么回到 3 页了"）。

修法：`merge` 里挡掉"未来超过 15 分钟"的条目，并把这个计数暴露出来（便于诊断）。
容忍窗口是必要的：设备间差几分钟很正常，不能因此丢进度。

**通用经验**：**分布式合并里，"时间"本身是不可信输入**。要么用逻辑时钟/版本向量，
要么给墙上时钟加上合理性检查。

---

### 47. 吃外部输入的地方都要有上限与夹取（2026-10-10）

这一轮的问题几乎都出在"外部数据"上：网盘上的快照（页码可能是负数/天文数字）、
用户挑错的备份文件（几百 MB）、别的 App 传来的漫画（页数未知 = 0）。

**通用经验**：**把"外部输入"当成敌对数据**：数量级要夹、长度要截、大小要限、
时机要校验（未来的时间戳）。这些检查每条都只要一两行，但少了任何一条都可能在
真实使用中变成"莫名其妙"的现象。

### 48. "看起来像信息行"的行，点下去会删东西（2026-10-10）

设置/缓存页里那些右边显示「3 张 · 349 KB」「1 本 · 55 KB」的行，视觉上就是信息展示，
点一下却会**立刻清空**。离线副本尤其危险：它可能正是**唯一能读的形态**
（源在网盘上、或 SAF 授权被回收），删掉就必须重新缓存。

修法：凡是**不可一键恢复**或**代价较大**的动作都先问一句 ——
`confirmClear(a, 标题, 说明, 按钮文案) { ... }`，说明里带上**数量与体积**
（"将删除 1 本离线副本（55 KB）"比"确定要删除吗"有用得多）。

**通用经验**：**破坏性操作要满足三条 —— 可发现（不是藏在信息行里）、有说明（删什么、后果是什么）、
可反悔（确认框）**。缓存类可以轻一点（能重下），用户数据类必须重（离线副本、阅读进度、合集）。

---

### 49. 设置的"语义"要和实现一致（2026-10-10）

「自动清理图片缓存：超过 3 天」的实现却是 `CoverLoader.clear()` —— **全删**。
用户选"超过 3 天"是想要"别用完就删，但也别攒着"，实现却给了"一次全清"：
书架封面全部重解码（慢、耗电），**源文件夹不在线时封面直接消失**（不可恢复的体验损失）。

**通用经验**：**用户能配置的档位，实现必须逐档对上**。做不到就改设置项的名字/选项，
别让"我以为它只删旧的"变成一次全清。

---

### 50. 内存压力要主动让路（2026-10-10）

全 App 没有 `onTrimMemory`：切后台、前台内存吃紧时，几十 MB 已解码的封面/页面位图一直占着，
进程更容易被系统回收 —— 而用户回来时又要重新解码一遍，**双输**。

修法：`App.onTrimMemory`（UI_HIDDEN / RUNNING_LOW 以上）放掉封面**内存**缓存（磁盘不动）；
`ReaderActivity.onTrimMemory` 放掉页面缓存。

**通用经验**：**"缓存有上限"不等于"会主动让路"**。系统的内存信号（`onTrimMemory`）
是免费的优化机会，处理它只要十几行。

### 51. 批量删除要先问"删错了会怎样"（2026-10-10）

重复书检测用**首图指纹**，而"两本不同的书共用同一张封面/扉页"是真实存在的
（出版社通用封面、汉化组扉页、样张）。原来的流程：对话框里给可疑的组标上"⚠ 页数差很多"，
然后一键"删除重复（各留最早一本）"—— **把标了警告的也一起删了**。
而删掉的是应用私有目录里的离线副本：原来源不在线时（网盘、SAF 授权被回收）就**永久丢失**。

修法：多选对话框逐组勾选（默认只勾"页数接近"的）+ 删除时**再按本过滤一次** +
低置信度的用文案明确说"不会删"。

**通用经验**：**批量破坏性操作必须满足"默认保守"**：
默认勾选项要选置信度高的，"不确定的"不进默认选择，而不是"标个警告然后照样删"。
另外，删除前问一句"**删错了能不能恢复**" —— 能重下的（缓存）可以粗一点，
不能恢复的（离线副本）必须细。

---

### 51. 批量删除要先问"删错了会怎样"（2026-10-10）

重复书检测用**首图指纹**，而"两本不同的书共用同一张封面/扉页"是真实存在的
（出版社通用封面、汉化组扉页、样张）。原来的流程：对话框里给可疑的组标上"⚠ 页数差很多"，
然后一键"删除重复（各留最早一本）"—— **把标了警告的也一起删了**。
而删掉的是应用私有目录里的离线副本：原来源不在线时（网盘、SAF 授权被回收）就**永久丢失**。

修法：多选对话框逐组勾选（默认只勾"页数接近"的）+ 删除时**再按本过滤一次** +
低置信度的用文案明确说"不会删"。

**通用经验**：**批量破坏性操作必须"默认保守"**：默认勾选项只选置信度高的，
"不确定的"不进默认选择；删除前问一句"**删错了能不能恢复**"——
能重下的（缓存）可以粗一点，不能恢复的（离线副本）必须细。

---

### 52. "迁移"类操作要比一比，不能只处理"一边为空"（2026-10-10）

换源（换文件位置）时 `mergeProgress` 只在"一边进度为 0"时才搬运，两边都有就各留各的页码、
只把时间戳对齐 → 用户换源后打开新位置的书，**从更早的一页开始**，而且很难归因
（用户会以为是自己记错了）。

修法：抽出 `ProgressMerge.decide`，规则与跨设备同步的 `ProgressSync.merge` **保持一致**
（时间新的赢；时间相同取读得更远的）。两处一套规则，避免以后各改一边。

**通用经验**：**"合并"这件事在一个 App 里只该有一套规则**。新写一个迁移/合并逻辑前，
先找有没有现成的（这里是同步的 merge），保持一致比自己再想一套更不容易出偏差。

---

### 53. 整数截断会悄悄改变"要不要问用户"（2026-10-10）

`abs(a-b) * 100 / max(a,b)` 这种写法：100 与 126 的真实差距是 20.6%，截断成 20 →
被判成"页数接近" → 少问用户一次。**截断的方向恰好是危险的那一侧。**

**通用经验**：做阈值判断时**用乘法比较，不要先除再截断**：
`diff * 100 <= percent * max` 比 `diff * 100 / max <= percent` 严格且不丢精度。
凡是"这个边界决定要不要打扰用户/要不要删数据"的地方，都值得写成精确比较并补一条边界单测。

### 54. 后台任务的作用域绝不能是 Activity 的 lifecycleScope（2026-10-10）

下载队列原来这样接线：`DownloadQueue.attach(this, lifecycleScope)`。
后果：用户**按下返回键退出书架**（或屏幕旋转）导致 Activity 销毁时，
`lifecycleScope` 被取消 → **正在下载的章节一起被取消**。
用户完全无法理解："我什么都没干，下载怎么全变成已取消了？"

修法：`QueueScope`（进程级 `CoroutineScope(SupervisorJob() + Dispatchers.IO)`），
`attach(ctx)` 只记 appContext，作用域永远是它自己的。并且把这条性质**做成可单测的对象**
（`QueueScopeTest`：调用方作用域取消后队列仍活着并能继续跑任务）。

**通用经验**：**任务的生命周期要跟"它服务的对象"对齐，而不是跟"碰巧发起它的界面"**。
后台任务（下载、同步、导入）应当挂在进程/应用级作用域上；
只有"界面活着才有意义"的工作（刷新列表、动画）才用 `lifecycleScope`。

---

### 54. 后台任务的作用域绝不能是 Activity 的 lifecycleScope（2026-10-10）

下载队列原来这样接线：`DownloadQueue.attach(this, lifecycleScope)`。
后果：用户**按下返回键退出书架**（或屏幕旋转）导致 Activity 销毁时，`lifecycleScope` 被取消 →
**正在下载的章节一起被取消**。用户完全无法理解："我什么都没干，下载怎么全变成已取消了？"

修法：`QueueScope`（进程级 `CoroutineScope(SupervisorJob() + Dispatchers.IO)`），
`attach(ctx)` 只记 appContext，作用域永远是它自己的；并把这条性质**做成可单测的对象**
（`QueueScopeTest`：调用方作用域取消后队列仍活着、并能继续跑任务）。

**通用经验**：**任务的生命周期要跟"它服务的对象"对齐，而不是跟"碰巧发起它的界面"**。
后台任务（下载、同步、导入）挂进程/应用级作用域；只有"界面活着才有意义"的工作
（刷新列表、动画）才用 `lifecycleScope`。

---

### 55. SupervisorJob 只保护"直接子任务"（2026-10-10）

写 `QueueScopeTest` 时我第一版就错了：在子协程里再 `launch { throw ... }`，
以为兄弟任务不受影响 —— 实际整条链都被取消了。**SupervisorJob 只隔离直接挂在它下面的任务。**

对 DownloadQueue 来说恰好没问题（`pump()` 是把每个任务**直接** launch 在作用域上），
但如果哪天有人把它改成"在一个子协程里循环下载多章"，这层保护就没了。
所以测试里明确写下这条边界（`oneTaskFailureDoesNotCancelSiblings`）作为防线。

**通用经验**：**协程的结构化并发语义要"按层"理解**。写测试时如果发现"跟我以为的不一样"，
先怀疑自己对语义的理解，再看代码 —— 这次就是理解错的那一方。

---

### 56. 外部内容也要有"量级"上的防备（2026-10-10）

单页图片没有大小上限：规则写错（比如 `contentUrl` 指到了一个视频地址）时，
会把几百 MB 一次性 `getBytes` 进内存再写盘。漫画单页正常几十 KB~几 MB，64 MB 已极宽裕。

**通用经验**：与"外部输入要夹取"（坑 47）同一条，但这次是**空间量级**：
凡是"下载/解析外部内容"的地方都该问一句"如果对方给的东西大得离谱会怎样"。

### 57. "静默失败"是最难查的一类（2026-10-10）

JSON 源里写 `ruleSearchName = name`（legado 系源的标准写法）时，引擎把裸键当 CSS 处理，
而 CSS 遇到 JSON 节点只会返回空 —— 于是**搜不到任何结果**。
查这个问题时，现象是"这个源没结果"，而**所有可观察的信号都是正常的**：
假站日志 `HTTP 200`、返回的 JSON 完全正确、源上还记着 `lastOkAt`（搜索链路是成功的）。
最后只能靠"把求值器单独拎出来喂同一段 JSON"才定位到。

**通用经验**：**"外部一切正常但结果为空"必须能自查**。凡是这种形状的链路，
至少要有 ①一条能单独跑求值器的单测（本轮补了 `RuleJsonEvalTest`）；
②失败原因能落到源对象上（`lastError`）。否则用户和你都只能猜。

---

### 57. "静默失败"是最难查的一类（2026-10-10）

JSON 源里写 `ruleSearchName = name`（legado 系源的标准写法）时，引擎把裸键当 CSS 处理，
而 CSS 遇到 JSON 节点只会返回空 —— 于是**搜不到任何结果**。现象是"这个源没结果"，
而**所有可观察信号都正常**：假站日志 `HTTP 200`、返回的 JSON 完全正确、源上还记着 `lastOkAt`
（说明搜索链路本身是成功的）。最后只能靠"把求值器单独拎出来喂同一段 JSON"才定位。

**通用经验**：**"外部一切正常但结果为空"的链路必须能自查**：①有一条能单独跑核心环节的单测
（本轮补了 `RuleJsonEvalTest` 6 项）；②失败原因能落到对象上（源上的 `lastError`）。
否则用户和你都只能靠猜。

---

### 58. 真实环境不稳定时，先造一个假环境（2026-10-10）

"下载在退出界面后是否继续"这条，靠真实漫画站验证不了（模拟器上时通时不通、章节页数不定、
下载太快来不及中途操作）。假源（本地 HTTP + 可控延迟 + `adb reverse`）把这件事变成了
**确定性、可重复、可自动化的测试**：每图 2 秒 → 有充足时间在下载中途按返回键。

**通用经验**：**当"集成验证"依赖不可控的外部系统时，把它替换成一个你自己能控制的假实现**。
成本通常只有几十行（本轮的假站 150 行 Python），收益是这条链路从此可以反复验、
而且能造出真实环境里很难遇到的时序（慢网、超时、半途中断）。

### 59. "能用一半"的 bug 最容易被忽略（2026-10-10）

取图请求忘了带源级请求头。为什么一直没被发现？因为**搜索和目录完全正常** ——
搜索/详情走 `SourceRuntime.headers`（含源级 UA），只有取图这条路是自己拼的头。
用户看到的现象是"这个源能搜到书，点进去图是空的"，而开发者拿着同一个源测搜索/目录会觉得"这源没问题"。

**通用经验**：**同一个"上下文"（UA、Cookie、代理）在每条出口路径上都要带上**。
实现里出现"两处各自拼请求头"就是信号 —— 应当收敛成一个 `merge` 函数（本轮就是这么修的），
凡是发请求的地方都调它。

---

### 60. 拿真实数据做一次普查，比读代码更能发现"哪些是坏的"（2026-10-10）

`tools/source_rule_survey.py` 不做任何网络请求，只分析 484 个真实源的规则形状，
就量化出"17 个源被上个修复救回""188 个源带自定义 UA"这类结论 ——
读代码只能发现"有没有处理"，读数据才能知道"有多少用户会碰到"。

**通用经验**：修完一类问题后，**用手上的真实语料估一下影响面**：
既是给用户的交代（"这影响 38.8% 的源"），也能决定下一个该修什么（按数量排序）。

---

### 61. "分类统计"不能替代"能力探针"（2026-10-10）

上一轮我用规则字符串的形状做普查，把 `a@title`（裸标签+属性）归进了"未归类写法"，
于是报告里写着"13 个源含可疑写法" —— 实际上**引擎本来就支持它**（102 个源在用）。
形状分类只能回答"写法长得像什么"，回答不了"引擎吃不吃"。

修法：写一个**能力探针**（把每种写法喂给求值器，直接打印结果），
先拿到"能用/不能用"的事实，再叠加"语料里出现多少次"来排序。
两轮下来真正该修的是 `..`（43 源）、`@NoFetch`（11 源）、`@json:`（4 源）。

**通用经验**：**"有多少"要用语料统计，"行不行"要用探针实测** —— 两者相乘才是优先级。
只做前者会修错东西（浪费在已支持的特性上），只做后者会修偏（修了没人用的写法）。

---

### 62. 路径语法要"整条"解析，不能只认开头（2026-10-10）

`$.a.b` 支持、`$..a` 不支持 —— 差的就是"开头两个字"。后果却是静默取空：
分析器不认 `$..` 开头，直接掉进 CSS 分支，于是 43 个源的列表/字段取不到值。
同类的还有"路径中间的 `.*`"（3 个源，暂未做）。

**通用经验**：**解析外部 DSL 时，把"合法形态"写成一张表并逐条覆盖**，
别用"startsWith 一个前缀"来代表一整类语法；每种形态都要有单测钉住（本次补了 `RuleJsonDeepTest` 9 项）。

### 63. 权限声明 ≠ 权限可用（2026-10-10）

`AndroidManifest` 里写了 `POST_NOTIFICATIONS`，但代码从不申请、也不检查。
在 Android 13+ 上，没授权的通知会被**静默丢弃** —— "追更"永远不提醒，且没有任何报错。
更麻烦的是：开发机是 Android 12（没有这个运行时权限），**本地怎么测都是好的**。

**通用经验**：**"声明了权限"只代表"可以申请"，不代表"能用了"**。
凡是依赖运行时权限的能力（通知、定位、后台、存储），都要：
①运行时申请；②用之前查一次实际状态（`areNotificationsEnabled` 等）；
③把状态写进可诊断日志。三者缺一，就会出现"只在别人手机上坏"的问题。

---

### 63. 权限声明 ≠ 权限可用（2026-10-10）

`AndroidManifest` 里写了 `POST_NOTIFICATIONS`，但代码从不申请、也不检查。
在 Android 13+ 上，没授权的通知会被**静默丢弃** —— "追更"永远不提醒，且没有任何报错。
更麻烦的是：开发机是 Android 12（没有这个运行时权限），**本地怎么测都是好的**。

**通用经验**：**"声明了权限"只代表"可以申请"，不代表"能用了"**。
凡是依赖运行时权限的能力（通知、定位、后台、存储），都要：
①运行时申请；②用之前查一次实际状态；③把状态写进可诊断日志。
三者缺一，就会出现"只在别人手机上坏"的问题。

---

### 64. 后台任务要有"单轮工作量"上限（2026-10-10）

追更原来把全部条目挨个请求一遍。WorkManager 给单个 worker 的上限是 **10 分钟**，
名单一大就会跑到一半被掐断 —— **后面的条目永远排不到**，而用户只看到"有的书提醒、有的不提醒"
（这种"部分生效"最难被当成 bug 报上来）。

修法：`FollowPlan` 按"最久没检查"排序 + 单轮上限，保证每部都会被轮到。

**通用经验**：**任何"遍历用户数据的后台任务"都要能分片**：排序 + 上限 + 下轮接着跑。
"一次跑完"在小数据量下看着没问题，一放量就是静默的半途而废。

---

### 65. 系统跳转要选"一定打得开"的那个（2026-10-10）

`ACTION_APP_NOTIFICATION_SETTINGS` 在主流 ROM 上直达通知页，最好用；
但在 MuMu 的 Android 12 上**能 resolve、却打不开** —— 用户点「去设置」毫无反应。
而 `ACTION_APPLICATION_DETAILS_SETTINGS` 在各家 ROM 上都稳定。

**通用经验**：**引导用户去系统设置的跳转，优先选最通用、最老牌的那个 action**，
必要时用"多一次点击"换可靠性；并且**跳转失败要能说话**（至少告诉用户手动路径），
否则用户只会觉得按钮坏了。

### 66. "原子写"不等于"并发安全"（2026-10-10）

前几轮我把落盘改成了临时文件 + rename（`AtomicWrite`），解决了"文件被写坏"。
但这轮审计发现另一类问题：**两次"整份读改写"互相覆盖** ——
文件每次都是完整的，可**先写进去的那条数据已经没了**。
`ComicCache` 的 11 个写入口里只有 1 个加了锁，而写者来自后台（下载/刮削/去重）与前台（导入/删除）。

**通用经验**：**"写文件原子"和"逻辑上不丢更新"是两件事**：
- 原子写解决"读者看到半个文件"；
- 互斥（或版本号/合并）解决"两次读改写互相覆盖"。
存储实现"读全量 → 改 → 写全量"时，**必须让这段临界区互斥**，并且**逐个写入口核对** ——
只给其中一个加锁，比完全不加更隐蔽（看起来"有考虑并发"）。

---

### 66. "原子写"不等于"并发安全"（2026-10-10）

前几轮我把落盘改成了临时文件 + rename（`AtomicWrite`），解决了"文件被写坏"。
但这轮审计发现另一类问题：**两次"整份读改写"互相覆盖** ——
文件每次都是完整的，可**先写进去的那条数据已经没了**。
`ComicCache` 的 11 个写入口里只有 1 个加了锁，而写者来自后台（下载/刮削/去重）与前台（导入/删除）。

**通用经验**：**"写文件原子"和"逻辑上不丢更新"是两件事**：原子写解决"读者看到半个文件"，
互斥（或版本号/合并）解决"两次读改写互相覆盖"。存储实现"读全量 → 改 → 写全量"时，
必须让这段临界区互斥，并且**逐个写入口核对** —— 只给其中一个加锁比完全不加更隐蔽
（看起来"已经考虑过并发"）。

---

### 67. 并发问题要用"对照组"证明，不能靠"跑一遍没事"（2026-10-10）

竞态是概率性的：修复后跑一遍没出事，不能说明之前有问题、现在修好了。
所以这轮的验证是：**同一份代码逻辑跑两组 —— 不加锁 vs 加锁**，
结果 1600 条里不加锁只保住 247 条（丢 84.6%）、加锁一条不丢。
另外把"设备端并发跑一遍"只当**补充证据**（它修复前也可能通过）。

**通用经验**：验证并发/时序类修复，要能**构造出失败**（对照组），否则你的"验证通过"没有信息量。
同类做法：故意放大交错窗口（`Thread.yield()`）、注入延迟、用确定性调度器。

### 68. 原生数组参数要显式包住，`run-as` 写不了 `/sdcard`（2026-10-10）

两件小坑，都跟"在设备外面改设备里面的东西"有关：

1. **`run-as com.dsh.comic cp /sdcard/x.xml …` 报 `Permission denied`** —— 不是 `cp` 的问题，
   是 `run-as` 的 UID 读不了 `/sdcard`（SELinux 把 sdcard 划给了 media 域）。
   **正解**：用管道绕过文件读取：
   `adb shell "cat /sdcard/x.xml | run-as com.dsh.comic sh -c 'cat > /data/data/…/comic_reader.xml'"`。
2. **注入 prefs 后 UI 没变，先查键名**（呼应坑 41）：同步的键是 `sync_webdav_url` /
   `sync_webdav_user`，不是 `sync_url` / `sync_user`；对着 `Prefs.kt` 的 `K_SYNC_*` 常量核对即可。
   另外**别在 XML 里留同名重复键**——SharedPreferences 解析时后出现的覆盖前面的，
   你以为写进去的"有值那条"可能正好被文件末尾的"空值那条"盖掉。

**通用经验**：改设备上的状态后"没生效"，八成是**你写的地方和被读的地方不是一处**（键名/路径/容器）；
先确认"读的那一端到底从哪读"，再动手写。

## 六、真机测试手册

**设备**：华为 JLN-AL00（Android 12 / API 31 / 1080×2388 / density 480），序列号 `2HMYD22331403589`

```powershell
$adb='C:\Users\17003\platform-tools\adb.exe'; $d='2HMYD22331403589'

# 安装
& $adb -s $d install -r app\build\outputs\apk\debug\app-debug.apk
& $adb -s $d shell "appops set com.dsh.comic MANAGE_EXTERNAL_STORAGE allow"   # 重装后要重设

# 看日志
& $adb -s $d logcat -d -s MiaoYue:*
& $adb -s $d logcat -d -b crash        # native 崩溃（SIGABRT）在这里，不在 main

# 私有目录
& $adb -s $d shell "run-as com.dsh.comic ls -l files/comics"
& $adb -s $d shell "run-as com.dsh.comic cat files/comics/index.json"
& $adb -s $d shell "run-as com.dsh.comic cat shared_prefs/comic_reader.xml"
```

### UI 自动化脚本（`tools/ui.py`）

**序列号用环境变量切**：`$env:ADB_SERIAL='2HMYD22331403589'`（默认 `emulator-5554`）

```powershell
python tools\ui.py shot out.png      # 截图（二进制安全）
python tools\ui.py dump              # 打印可见节点的文字/描述与坐标
python tools\ui.py tap "扫描手机上的漫画"   # 按文字定位并点击（比坐标可靠）
python tools\ui.py tapxy 540 1252    # 按坐标点击
```

**注意**：底部导航**只有选中项显示文字**，所以 `tap "设置"` 找不到，要用坐标。
`dump` 只返回有 text/content-desc 的节点。

### 其他测试工具

| 脚本 | 用途 |
|---|---|
| `tools/minidav.py` | 起一个最小 WebDAV 服务器（`0.0.0.0:8081`，demo/demo123），验证网络来源 |
| `tools/push_to_device.py <serial> <dest>` | 推送测试漫画（Python 传参，避免中文名被 PowerShell 弄坏） |
| `tools/make_test_comics.py` | 生成测试素材：普通 24 页 cbz / 条马 8 页 cbz / 图片文件夹 / 12 页 PDF |
| `tools/make_icon.py` | 生成启动图标（Pillow，超采样绘制猫头 + 珊瑚橘渐变） |
| `tools/online_smoke/` | **在线书源烟雾测试站**：静态 HTML + 3 张纯色页图。起法：<br>`python -m http.server 8080 --bind 127.0.0.1`（在该目录下）+ `adb -s <serial> reverse tcp:8080 tcp:8080`，<br>再把下面这份源 JSON 注入 `files/sources.json`（`run-as` + base64，见 §六）。截图在 `tools/online_smoke/shots/` |

**烟雾测试源 JSON**（配合 `tools/online_smoke/`）：

```json
{"version":1,"sources":[{"id":"smoke-local","name":"本地烟雾测试源","url":"http://127.0.0.1:8080","enabled":true,
 "rules":{"searchUrl":"/search.html?q={{key}}","searchList":".item","searchName":".title@text",
 "searchAuthor":".author@text","searchCoverUrl":"img.cover@src","searchBookUrl":"a.title@href",
 "bookName":".name@text","bookAuthor":".author@text","bookIntroduce":".intro@text",
 "chapterList":".chapters a","chapterName":"@text","chapterUrl":"@href","contentUrl":"img.pic@src"}}]}
```

**模拟器上测 WebDAV**：`adb -s emulator-5554 reverse tcp:8081 tcp:8081`，
App 里填 `http://127.0.0.1:8081`（真机同 LAN 时用电脑的内网 IP；不确定网络就走 adb reverse）。

---

## 七、待办 / 已知问题

### 待办
- [x] 打 **release 版**（2026-10-09：`assembleRelease` BUILD SUCCESSFUL，
      产物 `app/build/outputs/apk/release/app-release.apk`）
- [x] **导入的封面优先用皮皮猫那张 `Cover`** —— 代码已写（`CoverLoader.putDisk` +
      `PpcatImporter` 里已调用），**2026-10-09 真机逐字节验证通过**（见下方「已修：封面链路」）
- [x] 库内漫画的**封面**：远程下载/分享接收进来的书 —— 结论「通用来源没有真正的封面，
      第一页就是最优解」，同时补了 **sidecar 封面探测**（`cover.jpg` / 与书名同名的图）。
      见下方「已修：封面链路」
- [x] 网络来源的**超时/重试**再细化（`RemoteClient.kt`：CONNECT 10s / 列表读 20s /
      下载读 30s；`RetryInterceptor` 5xx+IOException 重试 3 次，退避 400/1200ms；
      `friendly()` 按异常类型细分）
- [x] `.cbr / .rar` 支持（`RarArchive.kt` + junrar **8.1.1**；见下方「已修」）
- [x] 阅读器增强：双页、音量键翻页、手势调亮度
- [x] 阅读器**设置抽屉**（`ReaderSettings.kt`，仿皮皮猫；见下方「已修」）
- [x] **纵切**真机跑通（见下方「已修：纵切」；修了「段位被重置」的真 bug）
- [x] **在线书源**：comic-forge 引擎 → Kotlin 移植 + 书源管理/搜索/详情/抓章入库
      （2026-10-09；见下方「已做：在线书源」，78 项单测 + 真机全链路验证）
- [x] **P0-① 单源串行**：章节批量下载改为「同源串行、跨源并行」（`KeyedLimiter`，防封 IP）
- [x] **P0-② 发现页浏览**：引擎的 `exploreEntries()/explore()` 接进 UI（入口/分类墙/翻页/优雅到底）
- [x] **P0-③ 三档探针体检**：搜索命中 → 详情目录 → **真取第一张图**，得分写回源并显示「可用 N/3」
- [x] **P0-④ 自动裁边**：`BorderCrop`（纯 IntArray 算法 + 缩略图检测），阅读器开关实时生效
- [x] **P0-⑤⑥⑦⑧ 一轮做完**（0.6.0）：
  - **书源导出/分享 + 锁定**：长按源 → 锁定（删除被拦）/ 复制 JSON / 分享 / 导出全部
  - **整库备份/恢复**：`Backup.kt`，一个 JSON 装下进度+书源+订阅+偏好+离线索引（SAF 存/取）
  - **点击区预设 + 反转**：默认 / L 形 / Kindle 式 / 仅边缘 / 左右各半 / 关闭 + 左右·上下反转
  - **阅读统计**：今日 / 近 7 天 / 累计（时长+页数），只在 RESUMED 计时
  - **夜间调光 + 墨水屏**：黑色遮罩 20%~80%（不动系统亮度）、每 N 页黑→白闪、单色灰度渲染
  - **原图分辨率档**（不降采样）与**双页「封面独占一页」对齐**（来自阅读体验调研）
- [x] **P2-⑯ 跨设备进度同步**（0.9.0，2026-10-10）：用户自备 WebDAV（坚果云/NAS/Nextcloud），
      每台设备写自己那份 `progress-<设备>.json`，读的时候按**最后阅读时间**合并；
      启动自动同步 + 设置页手动同步 + 测试连接。**不经过任何我们的服务器**
- [x] **P2-⑲ 元数据刮削**（0.8.0，2026-10-10）：Bangumi + AniList 双源并行搜索 → 候选挑选 →
      写显示标题/作者/标签 + 下载封面 + 写 ComicInfo.xml
- [⏸] **P2-⑰ 翻译**：spike 完成（见 `docs/research/05-翻译可行性-spike.md`）→
      用户库存以汉化版为主，**函数价值不足，暂缓**；资产与参数已归档，续做时走「换漫画专用检测器」路线
- [ ] **P2 剩余**：⑱ 超分（本地放大）/ ⑳ 源在服务器跑（把抓取放到自建服务端）。
      （⑯ 跨设备进度同步已做，见 0.9.0 / 本文件「P2-⑯」条）
- [x] **P1 全部六项**（0.7.0，2026-10-10）：
  - **⑫ 书架搜索 + 合集/标签**：搜索框（默认收起，点 🔍 展开）+ 合集筛选行 + 批量「合集」按钮
  - **⑬ 重复书检测**：首图感知哈希（dHash）+ 汉明距离，带页数差提示防空判
  - **⑭ ComicInfo.xml 读写**：导入时自动读元数据（作者/系列），可写回原目录或副本旁
  - **⑮ 书籍级设置覆盖**：一本书单独设阅读模式/方向/裁边等（开启时从当前全局值复制一份）
  - **⑪ 全局下载队列**：跨书排队、可取消/重试/清理，详情页「下载」直接入队
  - **⑩ 追更**：WorkManager 定期比对章节数，有新章才通知（默认 12 小时，可 6/12/24/48）
- [x] **P0-⑨ 宽页拆分**（0.6.0 收尾）：**复用已有的「切段」机制改轴**，不给 adapter 加虚拟页
      —— 宽高比 ≥1.25 的页面自动横拆左右两屏，翻页先消耗「段位」；含**段裁剪**防相邻半页渗出
      （原本设想的是虚拟页映射，实测发现不必：切段机制完全够用，且不动索引/进度/预加载）
- [x] **JS 引擎**：接 Rhino（沙箱 + 看门狗），`$function getImgList` 类源能取图了
      （2026-10-09 下午；见下方「已做：JS 引擎 / 源订阅 / 批量下载」）
- [x] **源订阅**：移植 `repo_client`/`ppcat_store`/`tolerant_inflate`（含加密仓库的明文分片提取），
      支持「仓库订阅 → 比版本 → 增量更新」
- [x] **章节批量下载**：详情页「下载全部 / 下载未读 / 停止」
- [x] **皮皮喵源导入**：483 条去重有效集已导入（去重 9 组 / 剔无效，含 265 条 JS 取图源）
- [x] 在线书的**更新检查**（同书新章提示）（0.11.11）：`OnlineBooks` 自动登记 +
      `OnlineUpdateWorker`（见下方「已做：在线书更新检查」）
- [x] 发现页入口（0.11.11）：书源/在线漫画 从 设置→更多 提到**书架工具栏**（罗盘按钮）
- [x] 源订阅的**自动检查**（0.11.11）：启动时静默比对 `meta.ruleVersion`（一天最多一次，
      只发现不自动应用；可在设置里关）

### 已知问题
- **扫描手机漫画的根目录被收窄过**：刻意不收通用的 `Download`/`Documents`，
  因为实测扫出 26 项里大部分是用户的备考 PDF，干扰太大。
  放在 `Download` 里的漫画要用「导入漫画文件」手动选。
- 导入是**复制**，会占双份空间；开了「导入后清理源缓存」才能省回来。
- `LibraryActivity.kt` 本来 1294 行，**已拆** —— 批量选择/换源/删除抽到 `ShelfBatch.kt`
  （协作类 + `Host` 回调接口，因为 Kotlin 没有 partial class）。
  「导入」部分仍在 LibraryActivity，可继续拆。
- 在线书源**没有做「用户自备源」之外的任何辅助**：不内置、不推荐、不检索源列表（这是刻意的）。

---

### ✅ 已做：发现页入口 + 源订阅自动检查（0.11.11）

两件"藏在深处/要手动点"的事，把它挪到用户能顺手摸到的地方：

**① 书源入口提到书架工具栏**（原来：设置 → 更多 → 在线漫画（书源））
- 书架顶部工具栏（搜索/排序/视图 之后）新增一个**罗盘按钮**（`btn_discover`）→ 直接进
  `OnlineActivity`。参照皮皮猫「发现」页把书源入口聚合到主界面的做法。
- 保留设置里那条「在线漫画（书源）」，两处入口并存（工具栏是快捷方式）。

**② 源订阅启动时静默检查**（原来：在线漫画 → ⋮ → 检查更新，得手动点）
| 新增/改动 | 说明 |
|---|---|
| `SourceRepoCheck.kt`（新） | 纯逻辑 `shouldRun()`（**24 小时最多一次** / 空订阅跳过 / force 覆盖）+ `pending()`（只留"远端版本更高"的）；`run()` 逐个**只拉 meta**（几 KB）比版本，单仓库失败静默跳过 |
| `Prefs` | `repo_auto_check`（默认开）/`repo_check_at`（限流时间戳） |
| `LibraryActivity` | `onCreate` 末尾 `maybeCheckSourceRepos()`：发现更新 → 一条 toast「有 N 个源订阅可更新…去 在线漫画 → ⋮ → 检查更新」 |
| `Pages.kt` | 更多组新增开关「启动时检查源订阅更新」 |

**刻意不自动应用**：改源规则 = 改变抓取行为，得用户自己拍板（与 ppcat/`ruleAuto` 的
"自动发现、手动确认"语义一致）。所以这里只**发现 + 提示**，绝不自动覆盖。

**验证**：
- 单测 `SourceRepoCheckTest` 9 项（限流窗口边界 / 强制 / 远端更高才算 / remote=0 不算）✓
  全量 **446 项全绿**。
- MuMu(16416)：书架工具栏第四颗罗盘按钮渲染 ✓，点击**进入 OnlineActivity**（`dumpsys` 确认前台
  是 `com.dsh.comic.OnlineActivity`）✓；设置更多组「启动时检查源订阅更新」开关渲染为开 ✓。

**没做的**（如实说明）：启动检查命中"真有新版本"那条分支需要**真实可用的源仓库**
（本机没订阅任何仓库），故由单测覆盖判定逻辑；网络调用与既有 `RepoClient.fetchMeta` 同一条路径。

---

### ✅ 已做：在线书更新检查（0.11.11）

**需求**：用户从在线源抓过章节的书，也能自动盯着有没有新章 —— 不用手动"追更"。

**与追更（[Follow]）的关系**：同一套机制、**两个名单**。追更管"我主动关注的书"，
这里管"我下载过章节的书"（下载过一次 = 在意这本书，自动登记）。刻意分成两个 worker /
两个通知频道 / 两个间隔，用户可以只留一个。

| 新增/改动 | 说明 |
|---|---|
| `OnlineBooks.kt`（新） | 登记册：`sourceId\|bookUrl` 为键，记 lastCount（基线）/cachedCount/lastCheckAt；ArrayWrite + `@Synchronized`（沿用 0.11.10 并发审计惯例）。`register()` 幂等，**只补标题/封面、抬 cachedCount，绝不覆盖 lastCount**（覆盖了会误报"更新了 N 章"） |
| `OnlineUpdateWorker.kt`（新） | 比对章节总数；单轮上限 + 最久没检查优先（`OnlineBooks.select`）；回写 `Prefs.onlineLastSummary`；独立通知频道 `online_updates` / id 1002 |
| `Prefs` | `online_update_enabled`（默认开）/`online_update_interval_hours`（默认 24）/`online_update_summary` |
| `OnlineActivity` | 批量下载完成后、单章抓取成功后 **自动 `OnlineBooks.register` + reschedule**（两处入口） |
| `Pages.kt` | 数据组新增「在线书更新」行：显示开关/上次摘要/名单数；对话框有 开关 / 间隔（6·12·24·48h）/ 立即检查 |
| `App.kt` | 启动时若开关开且名单非空 → 重排 |

**验证**：
- 单测 `OnlineBooksTest` 10 项（选谁跑 / 上限 / 间隔跳过 / 首次只记基线 / 变少不报负数）✓，全量 **437 项全绿**。
- MuMu(16416)：设置页「在线书更新 → 0 部 · 每 24 小时」渲染 ✓；点开对话框
  （标题「在线书更新（0 部）」+ 立即检查/间隔/检查：开）✓；顺手确认「版本」已显 0.11.11 ✓。

**没做的**（如实说明）：真机上"下载一章 → 自动登记 → 后台发现新章 → 弹通知"这条完整链路
需要**真实可用的源**（本机装的是测试替身，测试源没有真章节），故登记逻辑由集成路径 + 单测覆盖，
通知发射沿用与追更完全相同的 `NotificationCompat` 写法（追更那条链路此前已真机验证过）。

---

### ✅ 已做：三项新功能（缓存上限 / 保存这一页 / 同步冲突明细，0.11.11）

这一轮补了三件用户直接能摸到的功能，都是「纯逻辑 + UI」的分层写法（逻辑进 android-free
单文件 → 单测覆盖，UI 只做接线），并在 MuMu（127.0.0.1:16416，Android 12）上逐项验证。

| 功能 | 新增/改动 | 关键点 |
|---|---|---|
| **离线缓存上限 + 自动清理** | `CacheTrim.kt`(新) / `OfflineTrim.kt`(新) / `ComicCache.trimItems+applyTrim` / `Prefs` / `Pages.kt` | 纯函数 `plan(items, limitBytes, now, protect, graceMs)` 选「最久没打开」的副本删到限额以下；7 天宽限期；正在读的书保护；`applyTrim` 加 `@Synchronized`（沿用 0.11.10 的教训） |
| **保存这一页 / 跳到第 N 页** | `PageSave.kt`(新) / `ReaderActivity` / `ZoomImageView` / `PageAdapter` | Android 10+ 走 `MediaStore`（免权限），否则落 `APP_DIR`；文件名清洗非法字符、按总页数补零；长按出菜单 |
| **同步冲突明细** | `ProgressSync.Conflict`(新) / `SyncEngine.Result.conflicts+summary()` / `Pages.kt` | 合并时页码不同就记一条冲突（本地页/远端页/各自时间/谁赢）；结果写 `Prefs.syncLastSummary`，设置页那一行直接显示「已同步 N 本 · 冲突 M 处」 |

**为什么这么分层**：缓存清理的"删哪本"、页码文件的"叫什么名"、冲突的"谁赢"，都是**判断逻辑**，
容易写错又难在 UI 上回归——抽成纯函数后各写一组单测（`CacheTrimTest` 9 项、`PageSaveTest` 8 项、
`ProgressSyncTest` 冲突 5 项），跑起来毫秒级。

**验证情况（MuMu 127.0.0.1:16416，全部实测通过）**：
- **缓存上限**：手动构造一本 7.6MB 的离线副本 → 设上限 1.0MB → 该行显示「超出 6.3 MB」→
  点「清理超出的缓存」出确认框（"将删除 1 本最久没打开的离线副本，释放约 7.3 MB"）→
  取消保留 ✓、确认后 `BigBook.cbz` 消失、索引变空、UI 显示「0 本 · 0 B」 ✓；
  「超限时自动清理」开关落盘 `cache_auto_trim=true` ✓。验完还原为「不限 / 关」。
- **保存这一页**：长按出菜单「第 1 / 6 页 → 保存这一页 / 跳到第 N 页（共 6 页）」→
  「保存这一页」写出 `/sdcard/Pictures/喵阅/测试漫画N_1.jpg`（130454 字节） ✓。
- **跳到第 N 页**：输入「5」→ `last_page_<key>` 落盘为 `4`（0 基索引）= 精确到第 5 页 ✓。
- **同步冲突明细**：直接改 `comic_reader.xml` 注入 `sync_last_summary=已同步 3 本 · 冲突 1 处` +
  填上 WebDAV url/user 让 `SyncEngine.configured()` 为真 → 重启后设置页
  「跨设备进度同步」那一行显示「**已同步 3 本 · 冲突 1 处**」（而不是回退的「未配置」） ✓；
  点开同步对话框 UI 正常 ✓。验完清掉注入值，恢复「未配置」。

> **踩坑记录**：同步的 prefs 键名是 `sync_webdav_url` / `sync_webdav_user`
> （**不是** `sync_url` / `sync_user`）——第一次注入写错了键，UI 仍显示"未配置"，
> 对着 `Prefs.kt` 的 `K_SYNC_*` 常量才发现。另外 `run-as` 读不了 `/sdcard`
> （SELinux），要用 `cat /sdcard/x.xml | run-as ... sh -c 'cat > 目标'` 管道写。

---

### ✅ 已做：存储并发审计（0.11.10）

这一轮查的是**并发读改写**：几个存储保存时都是"读全量 → 改 → 整份写全量"，
而写者来自**后台 worker 与前台操作两边**。先把每个存储的写入口逐个核对锁覆盖：

| 存储 | 写入口 | 锁覆盖 | 结论 |
|---|---|---|---|
| `Follow` | add/remove/update/clear/save | 全部 `@Synchronized` | ✅ 本来安全 |
| `SourceStore` | save/add/remove/setEnabled/setEnabledMany/setLocked | 全部 `@Synchronized` | ✅ 本来安全 |
| `ShelfMeta` | save/setTags/renameCollection | 全部 `@Synchronized` | ✅ 本来安全 |
| **`ComicCache`** | 11 个（updateMeta/replaceIndex/relink/import/registerRemote/registerDir/importLocal/remove/clear/saveIndex/copy*） | **只有 `updateMeta` 有锁** | ❌ **BUG 34** |
| `Prefs` | 大量单键写 | 无（SharedPreferences 自身线程安全） | ✅ 可接受 |
| `FeedRepository`/`ArticleCache` | 每篇一个文件 | 无 | ✅ 无整份读改写 |

| # | 问题 | 后果 | 修法 |
|---|---|---|---|
| 34 | **`ComicCache` 的 11 个写入口里只有 1 个有锁** | 后台（下载逐章注册、刮削逐本更新、去重算指纹）与前台（导入/删除/清空）**交错时后写者整份覆盖先写者**：出现"刚导入的书不见了""删掉的书又回到索引里（记录在、文件没了）"，**且没有任何报错** | 给 9 个裸奔入口补上对象级 `@Synchronized`（与仓库既有惯例一致；可重入，`import → saveIndex` 嵌套安全） |

**证据**：

1. **确定性 JVM 对照实验**（`StoreConcurrencyTest`）：用同样的"读全量→改→写全量"写法跑 8 线程 × 200 次，
   不加锁时 1600 条只保住 **247 条**（丢 84.6%）；加互斥后 **1600 条一条不丢** ✓
   这个对照证明问题真实存在，而不是"跑一遍没出事"。
2. **设备端并发验证**：让**后台下载**（逐章写索引）与**前台连续导入 3 本本地漫画**同时进行 →
   最终索引 **5 条齐全**（2 章节 + 3 导入），且磁盘文件与索引**一一对应**（无孤儿文件、无缺文件）✓
   （注：这一条在修复前也有可能通过 —— 竞态是概率性的；所以它只是补充证据，主证据是第 1 条。）

> 顺带复核：`Prefs` 的 66 个写入都是单键写（SharedPreferences 自身线程安全），
> 不存在"整份读改写"，无需加锁。

---
### ✅ 已做：追更子系统审查（0.11.9）

换到还没碰过的模块：追更（后台调度 + 通知 + 用户数据）。三个问题都属于"**静默失效**"。

| # | 问题 | 后果 | 修法 |
|---|---|---|---|
| 31 | **Android 13+ 的 `POST_NOTIFICATIONS` 从不申请、也不检查**（清单里声明了） | 13+ 上没授权的通知会被**静默丢弃** → "追更"永远不提醒，用户只以为功能坏了。**本机是 Android 12，测不出来** | 新增 `NotifyGate`（纯逻辑：NONE/REQUEST/OPEN_SETTINGS 三分支）；订阅、点「立即检查」、打开追更页时检查并引导；`Prefs.notifyAsked` 记住"问过了"，避免第二次静默失败的申请 |
| 32 | 单轮检查**全部**追更条目（每条一次串行请求） | WorkManager 给单个 worker 的上限是 **10 分钟**：名单一大就被掐断，后面的书**永远不检查**，用户只看到"有的书会提醒、有的不会" | 新增 `FollowPlan`：**最久没检查的优先 + 单轮上限 25**（每部都会被轮到，不会饿死） |
| 33 | 「去设置」用 `ACTION_APP_NOTIFICATION_SETTINGS` | 实测 MuMu 的 Android 12 上这个 action **能解析却打不开**：点了没反应、也不报错 | 改用 `ACTION_APPLICATION_DETAILS_SETTINGS`（各家 ROM 都稳）——**多一次点击换"一定打得开"**；连它都打不开时给明确文案 |

顺带加了一条**可诊断日志**（`diag notify enabled=… sdk=… asked=…`）：以后用户报"追更从不提醒"，
一眼就能看出 App 认为通知是开还是关。

**验证情况（如实说明）**：
- 单测：`NotifyGate`（三个分支 + 提示文案）与 `FollowPlan`（轮转/上限/间隔）共 11 项 ✓
- 设备：通知状态日志正常打出 ✓；`APPLICATION_DETAILS_SETTINGS` 实测能打开应用详情页、
  而 `APP_NOTIFICATION_SETTINGS` 打不开（这正是 #33 的依据）✓
- **没能造出来的**：MuMu 的 Android 12 镜像不把 `appops set POST_NOTIFICATION deny` 反映到
  `areNotificationsEnabled()`（日志显示仍是 `enabled=true`），所以"通知被关"那条 UI 分支
  在模拟器上无法触发 → 该分支由单测覆盖，13+ 的 REQUEST 流程是标准 API 用法。

---
### ✅ 已做：规则能力探针 + JSON 递归路径（0.11.8）

上一轮的普查只能看"写法形状"，分辨不出**引擎到底吃不吃**（它把 `a@title` 也归进了"未归类"，
而实际是支持的）。这轮先补一个**能力探针**（`RuleCapabilityProbeTest`：把每种真实写法喂给求值器，打印结果），
再按**受影响源数**排序补缺口。

**探针结论（先纠正了上轮的误判）**：

| 写法 | 语料里出现 | 探针结论 |
|---|---|---|
| `a@href` / `a@title`（裸标签+属性） | **102 个源 / 207 处** | ✅ **本来就支持**（上轮普查分类太粗，误报成缺口） |
| `@css:.item` 前缀 | 13 个源 / 26 处 | ✅ 支持（`css:.item` 不带 `@` 才不支持，属正常） |
| `$.data` / `$.a.b` | 大量 | ✅ 支持 |
| **`$..data[*]`、`$.data.author..name`（递归下降 `..`）** | **43 个源 / 90 处** | ❌ **不支持** → 本轮修 |
| **`url@NoFetch`（修饰符）** | **11 个源 / 18 处** | ❌ 被当成 CSS 属性名 → 取到空 → 本轮修 |
| `@json:` / `@JSon:` 前缀 | 4 个源 / 16 处 | ❌ 不支持 → 本轮顺手修 |
| `@get:` / `@put:` 变量 | 30 个源 / 59 处 | ⛔ 需要变量存储，成本大，**暂不做**（已剥离不影响其它部分） |

| # | 问题 | 后果 | 修法 |
|---|---|---|---|
| 28 | **分析器只认 `$.` 开头的 JSON 路径** | `$..data[*]` 这类"从根递归下降"的写法会掉进 CSS 分支**静默取空**（43 个源） | 认 `$`、`$..`、`@json:`/`@JSon:`；`$..a` 保留递归语义 |
| 29 | **`..key` 递归下降不支持** | `$.data.author..name`（作者名埋在深层）取不到 → 书目信息空 | `RuleEvaluator` 新增 `jsonDeep`（深度优先找第一个同名字段） |
| 30 | **`url@NoFetch` 修饰符被当成属性名** | 该字段取到空 → 章节地址/书名没了（11 个源） | 解析前剥离取值无关的修饰符 |

**设备验证（假源，确定性）**：给假站加"深层嵌套"形态（`result.wrapper.items[0].meta.title`），
测试源用 `searchList=$..items[*]`、`name=..title`、`url=..link` → 设备上搜索出
「深层嵌套漫画 deep」✓ → 进详情 → 下载 2 章 **12 张图全部落齐** ✓；
假站日志显示取图 UA 是**默认移动端 Chrome**（不再是 `okhttp/4.x`，顺带复验了上一轮的修复）。

---
### ✅ 已做：源规则普查 + 取图请求头修复（0.11.7）

拿 484 个真实源当语料做了一次"写法普查"（新工具 `tools/source_rule_survey.py`，
不做网络请求，只看规则形状），又问出一个**影响面 38.8%** 的问题。

| # | 问题 | 后果 | 修法 |
|---|---|---|---|
| 26 | **取图请求不带源自己的 UA/请求头** | 搜索/详情一直带着源级头，取图却只用规则里的 `@Header:{...}` + Referer，而 OkHttp 默认 UA 是 `okhttp/4.x` —— 站点对图片单独校验时 403。**现象：源能搜到、目录也正常，但阅读/下载时图是空的**。快照里 **188/484（38.8%）** 的源带自定义 UA 或头 | 新增 `ImageHeaders.merge`（源级头 → 规则 `@Header` → 默认 Referer），两处取图都改用它；补 `ImageHeadersTest` 7 项 |
| 27 | 规则里写 `Referer: none`（真实源用它表示"不要带 Referer"）**不生效** | 默认 Referer 照样被补上，对"必须无 Referer"的站点等于必然失败 | `merge` 里记录被显式禁用的头，第 3 步不再补（顺带纠正了 `SourceEngine` 里那句写错的注释） |

**普查结果（484 个源）**：

| 分类 | 数量 | 说明 |
|---|---|---|
| ✔ JSON 列表 + 字段裸名 | **17（3.5%）** | 上一轮 BUG 25 修复救回的源（CCC追漫台、动漫屋、搜漫…） |
| 带自定义 UA / 请求头 | **188（38.8%）** | 本轮 BUG 26 影响的源（取图请求原来不带它们） |
| 用 `@js:` 规则 | 125（25.8%） | 依赖 Rhino（已装） |
| 没有搜索地址 | 9（1.9%） | 只能走「发现」 |
| 含未归类写法 | 13（2.7%） | 主要是 `a@title`/`img@alt` 这类"裸标签名 + 属性"，**记为已知缺口** |
| 列表与字段风格不一致 | 5（1.0%） | 多是 `|` 分支备选，未必坏 |
| 用 XPath | 4（0.8%） | 引擎支持子集 |

**设备验证（假源，确定性）**：让假站只接受 UA 含 `MiaoYueTest` 的取图请求（无 UA 实测 403），
源里配置该 UA → 下载 2 章 **12 张图全部成功**，假站日志显示
`img UA='MiaoYueTest/1.0' referer=…/chapter/1-2` ⇒ 源级 UA 确实到达了取图请求。

---
### ✅ 已做：本地假源测试台 + JSON 规则修复（0.11.6）

上一轮留了个尾巴："下载在退出界面后是否继续"没法验证（真实漫画站在模拟器上不稳定）。
这轮先把**测试台**搭起来，结果顺手又挖出一个**影响面更大**的 bug。

**测试台**（新文件）：
- `tools/fake_comic_site.py`：本地 HTTP 假漫画站，按 JSON 口径返回搜索/详情/章节/图片，
  每张图延迟可调（`--delay`，默认 0.3s）——专门用来"在下载中途制造事件"。
- `tools/local_test_source.json`：指向它的书源（字段规则**故意混用裸名与 `$.` 两种写法**，兼作回归样本）。
- 用法：`python tools/fake_comic_site.py --delay 2.0` + `adb reverse tcp:8077 tcp:8077` +
  把 JSON 注入设备 `files/sources.json`。

| # | 问题 | 后果 | 修法 |
|---|---|---|---|
| 25 | **JSON 源里的"裸字段名"规则读不出值**（legado 系源的标准写法，如 `ruleSearchName = name`） | 这类源**静默搜不到任何结果**：HTTP 200、返回的 JSON 完全正确、界面就是"没有结果"，用户只会以为"这个源坏了" | `RuleEvaluator`：节点是 Map/List 时，裸键按 JSON 属性读（CSS 选择器对 Map/List 本来就没意义，回退安全；HTML 侧行为不变），并补 `RuleJsonEvalTest` 6 项 |

**端到端验证（假源，确定性）**：
- 搜索 → 「1 条结果」→ 点开 → 详情显示 2 章 → 「下载全部（2）」
- 下载中途**连按返回退出界面**（`dumpsys` 确认前台已回到书架、`OnlineActivity` 已销毁）
- 等 25 秒不碰界面 → `files/comics/` 里 **12 张图（2 章 × 6 页）+ index.json 全部落齐**，
  抽查第 1 页是 480×720 的合法 JPEG ⇒ **BUG 23 的修复（下载不再随界面销毁被取消）成立**

> 这套台子以后可以直接复用：下载/重试/取消/断点/半成品清理都能确定性复现，
> 不用再赌真实站点通不通。

---
### ✅ 已做：Bug 猎杀第五波 —— 下载队列与后台任务（0.11.5）

| # | 问题 | 后果 | 修法 |
|---|---|---|---|
| 23 | **下载队列挂在 Activity 的 `lifecycleScope`** | 返回键退出书架 / 屏幕旋转销毁 Activity → **正在下载的章节一起被取消**，用户看到"我的下载怎么全变已取消了" | 抽出 `QueueScope`（进程级 `SupervisorJob` + IO），`attach(ctx)` 只记 appContext；三个调用点改用它 |
| 24 | 单页图片**没有大小上限** | 规则写错（指向视频/整包）会把几百 MB 吃进内存与磁盘 | `SourceEngine` 加 64 MB 上限，超了直接抛"疑似指向了非图片地址" |

顺带确认**不是** bug：`fetchChapter` 的失败/取消处理很干净（异常与 `CancellationException` 都会
`dir.deleteRecursively()`，半成品绝不进书架）、`Task` 的可变字段已经是 `@Volatile`、
`pump()` 不会重复启动同一任务。

设备验证：新作用域接线后，书架 → 缓存页 → 「下载队列」弹窗正常显示"空闲"，无崩溃。

> ⏭ **后续项（还没做）**：完整验证"下载在退出界面后仍继续"需要一个**能跑的下载源**。
> 计划已经想好：写 `tools/fake_comic_site.py`（本地 HTTP，按规则口径返回搜索/详情/章节/图片，
> 图片故意慢 200ms），再写一份指向 `http://127.0.0.1:8099` 的测试源注入 `files/sources.json`，
> 用 `adb reverse` 让模拟器访问 —— 这样下载/重试/取消/断点这些路径都能确定性复现。

---
### ✅ 已做：Bug 猎杀第四波 —— 删除决策与进度迁移（0.11.4）

这一轮专挑"**做了删除/覆盖决定**"的代码 —— 这类地方错了不是崩，而是**数据没了**。

| # | 问题 | 后果 | 修法 |
|---|---|---|---|
| 19 | 重复书对话框里给"⚠ 页数差很多"的组**标了警告，一键"删除重复"却把它们一起删** | 首图指纹会把共用封面/扉页的**不同书**判成一对；删掉的是应用私有目录里的**离线副本**，原来源不在线（网盘/授权被回收）就是**永久丢失** | 改成**逐组勾选**的多选对话框；默认只勾选"页数接近"的，且 `deleteDuplicates` **只删高置信度的那些**，低置信度的明确告知"不会删" |
| 20 | 换源时若新旧位置**都有阅读进度**，`mergeProgress` 只对齐时间戳、不比对页码 | 用户换源后打开新位置的书会**回到更早的一页**（"换源"的意义就没了） | 抽出 `ProgressMerge.decide`（时间新的赢、时间相同取更远的页，与跨设备同步同一套规则），两边都写成同一个值 |
| 21 | `pageCountGap` 用整数除法截断 | `26/126 = 20.6%` 被截断成 20 → 判成"页数接近"→ **少问用户一次**（危险方向） | 改整数乘法精确比较，并用单测钉住 125/126 的边界 |
| 22 | 换源按标题匹配时 `putIfAbsent` **只取第一个**同名文件 | 不同子目录的 `vol01.cbz` 有多个时，可能把进度**接到另一本书**上 | 保留全部候选，取**体积最接近**的那个 |

设备验证（第二台 MuMu）：导入两本"同首图不同文件名"的书 → 点「查找重复书」→
弹「发现 1 组重复（默认只勾选页数接近的）」并**默认勾选**该组 → 点「先留着」后两本仍在 ✓。
`Prefs.mergeProgress` 与 `Dedup` 新增/补齐单测（`ProgressMergeTest` 8 项、`DedupTest` 10 项）。

顺带确认**不是** bug：皮皮喵的「导入后清理源缓存」（`cleanSources`）守卫很严 ——
只有"已导入且页数对得上"的章节目录才会删，清空离线副本后 manifest 也没了、更不会误删源文件。

---
### ✅ 已做：Bug 猎杀第三波 —— 清理动作、内存压力、生命周期（0.11.3）

这一轮专查"**看起来像信息行、点下去却会删东西**"的地方，以及生命周期边界。

| # | 问题 | 后果 | 修法 |
|---|---|---|---|
| 14 | 「已下载到本地 N 本」点一下**直接清空全部离线副本**，没有确认 | 离线副本可能正是唯一能读的形态（源在网盘/授权被回收）→ 误触即失 | 加确认框（含本数与体积），实测取消后副本仍在 |
| 15 | 自动清理写的是「超过 N 天」，实现却**删光所有封面** | 整个书架封面重新解码（慢、耗电）；源不在线时封面直接消失 | 新增 `CoverLoader.deleteOlderThan(days)`，按 mtime 只删旧的 |
| 16 | 「清除全部阅读进度」两处都是**一击即清** | 所有书的阅读位置归零，属用户数据 | 加确认（显示将清掉几本） |
| 17 | 订阅源/正文/封面缓存、以及「缓存全部订阅的正文」也都没确认 | 误触白等；批量缓存还可能偷偷跑掉大量流量 | 统一加确认（`confirmClear` 辅助），批量下载提示建议 Wi-Fi |
| 18 | **全 App 没有 `onTrimMemory`** | 切后台/内存吃紧时，几十 MB 已解码位图仍占着 → 更容易被系统回收（回来还要重解码，双输） | `App.onTrimMemory` 放掉封面内存缓存；`ReaderActivity.onTrimMemory` 放掉页面缓存 |

顺带确认了两处**不是** bug（原本怀疑）：阅读统计的计时（每 tick 检查 RESUMED、dayKey 逐次算，
跨零点正确）与 `Prefs.setReaderScope(null)` 的还原（`onDestroy` 里有，且阅读器之外没人读这些设置）。

设备验证（第二台 MuMu 实例）：点击「已下载到本地 1 本 · 55 KB」→ 弹
「清空离线副本？将删除 1 本离线副本（55 KB）…」→ 取消后 `files/comics/` 里副本仍在 ✓；
「清除全部阅读进度」同样弹确认并显示将清掉几本 ✓。

---
### ✅ 已做：Bug 猎杀第二波 —— 数据安全与外部输入（0.11.2）

第二轮审查换了方向：**吃外部数据的地方**（网盘快照、备份文件、别的 App 传来的文件）与**写用户数据的地方**。

| # | 问题 | 后果 | 修法 |
|---|---|---|---|
| 8 | `ShelfMeta`/`ComicCache`/`Follow`/`SourceStore` 等**直接 `writeText`** | 写到一半被杀进程 → JSON 截断 → **用户建的合集/标签/显示标题全丢** | 新增 `AtomicWrite`（临时文件 + rename），全部改成原子写 |
| 9 | 同步的远端快照**不校验 `page`** | 坏数据让书架显示"上次读到 **第 -4 页**" | `decode` 里夹到 `0..100万`，写盘前再夹一次 |
| 10 | 同步的 `at` 是**未来时间戳**时永远赢 | 一台设备时钟错乱 → **其它设备的真实进度再也合不进来** | `merge` 忽略"未来超过 15 分钟"的条目并计数 |
| 11 | 备份恢复把**整个文件读进内存** | 用户挑错文件（视频/大图）→ OOM | `Backup.readBackupText` 带 64 MB 上限 + 明确提示 |
| 12 | 备份恢复用 `apply()` 异步写几千个键 | 恢复完立刻杀进程 = **恢复了一半** | 改 `commit()`（同步） |
| 13 | VIEW 导入的漫画 `pageCount` 恒为 0 | 索引里永久 0 页：书架显示不准、"继续阅读"没有总数、**跨设备同步的 total 也是 0** | 复制完成后打开副本数一次页数 |

新增单测 346 项（本轮 +20）：`AtomicWriteTest`（含**并发写不产生混合内容**）、`BackupReadTest`、
`ProgressSyncTest` 补 5 项（负数页/超大页/超长标题/未来时间戳/时钟偏差容忍）。

设备验证：在**另一台全新的 MuMu 实例**（`127.0.0.1:16416`，三星 S24 模拟、720×1280、89 GB 空闲）上
装 0.11.1 跑了一遍全流程：引导页正常 → 导入 → 索引 JSON 合法且**零 `.tmp` 残留** →
条漫自动切换只写 `bk_<key>_*`（全局 `continuous` 键**根本不存在**）→ 页数记为 4（修好了）。

#

### MuMu 多开用法（下次直接用）

```powershell
& 'C:\Program Files\Netease\MuMu Player 12\nx_main\MuMuManager.exe' info -v all   # 看实例与 adb 端口
adb connect 127.0.0.1:16416     # 实例 1（实例 0 是 16384）
```
主实例被占着（打游戏）时，用第二个实例测，互不打扰。

---
### ✅ 已做：Bug 猎杀（2026-10-10，0.11.1）

对上几轮新写的代码做了一轮针对性审查（**静态审查 → 单测 → 设备验证**），找出并修掉 7 个问题：

| # | 问题 | 后果 | 修法 |
|---|---|---|---|
| 1 | 切「翻页/连续」「单页/双页」时没停自动滚动 | 继续给一个**不可见**的列表发滚动指令，白耗电、状态错乱 | 两个按钮里先 `stopAutoScroll` |
| 2 | 自动滚动重新开始时 `lastMs` 没重置 | 第一帧把"暂停的这段时间"也算进去 → 画面**猛跳一大段** | 启动时清零，首帧按一个 tick 计 |
| 3 | 长条页占位高度按**整屏宽**算 | 双页连续模式下每项只有半屏宽 → 高度**翻倍**，画面被拉伸 | 宿主传入"几列"，按 `宽度/列数` 算 |
| 4 | 自动识别条漫写的是**全局**模式 | 打开一本条漫后，**其它页漫也会变成连续滚动** | 改为写**本书覆盖**（`bk_<key>_*`），用户可见可关 |
| 5 | 页尺寸缓存用了 `HashMap` | 后台协程写、主线程读 → 可能 CME 甚至扩容死循环 | 换 `ConcurrentHashMap` |
| 6 | 文件夹类型读页尺寸时整页读进来再截断 | 为读 16KB 头部把几 MB 页面全读一遍 | 只读流的前 16KB |
| 7 | 切回翻页模式时不清页内比例 | 之后再切回连续滚动会莫名落在**页中间** | 非连续模式下清掉比例 |

其中 **#3 的第一次修法还是错的**：我先用 `itemView.parent` 的宽度算，
但**首次 bind 时 ViewHolder 还没挂到 RecyclerView 上**（parent 为 null），
只能退回整屏宽 → bug 依然存在。改成由宿主直接告知列数才可靠。

设备验证（模拟器）：
- 打开条漫 → 全局 `continuous=false` 不变、`bk_<key>_cont=true` + `override_enabled=true`，
  阅读器实际进入「适宽」✓
- 再打开一本页漫 → 产生**零个** `bk_` 键，按钮显示「翻页 / 整页」= 全局模式，未被带偏 ✓

---
### ✅ 已做：条漫三件套补齐（0.11.0）

上一轮把长条页撑开了，但立刻暴露出三个"配套没跟上"的问题，这一轮补齐：

1. **页内进度**（`PageProgress.kt`）：一页 800×6000 等于 8 屏，原来只记页号 ——
   读到一半退出会**回到页首**。现在存「页号 + 页内**比例**」（比例跨分辨率/跨设备都成立），
   恢复时按像素偏移定位。
   ⚠ 关键：定位必须在**页尺寸预热之后**再做一次，否则 item 高度只能退回"一屏"，
   算出来的偏移小一个数量级（实测 0.62 的进度只跳了 360px 而不是 5952px）。
2. **自动滚动**（`AutoScroll.kt`）：底部栏新增「自动」按钮，档位在设置里（关闭/很慢~很快）。
   按**实际耗时**计算位移（掉帧也不会忽快忽慢），手指一碰即暂停，到底自动停。
3. **裁边分模式**（`BorderCrop.Axes` + `CropSampling.kt`）：长条页**只裁左右**——
   缩略图映射回原图时纵向误差会被放大，上下裁错一点就是画面。
   同时发现一个更隐蔽的问题：**长条页按"最长边缩到 256"会让缩略图只有 34px 宽**，
   左右留白不足 1 个像素、列检测直接失效 → 改成**按宽度缩**（800×6000 → 256×1920），
   左右留白才有 3 个像素可判。

实测（模拟器，条漫样本 800×6000）：
- 页内进度：设 0.5 → 打开后落在 `PAGE 1 y=3200`；设 0.62 → `PAGE 1 y=4000` ✓
- 自动滚动：5 秒内内容下移，按钮变「暂停」，点屏幕即暂停 ✓
- 裁边日志：`thumb=256x1920 rect=3,0 250x1920` —— 左右各裁 3 缩略图像素（≈9.4 真实像素，
  正是那 10px 白边），**top=0 证明没裁上下**；截图里左右白边消失、上下保留 ✓

单测 320 → **326 项**（新增 页内进度 7 / 自动滚动 7 / 裁边方向 2 / 缩略图缩放 6）。

---
### ✅ 已做：条漫体验（无缝长条 + 自动识别，0.10.0）

调研里"条漫最高频的两个问题"其实是同一件事的两面：**连续模式一直是「一屏一页」**，
长条页只显示屏幕那一段，图片加载完还会跳。这一轮把它做成了真正的条漫滚动：

- **不解码拿页尺寸**（`ImageSize.kt`）：JPEG（含渐进/EXIF）/PNG/GIF/WebP(VP8/VP8L/VP8X)/BMP；
  `ZipArchive.readHead` 只解压到够用为止，`ComicSession.pageSize` 带缓存。
- **占位防抖**（`PageSizing.kt`）：连续+适宽时，长条页（高宽比 ≥2.2）按「宽度 × 高宽比」
  把 item 撑到整页高 —— **解码前就定好**，图片到达时布局不再跳；普通页仍是一屏一项（页漫手感不变）。
- **自动识别**（`WebtoonDetector.kt` + `WebtoonAuto.kt`）：抽样前 5 页取**中位数**高宽比判定，
  样本不足不下结论；满足"开关打开 + 本书无覆盖 + 没自动切过"才切到连续+适宽，并提示一次。
  设置里给了「自动识别条漫」开关。

实测（模拟器 + 自造样本）：条漫 800×6000 → `wantH=9600`、按全宽绘制、向下滚 800px **仍在同一页**
（截图 `shots/91/92`）；页漫 1400×2000 → `wantH=-1`（一屏一项）、**没有**被自动切换。

---
### ✅ 已做：真机验证（2026-10-10，华为 JLN-AL00）

#

### 大图内存（真机数据，heap growth limit **384 MB**）

| 场景 | 结果 |
|---|---|
| 8000×12000 扫描页 · 默认档 | native 80 MB / PSS 172 MB |
| 8000×12000 扫描页 · **原图档** | native **36 MB** / PSS 116 MB，日志 `大图降级解码 sample=4 ≈22MB` |

修复前这个档位要解出 **384 MB** —— 正好等于这台机器的堆增长上限，几乎必被 LMK 杀掉。
现在真机上稳定在 36 MB。压测素材已清理，书架恢复到测试前的 43 本，`sources.json` md5 未变。

#

### ⚠ 华为 EMUI 上做自动化验证的三个坑（都实际卡过）

1. **`input swipe` 被禁**：报 `Injecting to another application requires INJECT_EVENTS permission`
   → 只能 `input tap`；需要滚动/长列表的验证在华为上做不了（`input roll` 也不行）。
2. **应用日志缓冲只有 256 KiB**：机器日志噪声极大，App 的日志几秒就被挤掉，看起来像"没打日志"。
   解决：`adb shell logcat -G 8M` 把环形缓冲调大，再 `logcat -c` + 复现。
3. **外部改 SharedPreferences 在这台机器上不生效**（本次最大的时间坑）：
   用 `run-as` 把配置写进 `shared_prefs/comic_reader.xml`，App 冷启动后读到的仍是旧值
   （用"文件探针"证明：`dataDir`、`spFile`、`spKeys=55` 都对，就是那个键读出空串）。
   结论：**这台设备上"注入 prefs"这条验证路径不可靠**，要验证"配置类"功能必须走 App 自己的 UI。

> 由此也修正了上一轮的一个错误结论：模拟器上"预置同步配置读不到、以为是对话框把空值写回去了" ——
> 真正的原因是 `tools/set_pref.py` 只匹配自闭合标签，而 **Android 写空串用的是
> `<string name="k"></string>` 这种开闭形态**，于是脚本没替换、而是**追加了重复键**。
> 脚本已修（两种形态都匹配 + 清理重复键）。

#

### 状态

- 手机：0.9.0，书架 43 本，`sources.json` md5 `6d331ddc8e45ea77d2c2e3743bcbde41` 未变
- 跨设备同步与凭据加密：**端到端已在模拟器验证**（上传/合并双向/换机守卫/明文迁移）；
  手机上的"配置"环节需要用户在 App 设置里手动填一次（外部注入不可靠，见上）

---
### ✅ 已做：凭据加密（2026-10-10，0.9.0）

WebDAV 密码原先**明文**存在 `shared_prefs/comic_reader.xml`。三条真实泄露路径：

1. **系统云备份**：manifest 里 `allowBackup="true"` → 换机恢复 / `adb backup` 会把明文带走；
2. **我们自己的「整库备份」**：`Backup.exportJson` 是把 SharedPreferences **整个导出**成 JSON 的，
   用户很可能把备份丢网盘或发给自己 —— 密码就跟着跑了；
3. **root / 开过 USB 调试的手机**：应用私有目录里的 XML 明文可读。

修法（`SecretStore.kt`）：

- Android Keystore 生成**不可导出**的 AES 密钥，AES-GCM 加密（随机 IV，`setUserAuthenticationRequired(false)`
  因为启动时会静默同步，不能弹指纹）；
- `SecretEnvelope` 定义**三态**存储格式：`enc:v1:<hex>` / `plain:<明文>`（API<23 无 Keystore 时退化）/
  无前缀（迁移前的旧明文）。分不清这三态就会出现"把密文当明文再加密一遍"的事故；
- `Prefs.syncPass` 读取时**自动迁移**：老用户什么都不用做；
- **换设备后必然解不开**（Keystore 密钥设备绑定）—— 这时 `syncPass` 返回空、
  `Prefs.syncPassUnreadable` 为真、同步引擎给出**明确提示**（而不是让它去报 401 说是"地址不可写"）；
- 于是**备份文件里只有密文**，换台手机解不开 —— 这正是想要的效果：凭据不跟着备份跑。

单测：`SecretEnvelopeTest` 7 项（十六进制往返、三态识别、坏数据必须抛而不是返回垃圾、前缀不能撞车）。
⚠ **设备验证待补**：Keystore 加解密与迁移路径需要真机/模拟器（当时 MuMu 未运行、手机未连接）。

---
### ✅ 已做：提交前门禁 + 大图内存压测（2026-10-10，0.9.0）

#

### 提交前门禁

项目原本**不是 git 仓库**——237 项单测只有"有人记得跑"时才起作用。现在：

- `git init` + `core.hooksPath=.githooks`，`.githooks/pre-commit` → `scripts/gate.ps1`；
- 门禁做**编译 + 全量单测**（`-Full` 才额外构建 APK）；
- 用 Gradle **守护进程**（不加 `--no-daemon`）：热态 **2~6 秒**跑完 237 项；
- **只改文档/资源时自动跳过**（改错别字不该等十几秒）；
- 绕过方式：`git commit --no-verify` 或 `SKIP_GATE=1`。
- 根目录 ~120 张历史验证截图已归拢进 `docs/screenshots/`，并 gitignore 掉根目录图片。

三条路径都实测过：改代码 → 跑检查；改 md → 跳过；**故意写坏一条断言 → 提交被拒**（exit=1，
并指出是哪条测试、日志在哪）。

#

### 大图内存压测（真机实测数据驱动）

在模拟器（512 MB 堆）上用 8000×12000 的扫描页实测：

| 档位 | 修复前 native heap | 修复后 | 说明 |
|---|---|---|---|
| 省流量 1× | 41 MB | 不变 | 目标尺寸小，本来就没事 |
| 高清 3× | 140 MB | 70 MB | 原来解出 4000×6000 |
| **原图 100×** | **414 MB**（PSS 458 MB） | **65 MB** | 原来解出 8000×12000×4B = 384 MB |

根因：`inSampleSize` 只盯着"别低于屏幕预算"，而这个预算**用户可调**——「原图」档把它设成 100×屏幕，
于是内存没有任何刹车。修复（`DecodeSizing.kt`）：

1. 先按原规则满足屏幕预算（**普通页行为完全不变**，实测无降级日志）；
2. 再加一道**单页内存上限** = 堆的 1/8（夹在 16~64 MB）：超了就继续减半。
   取 1/8 而不是 1/4：阅读器同时要放当前页 + 预取页 + 裁边副本。
3. `PageLoader.prefetch` 在缓存占用 >60% 时跳过——预取只是顺带优化，不该导致 OOM。

---
### ✅ 已做：P2-⑯ 跨设备进度同步（2026-10-10，0.9.0）

> 起因：用户「用 3 台手机看」，进度不同步就没法接续。

#

### 为什么用「你自己的 WebDAV」而不是做云

项目定位是本地优先、无账号。所以同步落在一个**用户自己的网盘**上：坚果云 / Nextcloud / NAS / alist
都提供 WebDAV，App 只做三件事——**PROPFIND 列目录 / GET 读 / PUT 写**。
地址、账号、密码只存本机 SharedPreferences，**不经过任何我们的服务器**。

#

### 协议与合并策略（都抽成纯函数 + 单测）

- **每台设备写自己那一份** `progress-<deviceId>.json`，不共写同一个文件 → 免掉锁与覆盖冲突；
- 同步顺序是**先上传再拉取**：先把自己的最新进度推上去，再合并别人的，
  避免刚读的进度被云端旧值盖掉；
- 合并规则：**每本书按「最后阅读时间」取新**（latest-wins）。
  ⚠ 绝不能拿**页码大小**比——在一台手机上往回翻两页，页码变小但时间更新，那是有效状态。
- 顺带修了一个语义问题：`opened_at_`（"最后阅读时间"）原来只在**打开书**时写，
  翻页不更新 → "在 A 机读到 50 页"会被"在 B 机刚打开"比下去。现在**每次翻页都刷新**。

#

### 验收（本地起了一个最小 WebDAV 服务，`tools/dav_server.py`，adb reverse 给模拟器用）

| 场景 | 期望 | 实测 |
|---|---|---|
| 首次同步 | 上传本机 10 条进度 | ✅ PUT `progress-*.json`（969 B）落地 |
| **远端更新**（模拟第二台手机写入 page=7 且时间更新） | 采纳远端 | ✅ 本机变成 7 页，且只有远端读过的那本也**新增**进来（第 3 页） |
| **本机更新**（page=10 且时间更新） | 保留本机并推上去 | ✅ 本机保持 10 页，**云端文件也被更新为 10 页**（另两台就能拿到） |
| 两端时间戳相同 | 保留本机（不抖动） | ✅ 合并写回 0 条 |

单测 22 项：`ProgressSyncTest`（合并策略 11 项）+ `WebDavTest`（响应解析 11 项，
覆盖命名空间前缀/URL 编码/中文文件名/地址拼接）。

---
### ✅ 已做：P1 全部六项（2026-10-10，0.7.0）

> 来源：对比报告的 P1 清单（第 9 条体检已在 P0 阶段完成）。**199 项单测全绿**，逐项在模拟器集成验证。

#

### ⑫ 书架搜索 + 合集/标签分组

- **搜索**：按书名 / 路径 / 标签 / 合集名匹配，空格分隔多关键词（全部命中才算），
  搜到后在标题栏追加「· 搜「xxx」」。
  ⚠ 搜索框**默认收起**、点 🔍 才展开：常驻会把**矮屏/横屏**的书架区挤到只剩百来像素
  （实测 1280×720 上就是这个后果），这是布局上的硬约束。
- **合集**：`ShelfMeta`（`files/shelf_meta.json`）存每本书的合集与标签。
  **为什么单独存文件而不是塞进缓存索引**：书架上的书大多来自扫描、根本没有离线副本，
  合集要能标在这些书上；而且清缓存不该把用户的分组一起清掉——两者生命周期不同。
  入口放在**多选的「合集」按钮**（合集天然是批量操作），筛选行有合集时才显示。
- 单测：`ShelfMetaCodecTest` 7 项（坏 JSON / 脏值 / 中文与特殊字符 / 空记录丢弃）。

#

### ⑬ 重复书检测（首图感知哈希）

- `PerceptualHash`：纯整数 dHash（9×8 缩略 → 64 位差分），13 项单测；
  `Dedup`：位图 → 灰度 → 哈希，`0L` 约定为「无效」（退化输入与纯色页都会得到 0，
  拿它比较会让所有空白页互相配对）。
- 入口：设置 → 数据 → 「查找重复书」，扫描后按组列出，可一键「删除重复（各留最早一本）」。
- ⚠ **已知局限（已用 UI 兜住）**：首图相同不等于同一本书——
  出版社通用封面、样张、甚至我的合成测试图都会撞。所以对话框把**页数**一并列出，
  页数差 >20% 的标「⚠ 页数差很多」，并且**必须用户手动确认**才删。
  实测就命中了这样一对（封面差异 0、12 页 vs 24 页）——提示语正好发挥作用。

#

### ⑭ ComicInfo.xml 读写

- `ComicInfo` + `ComicInfoFile.parse/toXml`（jsoup XML 模式，19 项单测：BOM/CRLF/命名空间/
  大小写/非数字/转义/往返）。
- **读**：导入任何一本书时自动读包内（或文件夹内）的 `ComicInfo.xml`，
  把作者/系列写进缓存索引（`ComicCache.Entry.author/series`）。
- **写**：`ComicMeta.writeComicInfo` 优先写回**用户原目录**（这样 Komga/Kavita 也能读到），
  原目录只读时退到离线副本旁边。

#

### ⑮ 书籍级设置覆盖

- 动机：一部条漫 + 一部页漫混着看时，「全局一套设置」必然有一边难受。
- 实现：`Prefs.setReaderScope(comicKey)` + `bk_<key>_<name>` 键。
  打开覆盖时**把当前全局值复制一份**进本书作用域（用户是从「现在的样子」开始调，不是从默认值）；
  关闭时把本书的键清干净，不留「看不见的旧值」。
  受覆盖的项：适配/方向/模式/双页/纵切/裁边/宽页拆分/点击区/调光/墨屏/分辨率/双页封面/灰度。
- 作用域是**进程级静态字段**（阅读器同一时刻只开一本），避免把 scope 参数一路透传到
  `ReaderSettings`/`PageAdapter`；`onDestroy` 里还原为 null，否则会污染下一本。

#

### ⑪ 全局下载队列

- `DownloadQueue`：跨书排队 + **同源串行、跨源并行**（复用 `KeyedLimiter`，防封策略不变）；
  支持取消单个/全部、失败重试、清理已完成。
- 详情页的「下载全部/下载未读」改为**入队**（退出页面继续跑），缓存页多了「下载队列」入口
  显示「进行 N · 排队 M · 失败 K」。
- 单测：`DownloadQueueTest` 8 项（入队计数/同源同章去重/不同源同 url 不算重复/
  取消/清理/全取消/计数/文案非空）。

#

### ⑩ 追更（后台检查新章）

- 依赖：`androidx.work:work-runtime-ktx:2.9.0`（Android 唯一被系统认可的后台调度）。
- `Follow`（`follows.json`）存追更名单 + 上次章节数；`UpdateWorker` 按间隔比对章节数，
  **只报增量**，有新章才发通知（通知渠道 `follow_updates`）。
- 设置：间隔 6/12/24/48 小时、仅 Wi-Fi、立即检查；详情页也有「追更」开关。
- **低频是刻意的**：目标站按 IP 限速，追更没必要高频打扰源站（也降低被封概率）。
- `POST_NOTIFICATIONS` 已加；`App.onCreate` 里按当前偏好重排一次（幂等）。

---
### ✅ 已做：剩余 P0 + 阅读体验专项（2026-10-09 深夜，0.6.0）

> 阅读体验的用户声音与出处见 [`docs/research/04-阅读体验-用户之声.md`](docs/research/04-阅读体验-用户之声.md)。

#

### ① 点击翻页区预设 + 反转（用户调研里痛感最高、成本最低的一条）

- 六档预设（与 `ReaderActivity.onPageTap` 的 when 分支一一对应）：
  `默认（左中右三分区）/ L 形（下半屏翻页）/ Kindle 式（外侧 15%）/ 仅边缘（12%，中间不弹栏）/ 左右各半 / 关闭`；
  另有**左右反转 / 上下反转**。
- 依据：[venera#743](https://github.com/venera-app/venera/issues/743)
  「左手握持时手指勾不到右半区翻下一页」、[Mihon#527](https://github.com/mihonapp/mihon/issues/527)。
- 注意：右→左阅读时「左侧 = 下一页」，代码里用 `forwardLeft` 统一，避免各预设各写一遍方向判断。

#

### ② 夜间调光 + 墨水屏（残影 / 单色）

- **夜间调光**：一层黑色遮罩（20/35/50/65/80%），**只压 App 画面、不动系统亮度**，退出自动恢复。
- **墨水屏刷新**：每 1/3/5/10 页做一次「黑→白」全屏闪，清电纸书残影。
- **墨水屏单色**：`ColorMatrix.setSaturation(0)` 灰度渲染（挂在 `ZoomImageView` 的绘制 Paint 上）。
- 依据：[venera#834](https://github.com/venera-app/venera/issues/834)「残影逐渐累积」、
  Mihon #1747（单色主题）/ #585（闪黑）、r/ereader 的 overlay 实测（黑白电纸书有效、彩墨几乎无效）。

#

### ③ 阅读统计

- 今日 / 近 7 天 / 累计（时长 + 页数）+ 最近 7 天明细；**只在 Activity RESUMED 时计时**（切后台不计），
  数据全在本地 SharedPreferences，不上传。
- 依据：PicaComic#709「希望更直观显示上次看的是哪一话」。

#

### ④ 书源导出 / 分享 / 锁定

- 长按源行 → `锁定（防误删）/ 复制这个源到剪贴板 / 分享这个源 / 导出全部 N 个源…`；
  锁定的源在标题前显示 🔒，删除时被拦下。
- **合规**：导出的只是**用户自己设备上的源**；App 不做源商店、不托管、不代发。

#

### ⑤ 整库备份 / 恢复（`Backup.kt`）

- 备份内容：**阅读进度 + 全部偏好 + 书源 + 订阅表 + 离线副本索引**（不含漫画本体），一个 JSON。
- 恢复：书源与偏好覆盖写回；离线索引**只恢复文件还在的条目**；RSS 已读标记等 StringSet 也在。
- ⚠ 两个真 bug，都是靠「跑一轮真实往返」抓到的（见坑 18/19）：
  1. 偏好值的 JSON 编解码**丢了浮点**（org.json 把小数字面量解析成 `BigDecimal`）→ 改成**带类型标记**编码；
  2. 恢复时嵌套的 `rules` 还是 `JSONObject`，`ComicSource.fromJson` 只认 `Map` →
     **483 个源的规则全被静默丢掉**（sources.json 从 5.2 MB 缩成 114 KB）。

#

### ⑥ 阅读体验调研驱动的两条小改进

- **原图分辨率档**：`inSampleSize` 恒为 1（依据 PicaComic#646「导入本地漫画画质变低」）。
- **双页「封面独占一页」**：`GridLayoutManager.SpanSizeLookup` 让第 0 页占满整行，
  后面才两两成对（依据 PicaComic#304、venera#647 的「双页错位」）。

#

### ⑦ 宽页拆分（双页扫描图拆左右）—— 用「切段」实现，不碰 adapter 索引

原计划是「虚拟页映射」（`itemCount` = Σ槽位），但那要改 `PageAdapter`/`ReaderActivity`/`PageLoader`
三处，还得提前扫全书画幅，**回归风险最高**。实际做法改成复用已有的**纵切段位机制**：

- `PageSlicing`（纯逻辑，可单测）：`isWidePage(w,h,enabled)`（宽高比 ≥1.25）、`segments()`、
  `drawSegment()`（右→左阅读时先画右半）。
- `ZoomImageView`：把原来的「纵切」扩成**双轴**——`resetToFit()` 按轴算 `segW/segH` 与对齐偏移，
  `onDraw()` **裁剪到当前段**。
  ⚠ 裁剪是必需的：不裁的话，缩放比例由「另一边」决定时相邻段会渗进画面（宽页尤其明显，实测踩到）。
- 翻页链完全复用：点一下先消耗段位（还在本页），段位用尽才真的翻页。

验收（模拟器，1600×900 双页扫描图 + 一页竖版）：
起点显示**左半**（1/2）→ 点右侧变**右半**（仍 1/2）→ 再点才到第 2 页（2/2）。

#

### ⑧ 顺手修掉的点击方向 bug

重构点击区时把左右两侧的动作**写反了**（左→右阅读时，左侧本该「上一页」却成了「下一页」）。
现在映射抽到 `TapZones.resolve()`，用 11 项单测把「6 种预设 × 左右方向 × 上下/左右反转」全钉住。

---

### ✅ 已做：对比报告里的四项 P0（2026-10-09 晚，0.5.0）

> 来源：[`docs/功能对比与改进建议-20261009.md`](docs/功能对比与改进建议-20261009.md) 的路线图。

#

### ① 章节批量下载：单源串行、跨源并行（防封）

- 新增 `KeyedLimiter.kt`：**同一个 key 串行、不同 key 最多并行 N 个**（先取 key 锁再取全局许可，
  顺序固定不会死锁）。下载用它把「同一本书的多个章节」串起来 —— 目标站几乎都按 IP 限速/封禁，
  **同源并发抓章是最容易被封的行为**；Mihon 的工程决策也是「单源禁止并发 + 最多 5 源并行」。
- 为什么要抽成类：以后加「多书同时下载」时，跨源并行直接复用同一个 limiter。
- 验收：`KeyedLimiterTest` 4 项（同 key 峰值并发必须 = 1、不同 key 能并行且不超上限、
  异常不会卡死 key、跟踪的 key 数正确）。

#

### ② 发现页浏览（引擎早有，UI 一直没接）

- `SourceEngine.exploreEntries()/hasExplore()/explore()` 包装引擎能力；
- `OnlineActivity` 新增 `Mode.EXPLORE`：源行上多一个「**浏览**」按钮（**只有配了
  `findUrl`/`exploreUrl` 的源才显示**）→ 分类入口列表（`名称::url`）→ 封面墙 → **加载下一页**。
- ⚠ 两个真实世界的坑，都处理了：
  1. **`{{page}}` 模板源没有「最后一页」信号** → 翻到空页即认定到底；
  2. 下一页 404/取不到时**不要弹错误**，按「到底了」处理（源站经常就是没有第 N 页）；
  3. 返回键：详情页要知道自己是从搜索结果还是从发现页进来的（`detailFromExplore`），否则会串页。

#

### ③ 源体检升级为三档探针（生态里没有的东西）

- `SourceEngine.probe(src, keyword, quick)`：
  **①搜索命中 → ②详情/目录解析 → ③取图规则给出图片地址 → ③b 真实取回第一张图**。
  最后一档专治防盗链/Referer/Cookie 问题——「能搜到」和「能读到图」是两回事。
- 体检菜单给了**深度/快速**两档（深度每源多 3~4 个请求，流量换准确度），
  结果写回源（`healthScore/healthTotal/healthCheckedAt`），源行显示「**可用 N/3**」；
  **只有 0 分的源会被自动禁用**，部分可用（如能搜不能读图）留给用户判断。
- 背景：社区现有的「书源检测」工具只判 HTTP 200，用户实测「3500 个源只有 20 个能搜到」，
  Mihon/legado 生态**没有官方源体检**——这条是我们的差异化。

#

### ④ 自动裁边（裁白边/黑边）

- `BorderCrop.kt`：**纯 `IntArray` 运算、不碰 `android.graphics.Bitmap`**，所以能在 JVM 单测里
  验算法本身；四角多数色作背景参考、单边最多裁 30%、**内容区仍是纯色就不裁**（空白/占位页）。
- `PageLoader`：在**最长边 ≤256 的缩略图**上检测，矩形按比例映射回原图再裁
  （原图 `getPixels` 一张就要 24 MB，而我们本来就在抠内存）；任何异常都退回原图。
- 设置项在阅读器抽屉「开关」组；**改开关会清空解码缓存**（见坑 16）。
- 验收：`BorderCropTest` 10 项（白边/黑边/彩色边/扫描噪点/全出血不裁/单边上限/纯色页不动/小图不动/步长采样）。

---

### ✅ 已做：JS 引擎（Rhino）+ 源仓库订阅 + 章节批量下载 + 皮皮喵源导入（2026-10-09 下午）

#

### A. JS 引擎（Rhino）—— 「`$function getImgList` 类源抓不到图」的解法

- 依赖 `org.mozilla:rhino:1.7.15`（纯 Java、无原生依赖、minSdk 21 可用；QuickJS 要 NDK 产物，弃）。
- `App.kt`（新增 `Application`）+ manifest `android:name=".App"` → 进程启动即 `RhinoJs.install()`。
- `RhinoJs.kt`（app 层）：
  - **沙箱**：`Context.setClassShutter { false }`（JS 摸不到任何 Java 类）、
    删 `Packages/getClass/importPackage/JavaAdapter/…`、指令计数看门狗（默认 10s）、结果长度上限、
    任何异常一律吞掉返回 null（规则链路 fail-soft）。
  - **契约**：变量 `html` / `result` / `baseUrl` / `key` / `page`；
    `java.ajax(url)`、全局 `ajax(url)`（同步 GET）、`java.getHostObj()` → null、`java.fns` → 空对象。
  - 数组结果走 `NativeJSON.stringify` → JSON 数组字符串（正好是 `evalJsImages` 期望的格式）。
- `source/JsRuntime.kt`：引擎内核的**可注入桥**（内核不依赖 Rhino）；
  `JsLite.eval` 静态子集求不出来时回落到真引擎 → `{{js}}` / `@js:` 里的正则、`JSON.parse` 也能跑。
- `SourceEngine.runtime()` 注入 `jsHook`（在 IO 线程执行）。
- **必要性（实测数据）**：皮皮喵 493 条源快照里，**261 条**的取图规则是 JS 形态
  （`@js:` 131 / `$` 前缀 100 / `getImgList` 89 / `html.match` 85 / `JSON.parse` 57）。
- ⚠ 三个坑：
  1. **Android 上必须 `optimizationLevel = -1`**（解释执行）：默认字节码生成走 `ClassLoader.defineClass`，ART 不支持；
  2. `setClassShutter` 是 **Context 实例方法**（`cx.setClassShutter(...)`），不是静态；
  3. `toText` 别把 JS 明确返回的字符串 `"null"` / `"undefined"` 当失败吞掉
     （`String(java.getHostObj(...))` 的结果就是 `"null"`，吞了会误判成取不到图）。

#

### B. 源仓库订阅（repo_client / ppcat_store / tolerant_inflate 移植）

- `source/RepoClient.kt`：
  - `RepoRef.parse`：`github.com/u/r`、`u/r` 简写、`gitee.com/u/r`、`http(s)` 源列表 URL；
    raw 候选 4 个（raw.githubusercontent master → jsdelivr master → raw main → jsdelivr main），gitee 两个。
  - `RepoClient.subscribe / fetchMeta`：**Track A**（明文 `meta.json` + `store.json`）
    与 **Track B-partial**（ppcat 加密 `store` 的**明文分片部分提取**）。
  - `PpcatStoreInspector.partialJson`：EOCD 之后的明文 deflate 分片 → JSON 前缀 → `parseEntriesPrefix` 取完整条目。
    Kotlin 版直接用 `java.util.zip.Inflater(nowrap=true)` 增量解压实现「容错解压」
    （截断/撞密文就停，保留已解出的部分），比 Dart 手写位级 inflater 短得多、语义一致。
- `SourceSubs.kt`：订阅表（仓库 → 已应用版本）存 Prefs；「检查更新」只拉 meta 比版本，版本没涨就不拉全量。
- UI（在线漫画页「订阅」）：添加订阅 / 检查更新（列出每个订阅的结果）/ 单个订阅立即更新。
- **真机实测**：订阅 `github.com/AcgLibrary/ppcat_store` → meta `v2009113` →
  加密 store 解出 **197 条源**并入库；再点「检查更新」→「没有可更新的订阅」（只拉了 meta）。
- ⚠ 坑：**别复用 `subscribed_sources` 这个 pref 键**——旧版本把它存成了 `StringSet`，
  同键读 String 直接 `ClassCastException: HashSet cannot be cast to String`（实测崩在打开订阅对话框）。
  现用 `source_repo_subs_v1`，并把 Prefs 里那个已废弃的常量删掉。

#

### C. 章节批量下载

- 详情页顶部一行：`下载全部（N）` / `下载未读（M）` / `停止`；并发 3，逐章独立成败，
  失败不中断整批，完成后重渲染详情（计数与「已缓存」标记同步刷新）。
- 实测：2 章的书 → 「下载完成：成功 2 / 失败 0（共 2 章）」，两章都标「已缓存」。

#

### D. 皮皮喵源导入（483 条去重有效集）

- 数据源两个，**交叉验证过是同一批源**：
  1. 官方仓库 `github.com/AcgLibrary/ppcat_store`（`meta` v2009113 + 加密 `store` 205 KB）→ 能解出 198 条；
  2. comic-forge 仓库里的明文快照 `store-snapshot/store.json`（493 条，`usize` 1.39 MB 的明文镜像）。
     实测官方仓库解出的 **198/198 全部能在快照里找到同 URL** → 用快照做并集。
- 去重/剔除（`tools/` 下脚本：`prepare_import.py` 一类）：
  按归一化 `bookSourceUrl`（小写 host、去尾斜杠、去默认端口）去重：**9 组重复 / 19 条 → 483 条**；
  结构有效（url + (search 或 find) + list + (content 或 chapter)）**483 条，0 条被剔**。
- 导入路径就用 App 自己的能力（**没有走任何后门**）：
  「在线漫画 → 导入书源 → 从网址导入」或「订阅 → 添加订阅（源列表 URL）」。
- 导入后真机实测：`483 个书源 · 483 个启用`，`files/sources.json` ≈ 5.1 MB。
- **「体检」**（在线漫画页顶栏）：对每个源真发一次搜索（并发 6、单源 15s 超时），
  失败的自动禁用并在结束时汇总；483 条约 20 分钟 —— 这是「剔除无效源」的正解，
  因为 2021 年的源表里相当一部分站点早已失效（结构检查查不出来，只有真发请求才知道）。
- **纪律不变**：仓库和 APK 里**不放任何源快照**，全部由用户自己导入/订阅。

---

### ✅ 已做：在线书源（comic-forge 引擎 → Kotlin 移植）（2026-10-09）

**起点**：用户要求把 GitHub 开源项目 `ahov520/comic-forge`（Flutter + **纯 Dart 规则引擎**，
兼容皮皮猫/legado 系源规则）「完善到喵阅上」。引擎源码在
`C:\Users\17003\.zcode\workspace\default\comic_forge_src\comic-forge-main\engine`
（37 个文件 / 6169 行，110 项单测）—— 跨语言，只能**整包重写**，不是搬。

#

### 落点：`app/src/main/java/com/dsh/comic/source/`（新包，纯 Kotlin + Jsoup）

| 文件 | 对应 Dart | 说明 |
|---|---|---|
| `Rule.kt` `RuleSet.kt` `ComicSource.kt` `Content.kt` | models/* | 44 个规则字段 + ppcat 平铺键归一 + 源健康字段 |
| `RuleAnalyzer.kt` | analyzer/rule_analyzer.dart | `||`/`&&`/`@` 管道、CSS/简写/XPath/JSONPath、`##正则##`、`{{js}}`、`@put:`、URL 模板 |
| `RuleEvaluator.kt` | analyzer/rule_evaluator.dart | HTML 走 Jsoup，JSON 走内置 `Json`；三种选择器求值 |
| `JsLite.kt` `Arithmetic.kt` `UrlTemplate.kt` | analyzer/js_lite.dart 等 | `{{js}}` 静态子集、页码算术、模板渲染 |
| `SourceRequest.kt` `Fetcher.kt` `Urls.kt` | net/request.dart fetcher.dart | ppcat `@` 语法（POST form / PostJson / `@Header:`）、OkHttp 抓取、RFC 3986 解析 |
| `SourceRuntime.kt` | source_runtime.dart | **对外主入口**：search / exploreEntries / explore / detail / images / imageRequestHeaders |

#

### 接线（喵阅侧）

- `SourceStore.kt`：`filesDir/sources.json`，导入（粘贴/URL）、开关、删除、健康回报。
  **只存用户导入的源**——App 里没有任何源快照。
- `SourceEngine.kt`：`fetchChapter()` = 抓图 → 写 `filesDir/comics/<remoteId>/` →
  `ComicCache.registerDir()`。于是在线章节**就是**一本本地书（书架可见、断网可读）。
  半途失败会 `deleteRecursively()` 回滚，不让残缺章节进书架。
- `OnlineActivity.kt`：书源管理 / 跨源搜索（带进度）/ 详情章节 / 抓章入库 / 已缓存直接打开；
  从阅读器回来时刷新「已缓存」标记。

#

### 验收

1. **单测 78 项全绿**（`gradle testDebugUnitTest`）——逐条对齐 Dart 侧基准：
   `js_lite`(9) `rule_analyzer`(13) `rule_evaluator`(13) `request`(?) `source_runtime`(12)
   `comic_source`(8) `chapter_url_mapping`(5) `urls`(6)…
   移植中抓出 3 个真 bug + 1 个语义分歧，见「踩过的坑 14/15」。
2. **真机全链路**（JLN-AL00）：本机起假站点（`tools/online_smoke/`）+ `adb reverse tcp:8080`，
   注入测试书源 → 搜索得 2 条 → 详情 2 章 → 点第 1 章 → 抓 3 页落盘
   （`files/comics/43f2cbbd…`，67042 B）→ **阅读器自动打开** → 书架 43→44 本 →
   返回后该章标「已缓存」，再点直接开阅读器。
3. 测完清理：删测试源、删缓存目录与索引条目（书架回 43 本）、撤 `adb reverse`。

**没做（有意）**：不内置/不分发任何社区源；不接 JS 引擎（`JsHook` 预留）；
`repo_client`/`ppcat_store`/`webdav`/`ad_block` 等「后置」模块未移植。

---

### ✅ 已修：.cbr/.rar 支持 + 阅读器设置抽屉（2026-10-09，钉子）

#

### .cbr / .rar
- `app/build.gradle`：`com.github.junrar:junrar:8.1.1`。
  ⚠️ **必须 8.x**：7.5.5 只支持 RAR4，遇 WinRAR 默认生成的 RAR5 会抛
  `UnsupportedRarV5Exception`（实测复现）。8.x 的 API 用 `getFileName()`
  （旧 `getFileNameString()` 已废）。
- `RarArchive.kt`（新）：`openFile/open(Context,Uri)/openStream`；`content://` 先落盘到
  cacheDir 临时文件；`pageCount`、`read(index)`、`close()` 删临时文件。
- `Comic.Kind.RAR`；`LibraryScanner`/`DeviceScanner`/`ComicSession` 各自加分支
  （扫描时**验内容**：`pageCount > 0` 才收录）。
- **真机实测**：`/sdcard/Comics/RarTest10.cbr`（335796B，RAR5）→ 导入后
  `files/comics/800779071077396f2936b4e2ae6e917e.bin`（字节数一致）、
  `index.json` 含 `RarTest10 | RAR | 10 页`、书架 42→43 本。
- **踩坑（测试手法）**：`AlertDialog.setMultiChoiceItems` 的复选框必须点**复选框本身**
  （x≈78），点文字行（x=540）不会勾中；且 `uiautomator dump` **不暴露** MultiChoice 的
  checked 状态，只能截图肉眼确认。曾因此误判「cbr 导入没落盘」。

#

### 阅读器设置抽屉
- `ReaderSettings.kt`（新）：底部抽屉，可滚，含
  **模式**（左右翻页/纵向连续/横向连续）· **方向**（系统默认/左→右/右→左）· **默认适配**
  · **纵切**（不切割/2/3/4 段）· **预载**（关/1/3/5/10 页）· **分辨率**
  · 音量键翻页 · 左缘滑动调亮度 · 显示状态栏 · 显示指示栏 · 暗色阅读背景。
- `Prefs.kt` 新增：`dirMode/sliceCount/preloadPages/showStatusBar/showIndicator`。
- `ZoomImageView.kt`：`sliceCount/sliceIndex/nextSlice()/prevSlice()`，
  纵切按「段」尺寸适配并居中。
- `ReaderActivity.kt`：底部栏加「设置」；`applyReaderSettings()` 统一重读应用；
  `tapNext/tapPrev` 翻页前**先消耗纵切段位**。
- `Pages.kt`：设置页「阅读器设置」直接开同一抽屉；阅读偏好改用 3 态方向/模式。
- **踩坑**：`box.addView(UiKit.rowSwitch(...) { on -> ... }` 少写 `})` 的右括号 →
  Kotlin 报「Expecting an element」且**错误行号滞后**好几十行，别被误导。

---

### ✅ 已修：纵切（slice）真机跑通 + 修了「段位被重置」的真 bug（2026-10-09）

#

### 症状
长图（800×6000 的条漫页）在开了「切 3 段」后，点画面**只能看到第 1 段**，
再点就报「已经是最后一页了」——第 2、3 段永远够不到。

#

### 两个真根因
1. **取错了 view**：`advanceSlice()` 里非连续模式用的是
   `pager.getChildAt(0)?.findViewById(R.id.page)`。
   ViewPager2 开了 `offscreenPageLimit = 1` 后**同时挂着 3 个 child**，
   `getChildAt(0)` 不保证是当前页 → 段位切到了别的页的 view 上，看着当然没反应。
   → 改为 `findPagerViewFor(position)`：钻进 ViewPager2 内部的 RecyclerView，
   用 `getChildViewHolder(child).bindingAdapterPosition == current` 精确定位当前页。
2. **段位不记忆**：视图一被回收重绑，`sliceIndex` 就归零。
   → `PageAdapter` 加 `slicePos: HashMap<Int,Int>` + `sliceIndexOf/setSliceIndexOf`；
   `ZoomImageView` 加 `onSliceChanged` 回调 + `restoreSlice(idx)`（不触发回调），
   bind 时先 `restoreSlice` 再让 bitmap setter 触发 `resetToFit()`。

#

### 真机验证（RarTest10 同机、`TallSlice.cbz` 1 张 800×6000 + 5 张普通图）
- 段位 1→2→3 前进：截图三张**互不相同**（30979 / 32523 / 32463 字节），
  内容依次是 `SEG 1-2` / `SEG 3-4` / `SEG 5-6`（测试图自带分区标注）。
- 段位 3→2 后退：字节数精确回落到 32523 → 后退可用。
- 边界：末段再点 → 画面**不动**且提示「已经是最后一页了」（不环绕），正确。
- 落地：设置抽屉里「纵切」选「切 3 段」→ 值标签**即时**变「切 3 段」，
  `prefs` 落盘 `reader_slice_count=2`（2 是 `SLICE_LABELS` 里「切 3 段」的下标）。
- 测试后已把 `reader_slice_count`、`TallSlice` 索引项/文件全部清掉，设备回到干净状态。

#

### ★ 通用踩坑：`adb shell` 写二进制到应用私有目录会**截断**
用 `adb shell "run-as pkg sh -c 'cat > f'" < file` 只写进去 **655 字节**
（shell 会对二进制做行处理）。
→ **必须用 `adb exec-in`**（binary-safe）：
```bash
adb -s <SN> exec-in 'run-as com.dsh.comic sh -c "cat > files/comics/<id>.cbz"' < X.cbz
```
`exec-in` 才是 stdin 的二进制安全通道；`exec-out` 对应 stdout。
另：`adb push` 到 `/data/local/tmp` 会因 `fchown failed` 失败；
推 `/sdcard/Download` 成功但 `run-as` 读不了（scoped storage）——
所以**只有 `exec-in + run-as` 这条路走得通**。

#

### 手工注入一条库条目的完整流程（造测试数据用）
1. `id = md5(originUri 字符串)`，文件落到 `files/comics/<id>.cbz`（kind=ZIP 时后缀 `.cbz`）。
2. `files/comics/index.json` 加一条：
   `{"id","title","kind":"ZIP","pageCount","bytes":<字节数>,"isDir":false,"addedAt":<ms>,"originUri":...}`
3. `am force-stop` → 写文件 → 启动。书架 `共 N 本` 会 +1；
   注：书架默认按**最近阅读**排，刚注入的书在顶部卡片区（`openedAt` 空则较靠后，
   用「未读」筛选更快找到）。
- ⚠️ **`ReaderActivity` 是 `exported=false`**，不能用 `am start` 直接拉起来测试，
  必须走 UI 点书架。
- ⚠️ 书架扫描脚本（`scan_shelf2.py`）只采到 34/44 就停——
  它是「两屏无新增即停」，**会漏**。找特定书用有限次数滚动的 `tools/scrollfind.py`。

---

### ✅ 已修：封面链路（2026-10-09，钉子）

**背景**：书架封面一律经过 `CoverLoader`（在 `PageLoader.kt` 里），三层：
内存 LruCache → 磁盘 `files/covers/<md5(comic.key)>.png` → 回源解码。
「回源解码」默认就是**拿第 0 页当封面**（`it.imageBytes(0)` / `it.renderPdf(0, …)`）。

#

### A. 皮皮猫自带 `Cover` —— 真机逐字节验证通过 ✅

`PpcatImporter` 导入时已经会把皮皮喵目录里的 `Cover` 文件用
`CoverLoader.putDisk(ctx, key, cover)` 直接写进磁盘缓存，但之前**没在真机上验证过**。

**验证方法（合成一本「既有 Cover 又有章节」的书）**：
- 真机上 10 本书里，有 `Cover` 的都没章节、有章节的没 `Cover`（**互斥**），
  所以自造：`/sdcard/皮皮喵/DownData/c0vertest…/` = 真 `Cover`（134766 B JPEG）
  + 2 章 5 页纯色 PNG（红/橙/黄 + 蓝/紫）。
  封面故意用**真插画**、页用**纯色块**，截图时一眼能分出用的是哪张。
- 走 UI 导入：「从皮皮猫导入（1 本）」→「封面验证书 2 章 / 5 页 / 26 KB」。
- 封面缓存 43 → 44，新出现 `files/covers/37ea3ae661af12322cbd5ff4d0179ca6.png`：
  **134766 字节、md5 `3d85ba6edcc801d7e1eafc1bfec8b302`，与皮皮喵那个 `Cover` 逐字节相同**。
- 书架截图：「封面验证书」显示的是**绿裙少女插画**（= `Cover`），
  相邻的测试书显示的是页内容 `PANEL 2` —— **证明封面逻辑生效，不是拿第一页顶替**。
- ⚠️ 注意 `fileOf()` 存的是 `.png` 名字但**内容可以是 JPEG**，
  `BitmapFactory` 按内容识别格式，所以字节数能直接对齐来源文件。

#

### B. 远程下载 / 分享接收进来的书 —— 结论 + sidecar 探测

**结论：对通用 WebDAV / HTTP 目录来源，协议里没有「封面」这个概念。**
- `RemoteSource` 只有 `id/name/type/baseUrl/user/pass`；
  `RemoteClient.Entry` 只有 `name/url/isDir/size/modified`。
- 老牌的 OPDS/ComicRack 元数据没有统一实现，绝大多数自建 WebDAV 也不会带。
- 所以**第 0 页就是能拿到的最好结果** —— 这次把这条从「隐式兜底」改成
  **显式、带注释、可预期的策略**（`CoverLoader.load()` 的注释已写明）。

**但补了一条真正有用的路：sidecar 封面探测。**
很多人的漫画目录是这样摆的：
```
我的漫画/
    cover.jpg        ← 这本的封面
    第01話.zip
我的漫画.cbz
    我的漫画.jpg      ← 它的封面
```
`CoverLoader.findSidecar(dir, title)` 会认出来：
1. 优先 `cover.*` / `folder.*` / `封面.*`（大小写不敏感）
2. 其次与书名同名的图片（`<title>.jpg` 之类）
3. 只认 `jpg/jpeg/png/webp/bmp/gif`

接入点两处：
- **`ComicCache.import()`（SAF 导入，含文件夹）**：新增 `copySidecarCover()`，
  文件夹走 `findSidecarInTree()`（SAF 的图先落 `cacheDir` 临时文件再 `putDisk`，用完即删）；
  单文件走 `findSidecar(uri.path 的 parentFile, title)`。
  整段包在 `runCatching` 里 —— **失败绝不能影响导入本身**。
- **`RemoteActivity.download()`**：新增 `fetchSidecarCover()`。
  关键是**不用再发请求** —— 当前目录的 `entries` 列表里已经有兄弟文件了，
  过滤出图片、按同样规则挑一张，下到 `cacheDir` 临时文件后 `putDisk`。
  没有匹配就什么都不做，留给第 0 页兜底。

**真机验证（SidecarTest）**：`/sdcard/Comics/SidecarTest/` 放
`封面.png`（洋红 3462 B）+ `0/1/2.png`（灰 5.4 KB 页）。
经设置页「导入漫画文件」收进喵阅后，封面缓存里
`files/covers/80e44e27b03dbbd498060fc0bb652db8.png` = **3462 字节、
md5 `ba038340a37c1bb7c8747fd3ec56505d`，与源 `封面.png` 逐字节相同**
（认的是 `封面.*`，没拿灰色的第 0 页）。

#

### C. ★顺手挖出的真 bug：收进喵阅之后，封面/进度**对不上**

验证 B 的时候发现：SidecarTest 明明已经收进喵阅了，封面缓存里也**确实**是那张
独立封面（逐字节验过），但书架卡片还显示第 0 页的灰块。

根因在 `LibraryActivity.mergeLibrary()`：
```kotlin
// 旧代码：匹配到离线副本，但**留的是扫描到的那个 Comic**
val e = byOrigin[c.uri.toString()]
if (e != null) used.add(e.originUri)
merged.add(c.copy(cached = e != null))   // ← c 是扫描来的，key 是 SAF documentId
```
`Comic.key` = `uri.lastPathSegment`，所以两条路得到的 key **根本不是一个东西**：
- 扫描到的：`primary:Comics/SidecarTest`（SAF documentId）
- 离线副本：`8073f0d02deb4752f5581357ffea376d`（`files/comics/<id>`）

而**封面缓存**（`files/covers/<md5(key)>.png`）和**阅读进度**（`Prefs.lastPage(key)`）
全都按 key 存 —— 留扫描那个，就会出现「收进来了，但封面还是第一页、进度还和没收一样」。

**修法**：有副本时**改用副本的 Comic**（副本优先也更稳，原目录被移走也能开）：
```kotlin
merged.add(ComicCache.toComic(this, e).copy(cached = true))
```

**验证**：重装后 SidecarTest 卡片显示**洋红色**独立封面（不是灰块）。

#

### D. 共享/接收进来的书（`OpenFileActivity`）

走的是 `ComicCache.import()`，所以自动吃到 `copySidecarCover()`：
用户「分享」过来的如果是一整个文件夹（含 `cover.jpg`），那封面也能认出来；
单文件分享没有 sidecar 可用，就是第 0 页 —— 对分享场景来说这是合理的。

---
### ✅ 已修：扫描器误报（2026-10-09，钉子）

**触发**：10-09 凌晨排查「扫描手机上的漫画」时，用 e1_test 对照样本发现扫描器
既按扩展名收无关 zip，又把零散图片夹当漫画。

**实测误报（修前，真机 /sdcard 扫描 28 项）**：
| 误报项 | 内容 | 原因 |
|---|---|---|
| `N2-小说打包.zip` 90.7 MB | 纯 txt 小说 | 只看扩展名，没验包内是否有图 |
| `1.01翻译补丁` / `ai翻译补丁1.02` / `翻译补丁1.00` | RPG Maker json 补丁包（397 条目 **0 图片**） | 同上 |
| `【汉化】…万华镜1…` 5 张图 | ONS 模拟器游戏目录 | `images>=3` 阈值太低 |
| `[Pixiv] abmayo` 3 张图 | 单张 pixiv 图 | 同上 |
| `597535-999962` 4 张图 | 混合目录（4 散图 + 55 部真漫画） | 同上 |

**修法**（`DeviceScanner.kt`）：
1. **ZIP 必须验内容**：`ZipArchive.openFile().use { it.pageCount }`，
   `pageCount >= MIN_PAGES_ARCHIVE(5)` 才收录（无图/图太少一律跳过）。
2. **图片文件夹阈值 3 → 8**（`MIN_IMAGES_FOLDER`）：滤掉零散图片夹，
   真漫画（样本 `E1-漫画B` 也有 12 张）不受影响。
3. **SKIP_DIRS 增加补丁/备份类目录名**：`所有补丁备份/补丁备份/补丁/备份/缓存/回收`。
   ⚠️ **别用「下划线前缀」一刀切** —— 实测 `/本子/_delA1` 里装着 6 部真漫画，排掉会误伤。

**验证（重装后重跑对照，全部通过）**：
- 应识别：E1-漫画A(19)/B(12)/C(42) ✅、迅雷下载的漫画 ✅
- 应滤掉：N2-小说打包 ✅、N3-图片不足 ✅、N1-小说 ✅、翻译补丁×3 ✅、万华镜 ✅、Pixiv ✅
- 结果 28 → 38 项：`597535-999962` 由「1 项残缺漫画」变成「递归展开 55 部真漫画」，
  是**更正确**的行为。
- APK：debug `602604ce…`（构建 `BUILD SUCCESSFUL`，装真机 `2HMYD22331403589`）。

---

## 八、环境速查

```
项目根      C:\Users\17003\.zcode\workspace\default\comic_reader
构建入口    C:\Users\17003\.zcode\workspace\default\legado_fork\build.cmd
功能文档    docs\皮皮猫功能对照与实现方案.md   ← 九节，含完整实测记录
本文件      HANDOFF.md
模拟器      emulator-5554（Android 12，横屏 1280x720，已 root）
真机        2HMYD22331403589（华为 JLN-AL00，Android 12）
```

### 设计基调（改 UI 时保持一致）
- 主色 **珊瑚橘 `#FF7A59`**，页面底 **暖米白 `#FAF7F3`**，头图**暖炭黑渐变**
- 反馈语义色：成功 `#3DBE7B` / 警告 `#F0A93B` / 失败 `#EF5B4C` / 信息 `#4A9DF0`
- 组件：圆角卡片、24dp 圆角按钮、14-16dp 胶囊 chip、20dp 对话框
- **日夜两套必须同步改名**（`values/colors.xml` ↔ `values-night/colors.xml`）
- 交互原则：**每个操作都要有即时反馈**（`Feedback.ok/err/warn/info`），
  长任务用 `Feedback.loading` 挡住误触并显示实时进度，空了要给**带出路的空状态**
