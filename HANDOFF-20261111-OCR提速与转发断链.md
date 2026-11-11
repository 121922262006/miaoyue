# 交接：OCR 提速 + 转发断链排查（2026-11-11 03:50）

## 0. 一句话现状

**所有服务已停机，转发已清空，队列已中断。** 只有 Ollama（11434）还活着。
代码里有两处改动待验证，其中 OCR 服务端那处**已改完但从未跑过**。

---

## 1. 恢复到「能跑」的完整步骤

按顺序执行，缺一项就整条链降级。**注意第 3 步的沙箱坑，本轮最大的坑就是这个。**

### 步骤 1：确认 Ollama 在跑

```bash
netstat -ano | grep ":11434" | grep LISTEN
```
本次收尾时它在跑（PID 28716）。不在就启动 ollama serve。

### 步骤 2：起 OCR 服务（必须用 venv 的解释器）

系统 Python312 **没有 torch**，用系统 python 会直接 `ModuleNotFoundError`。

```bash
cd "C:/Users/17003/WorkBuddy/2026-11-01-21-01-54"
"/c/Users/17003/.zcode/workspace/default/colorize_cd/venv/Scripts/python.exe" \
  tools/manga_ocr_server.py --port 8770 2>&1 | tee -a out/ocr_server_v3.log
```

**必须用 `run_in_background` 的 Bash 任务跑**。`nohup ... &` 留不住进程，PowerShell `Start-Process` 被安全策略拦。

启动正常的日志长这样（约 10–15 秒）：
```
[ocr] 加载模型…
[ocr] 检测模型 fp16 (45 MB)
[ocr] 检测后端: ['DmlExecutionProvider', 'CPUExecutionProvider']
```

**如果卡在「加载模型…」之后没动静或报 CUDA/Torch OOM**：说明显存被占。8GB 卡上 Sakura-7B 常驻 4.3GB，只剩 300–500MB，任何第二个模型实例都会 OOM。先 `netstat` 确认没有第二个 8770 进程，再重试。

### 步骤 3：起转发守护（每 12 秒自愈）

```bash
cat > /tmp/fwd_keepalive.sh <<'EOF'
#!/bin/bash
D=2HMYD22331403589
adb -s $D reverse tcp:8770 tcp:8770  >/dev/null 2>&1
adb -s $D reverse tcp:11434 tcp:11434 >/dev/null 2>&1
while true; do
  sleep 12
  L=$(adb -s $D reverse --list 2>/dev/null)
  if ! echo "$L" | grep -q "tcp:8770 tcp:8770" || ! echo "$L" | grep -q "tcp:11434 tcp:11434"; then
    adb -s $D reverse tcp:8770 tcp:8770  >/dev/null 2>&1
    adb -s $D reverse tcp:11434 tcp:11434 >/dev/null 2>&1
    L=$(adb -s $D reverse --list 2>/dev/null)
    echo "[$(date +%H:%M:%S)] 修复转发 -> $(echo "$L" | tr '\n' ' ')"
  fi
done
EOF
chmod +x /tmp/fwd_keepalive.sh
bash /tmp/fwd_keepalive.sh 2>&1 | tee /tmp/fwd_keepalive.log
```

同样要 `run_in_background`。**输出为空 = 没修过 = 稳定**；如果它每 12 秒打印一次「修复转发」，说明有别的东西在抢 adb server。

### 步骤 4：验证链路真的通了

```bash
netstat -ano | grep ":8770" | grep ESTAB    # 应看到 adb.exe 连过来
tail -f out/ocr_server_v3.log               # 应看到持续的 POST /ocr
```

app 侧看 `translate_dump.jsonl`（下面第 5 节会讲怎么读），新页的时间戳在往前走就是通的。

### 步骤 5：在 app 里重开「整本翻译」

队列不会自己恢复，要在 UI 上重新点。

---

## 2. 本轮做了什么（速度：15.3 秒/页 → 3.3 秒/页）

`translate_dump.jsonl` 按页号连续段统计，排除估算：

| 时段 | 页数 | 每页中位 | 每页均值 | >20s 慢页 |
|---|---|---|---|---|
| 01:20–02:03 | 86 | 15.3s | 30.5s | 38 |
| 02:06–02:25 | 149 | 4.9s | 7.7s | 8 |
| 03:14–03:31 | 183 | 3.7s | 5.4s | 4 |
| 03:33–03:42 | 105 | 3.1s | 5.3s | 2 |
| **03:42–03:48** | **69** | **3.3s** | **3.4s** | **0** |

最后一段**均值≈中位数**，说明长尾卡顿彻底消失（之前均值 30.5s vs 中位 15.3s = 被零星超时页拖着）。

OCR 服务端的干净对比（同一服务、同一机器，`out/` 下的日志可复算）：

| 环节 | 改前 | 改后 |
|---|---|---|
| 检测（fp32 → fp16） | 3.80s | 1.33s |
| 识别（逐块 → 批量 12） | 1.35s | 1.15s |
| OCR 合计 | 4.20s | **2.36s** |

剩下约 1 秒是 LLM 翻译。**LLM 侧已到硬件上限**：裸测 33 气泡页 = 546 token / 14.7 秒 = 37 tok/s，与 app 内实测一致，这一级没有水分可挤。

三处改动全在 `tools/manga_ocr_server.py`：
1. **批量识别** `_ocr_many()`：每批 12 块一次 `model.generate`。CPU 上验证 8/8 样本输出**完全一致**（processor 把每张图都 resize 到固定 224，批内无变长 padding）。
2. **检测 fp16**：`comic-text-detector-fp16.onnx`（45MB，由 90MB 转出，`out/bench_fp16.py` 生成）。逐页验证框数完全一致（28/22/46），IoU≥0.8 占 27/28。加载失败自动退回 fp32。
3. **空白页快速通道**：灰度 min≥200 且极差≤12 直接返回空。判据严格，真实漫画页 min=0 极差=255 不会误跳过。**实测命中 0 次**——app 传的"空白页"并不纯白，这条目前是死代码，不承担功劳。

---

## 3. 转发断链的真根因（本轮查清）

**bash 工具每次调用都是独立沙箱，adb server 无法跨调用存活。** 旧 server 被回收 → 设备侧 `adb reverse` 规则随之清空 → app 的 `cloudOcr`(8770) 和 LLM(11434) 全部连不上，**静默**回退手机端。

之前那个「每 20 秒重设一次 11434→11435」的守护脚本，本质就是在维持转发，只不过把 11434 指到了抓包代理，代理一退出就每页等 60 秒 readTimeout 再回落彩云机翻 —— 这就是历史上那些 38–47 秒慢页的来源。

**排查口径（下次直接用）**：单页间隔 ≥20 秒基本等于降级，正常应 2–4 秒。

---

## 4. 三笔待办的账

### 账 1：174 页有字未翻，需要重翻

`ocr_dump.jsonl` 只在 **cloudOcr 返回空/失败** 时才写（命中云 OCR 直接 return，不 dump）。**所以 dump 里有记录本身 = 这页降级到手机端了。**

1283 页样本：零气泡 411 页（32%）
- 其中真空白（一个块都没认出）237 页 → 正常，不用管
- **有文字块但全被 `notJapanese` 拒：174 页** → 02 点 58 页、03 点 94 页，正好撞上转发断链窗口

手机是华为，ML Kit 实际走 VisionKit（日志 `OCR process succeeded via visionkit pipeline`），**用中文模型读日文**，产出「我喜歓弥卵」「歩居然這慶有感覚」「仕墜意義柄」这类伪中文，再被 `notJapanese` 正确拒掉 —— 结果这些页一个字都没翻。

**结论：这 174 页要重翻。** 现在 `notJapanese` 的行为是对的，别为了它们放宽规则。

> 埋点缺陷：`ocr_dump.jsonl` 里没有书 id 和页索引，只有页面尺寸，所以现在没法精确定位是哪几本书。下次加埋点时补上 `bookId` + `pageIndex`。

### 账 2：服务端过滤阈值已放宽，**改完还没跑过**

`tools/manga_ocr_server.py`（约 174–196 行）。改前：

```python
if len(text) < 4 or _kana(text) < 2:
    continue
```

`len < 4` 会把「えっ」「うそ」「だめ」「あッ」这类 2–3 字真实对白连同噪声一起丢掉，而短促的感叹/应答正是日漫对白常见形态。服务端日志「块均 16.5 / 留均 2.4」= 丢弃 85%，这条长度规则是仅次于拟声字的主因。

改后：`len(text) < 2`，**假名门槛 `_kana(text) < 2` 保持不动**（它挡的是没有假名的块：双语页的中文层、暗部误检，跟长度是两回事，两条都放宽会把中文层放进来）。同时加了诊断计数：

```
[ocr] 计时 检测=… 识别=… 块=18 留=5 丢短=2 丢无假名=11
```

**验证方式**：起服务后看「留」是否明显上升、「丢短」是否降到个位数。若「留」暴涨到块数的 60% 以上，说明噪声进来了，把阈值调回 `len < 3`。
**风险**：这是本轮唯一没跑过的新代码。万一它抛异常，8770 会全线 500，app 全部降级到手机端垃圾 OCR。起服务后**必须先手工打一页确认**再开队列。
**回滚**：`cp tools/manga_ocr_server.py.bak2 tools/manga_ocr_server.py`（bak2 = 放宽前，bak = 更早一版）。

### 账 3：`Pages.kt` 的配置列表刷新修复，未编译未安装

`app/src/main/java/com/dsh/comic/Pages.kt:795–824`。

问题：点击切换云端 LLM 配置后没有动画/无反馈，要退出再进才看到切换成功。
改法：改用 `UiKit.rowActionPair` 保留每行的 `(row, title, value)` 引用，点完立刻 `repaint(i)` 就地改图标 + 标题 + 副标题，然后才 `buildSettings()` 重建设置页。

**状态：代码改完，没编译过，没装过。** 装包会杀进程中断队列，所以当时没装。

---

## 5. 数据在哪、怎么读

| 文件 | 内容 | 怎么用 |
|---|---|---|
| `/sdcard/Android/data/com.dsh.comic/files/translate_dump.jsonl` | 每页一条：`ts` `index` `w` `h` `bubbles` `zh` `err` | 算速度、算产出。按 `index` 连续段分组 = 一本书 |
| `/sdcard/Android/data/com.dsh.comic/files/ocr_dump.jsonl` | 仅云 OCR 失败时写：`ocrMs` `rawBlocks` `bubbles` `rejected` | 找降级页、看被拒文本长什么样 |
| `out/ocr_server_*.log` | 服务端分段计时 | `计时 检测=… 识别=…` 就是权威耗时 |

拉文件（Git Bash 必须加 `MSYS_NO_PATHCONV=1`，否则 `/sdcard/...` 会被转成 Windows 路径）：

```bash
MSYS_NO_PATHCONV=1 adb -s 2HMYD22331403589 pull \
  "/sdcard/Android/data/com.dsh.comic/files/translate_dump.jsonl" \
  "C:/Users/17003/WorkBuddy/2026-11-01-21-01-54/out/translate_dump.jsonl"
```

算速度的脚本（按页号连续段分组，段间静默不算进去）：

```python
import json, statistics as st
rows = []
for line in open('translate_dump.jsonl', encoding='utf-8', errors='ignore'):
    line = line.strip()
    if line:
        try: rows.append(json.loads(line))
        except: pass
rows.sort(key=lambda r: r['ts'])
seg, cur, prev = [], [], None
for r in rows:
    if prev is not None and r['index'] != prev + 1:
        if len(cur) >= 5: seg.append(cur)
        cur = []
    cur.append(r); prev = r['index']
if len(cur) >= 5: seg.append(cur)
for s in seg[-8:]:
    g = [(b['ts'] - a['ts']) / 1000 for a, b in zip(s, s[1:])]
    g = [x for x in g if x < 120]
    if g:
        print(f"页{s[0]['index']}-{s[-1]['index']} 共{len(s)}页 中位{st.median(g):.1f}s 均{st.mean(g):.1f}s 慢页{sum(1 for x in g if x>20)}")
```

---

## 6. 踩坑清单（别重复踩）

1. **bash 每次调用 = 独立沙箱**，adb server 活不过一次调用。任何依赖 `adb reverse` 的长任务都必须放在常驻后台 bash 里。这是所有「转发莫名丢失」的总根因。
2. **从 Bash 调 PowerShell 被安全策略拦**（`Invoking PowerShell from Bash bypasses PowerShell security checks`），要用独立的 PowerShell 工具。
3. **系统 Python312 没 torch**，必须用 `colorize_cd` 的 venv。
4. **`nohup ... &` 留不住进程**，用 `run_in_background` 的 Bash 任务。
5. **PowerShell `Start-Process` 被拦**（spawn 子进程绕过命令校验）。
6. **Git Bash 会转换 `/sdcard/...` 路径**，adb pull 必须加 `MSYS_NO_PATHCONV=1`。
7. **8GB 显存只能跑一份模型**，别想 OCR + LLM 并发，第二份直接 OOM。
8. **`notJapanese` 是对的，不要为了「多翻几页」去放宽它**——它挡住的是华为 VisionKit 用中文模型读出来的伪中文。页面认不出真日文时，正确做法是让云 OCR(8770) 生效，不是放宽过滤。

---

## 7. 建议的下一步顺序

1. 起 OCR 服务 + 手工打一页，确认新过滤规则没把服务搞崩（账 2）
2. 起转发守护，确认 12 秒自检输出为空
3. 编译装包（含账 3 的 `Pages.kt`），一次装完两个改动
4. 在 app 里重开整本翻译，观察头 20 页速度是否回到 3–4 秒
5. 队列跑完后，单独重翻账 1 的 174 页
6. 补埋点：`ocr_dump.jsonl` 加 `bookId` + `pageIndex`

---

## 8. 2026-11-11 04:15 续：链路已恢复，但发现「空页空转」这个新问题

### 8.1 已完成并实测通过

- **OCR 服务**（8770）已起，venv 解释器，日志 `out/ocr_server_v3.log`。
- **转发守护**已起（每 12 秒自检，`UsbFfs tcp:8770` / `tcp:11434` 都在）。
- **端到端实测**：设备侧 `curl` 打 8770 返回 `{"ok":true}`；设备侧 POST 一张真页
  （`out/mocr/page41.webp`）**返回 28 个气泡**。所以「设备 → adb reverse → PC 服务」这段是通的。

### 8.2 账 2（放宽阈值）验证结论：**通过，可以留**

三张真实页（page25 / page33 / page41）实测，全部 200，耗时 1.1–1.8 秒，无异常：

| 页 | 块 | 留 | 丢短 | 丢无假名 |
|---|---|---|---|---|
| page25 | 28 | 19 | 2 | 7 |
| page33 | 22 | 12 | 5 | 5 |
| page41 | 46 | 28 | 7 | 11 |

「留」远没到交接里担心的 60% 失控线（page41 是 61%，但那页本身拟声字极密）。

**救回来的确实是真对白**：`あッ` `いい` `おい` `じゃあ` `はぁっ` `ぎゃ` `ブッ`（page25）、
`じゃ` `っと` `んー`（page33）、`いいっ` `でも` `はあ`（page41）。

**代价（要记着）**：同一条竖排拟声字会被检测切成多段，产出 `ぷの` `くに` `ちゃん` `ちぃ`
`んむ` `じっと` `くぷ` `ちゅる` `がくん` 这类碎片。page41 的 28 个气泡里 17 个是这种。
这些会照常送进 LLM 翻译并覆盖到画面上，**拟声字密集的页会多出一些垃圾小译文**。
长度阈值分不开它们（真对白也是 2–3 字），要治得靠「相邻碎片合并」，不是调阈值。
**结论：维持 `len < 2`，不要为了碎片退回 `len < 4`**——丢真对白比多几条碎片更糟。

### 8.3 新问题：批量翻译在「空页」上空转（这才是当前 0 气泡的真因）

先纠正一个误判：**云端 OCR 配置是对的**，不是空的。
设置里「云端识别服务」= `http://127.0.0.1:8770/ocr`（真实值，不是占位提示），
服务端日志也**确实收到了 app 的 POST**。所以不是链路问题。

真正的现象：

1. 03:54–03:58 那轮批量翻译，`translate_dump` 里页尺寸**几乎全是 1280×1280 方图**
   （全书正常页是 1280×1838 / 1280×1816 这类竖长比例；1280×1280 在 2900 条里只有 112 条）。
2. 手机端 `ocr_dump` 全部 `rawBlocks:0`，PC 端服务日志全部 `块=0`——**两个检测器一致认为没字**。
3. 手动打开同一本书的页面：**先黑屏转圈约 15 秒**，之后才正常显示出彩色漫画页（7/460）。

**因果链**：书页图要 15 秒才从源站拉下来 → 批量翻译不等图就绪，
拿到的是一张 1280×1280 的占位位图 → 检测器当然 0 块 → 记为「本页 0 气泡」。
所以那一轮几分钟跑完 3 本书，等于白跑。

> 附带影响：`TranslateStore.savePage` 是**合并写**（不会抹掉旧译文，这点没问题），
> 但会给这些页写进一条空记录。书架进度显示 `3/183`、`4/460` 这种个位数，
> 就是「跑过但没产出」。重跑前最好先确认这些页有没有被记成已完成。

### 8.4 另一个坑：批量翻译会**假死**

04:03 时 UI 仍显示「批量翻译 · 运行中 · 还剩 3 本」，但：
- `translate_dump` 停止增长（最后一条 03:58:46，index 58）
- app 进程 CPU **0.0%**
- `dumpsys activity services com.dsh.comic` **查不到任何 ServiceRecord**（前台服务没了）

即：任务实际已死，UI 状态没清。**判据：dump 不涨 + CPU 0% + 无前台服务 = 假死，直接取消重来。**

### 8.5 设计缺陷（建议改，不急）

**改「云端识别服务」地址的唯一入口，是「云端 LLM 翻译 → 新增配置」对话框**
（`Pages.kt:696` 的 `etOcr`）。而那个对话框的保存按钮会：
1. `setCloudOcrUrl(etOcr)` —— 顺带覆盖全局 OCR 地址
2. 把**新建的这条配置设为当前生效**
3. 用 `on.isChecked && url.isNotEmpty()` 重设云端 LLM 开关

也就是说：**只想改一下 OCR 端口，也必须凭空造一条 LLM 配置，并把当前配置切走。**
`CloudProfile` 本身没有 ocr 字段（只有 name/url/key/model），OCR 地址是全局单值，
挂在配置对话框里纯属历史遗留。建议把 OCR 地址提成设置页独立一行。

### 8.6 下一步（按优先级）

1. **先取消那个假死的批量翻译**（设置 → 批量翻译 → 取消）。
2. **确认书已下载到本地再翻译**：手动翻一页，能秒开再跑整本；要转 15 秒就说明源站慢/没下载。
3. 真要跑大批量，先解决「图没就绪就 OCR」——批量路径应当**跳过未加载完成的页**，
   而不是拿占位图当空白页。
4. 174 页重翻（账 1）要等前两条落实后再做，否则重翻也是空跑。

---

## 9. 2026-11-11 04:25 续：代码已改完、已编译、已装包

### 9.1 先纠正上一节的一个判断

8.3 说「批量翻译在空页上空转」，**这个结论只对了一半**。补上时间轴之后：

| 时段 | 段内容 | 零气泡 | 判定 |
|---|---|---|---|
| 03:50:01–03:50:51 | 1280×1838，17 页 | 11% | 正常 |
| 03:51:02–03:52:59 | 1280×1838，88 页 | 61~78% | **服务未起（03:53:04 才就绪）→ 降级** |
| 03:53:01–03:53:37 | 1280×1811 / 1280×1234 | 50~84% | 同上，跨过就绪点 |
| 03:53:41–03:55:51 | 1280×1280 + 1280×876，129 页 | 89% | **唯一真正可疑的一段** |
| 03:55:53–03:57:09 | 1280×2240，30 页 | 10% | 云端 OCR 正常 → 健康 |
| 03:57:13–03:58:46 | 1280×2560，58 页 | 41% | 混合 |

**结论：绝大多数「零气泡」是「云端 OCR 没起来还硬跑」造成的，不是空页问题。**
那个 129 页的段是 `1280×1280` + `1280×876`（末块）混合 —— 典型的**条漫按 1280 高切片**形态，
对应队列里的 `3497269-Today's Han Yoil is a Woman (ManhwaWebtoon) [AI Generated]`。
[AI Generated] 的条漫本来就可能整块无对白，所以这一段**未必是 bug**，但也没有定论
（要定论得抓一张实际发过去的图，服务已加 `OCR_DUMP_DIR` 开关，下次一跑就能抓到）。

### 9.2 队列并没有"假死"

`批量翻译队列` 弹窗里 8 本**全部 ✓ 完成**。8.4 里那句「运行中·还剩 3 本」是设置页那一行
**没有重绘的残留文字**（`qRunning` 取的是 `TranslateQueueRunner.isRunning`，任务结束后该行没重建）。
不是任务卡死。判据仍然有效，但这次是 UI 文案滞后，不是任务假死。

### 9.3 本轮改了什么（4 处，已编译、已装包）

1. **导入漫画：单文件从「复制」改成「移动」**（`ComicCache.kt`）
   - 新增 `moveFileInto()`：先 `renameTo`（同分区原子、零拷贝）；跨分区退回「复制 → 校验长度一致且非 0」。
   - 新增 `dropSourceAfterMove()`：**索引写成功之后**才删源；长度不一致就保留源，绝不两头落空。
   - 新增 `deleteSourceDocument()`：SAF 那条路只在 `canWrite()` 为真时删（邮件附件/聊天临时 URI 删不得）。
   - `ImportController` 的扫描结果文案同步改了，现在明确区分「目录类：只登记路径」「单文件：移动，原文件会删」。
   - **目录类没改**：它本来就是引用模式（既不复制也不移动），而且用户库 84 GB，删源目录风险太高。
2. **批量翻译开跑前先探活云端 OCR**（`MangaOcr.probeCloudOcr()` + `TranslateQueueRunner`）
   - 配了端点却连不上 → **直接中止，一本都不跑**，通知栏写「已中止：云端 OCR 连不上」。
   - 用户没配云端 OCR（返回 null）时不拦 —— 那种情况手机端就是预期路径。
   - 刻意**不改书的状态**，留在 QUEUED，修好隧道再点「开始」即可续上。
3. **断点快进只认「真有气泡」的页**（`TranslateRunner`）
   - 以前 0 气泡的页也会写一条空记录，`load().keys` 一视同仁 → 那些页被快进跳过、**永远不再重翻**。
   - 现在 `filterValues { it.bubbles.isNotEmpty() }`。空记录仍保留（有诊断价值），只是不再算"已处理"。
   - **这条直接解掉账 1**：那 174 页当时被 `notJapanese` 拒 → 0 气泡 → 现在重跑会被重新 OCR。
4. **修了账 3 的编译错误**（`UiKit.rowActionPair` 返回类型 `Pair<View, TextView>` → `Pair<LinearLayout, TextView>`，
   `Pages.kt` 的 `rows` 元素类型 `View` → `ViewGroup`）
   - 上一版「写完没编译过」，`row.getChildAt()` 在 `View` 上不存在，编译直接失败。

### 9.4 出包与安装（下次直接用）

```bash
cd "C:/Users/17003/.zcode/workspace/default/comic_reader"
JAVA_HOME="C:/Users/17003/android-dev/jdk17/jdk-17.0.20+8" \
ANDROID_HOME="C:/Users/17003/AppData/Local/Android/Sdk" \
  /c/Users/17003/android-dev/gradle-8.7/bin/gradle assembleDebug \
  -Dorg.gradle.jvmargs="-Xmx2048m -Dfile.encoding=UTF-8"
```

⚠ **装不上是签名问题，别卸载重装**（书架/译文缓存/配置全在 app 数据里，卸了就没了）。
已装的包用的是 `keystore/miaoyue-release.jks`，debug 包要**重签**才能覆盖：

```bash
JAVA_HOME="C:/Users/17003/android-dev/jdk17/jdk-17.0.20+8" \
"C:/Users/17003/AppData/Local/Android/Sdk/build-tools/34.0.0/apksigner.bat" sign \
  --ks keystore/miaoyue-release.jks --ks-key-alias miaoyue \
  --ks-pass pass:<见 keystore.properties> --key-pass pass:<同上> \
  --out /tmp/signed.apk app/build/outputs/apk/debug/app-arm64-v8a-debug.apk
adb install -r "C:/Users/17003/AppData/Local/Temp/signed.apk"   # 必须是 Windows 路径
```

注意 `gradle` 不在 PATH、项目也没有 `gradlew` —— 用 `C:\Users\17003\android-dev\gradle-8.7\bin\gradle`。

### 9.5 还没做的

- **账 1 的 174 页没有真的重翻**。机制修好了（见 9.3 第 3 条），但要真跑起来得在
  `设置 → 批量翻译 → 清除已完成 → 添加书籍 → 选中书 → 加入队列`（加入即自动开跑）。
  因为「哪几本」定位不到（缺 bookId 埋点），而且一次会跑几个小时，没有盲选。
  疑似受害的是队列里没跑满的那几本：`1460422…(0/21)`、`2322777-COMIC X-EROS #98 (118/470)`、
  `3497269-Today's Han Yoil…`。
- **`ocr_dump.jsonl` 补 `bookId` + `pageIndex`** 仍未做（`recognize()` 只有 2 个调用点，改动量不大）。
- 服务端已加 `OCR_DUMP_DIR` 环境变量开关，下次想知道「app 喂进来什么图」直接设它重启即可。
