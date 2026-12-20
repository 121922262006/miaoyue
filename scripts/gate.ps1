# 提交前门禁（喵阅）
#
# 为什么要它：这个项目的单测已覆盖 1603 项（2026-11-16 实测：主单测 1600 + TLS 3；
# 早期注释里的 237 / 1530 都是过时口径），规则引擎/合辑编解码/dHash/WebDAV/解码尺寸…都有覆盖。
# 但它们只有在"有人记得跑"的时候才起作用。门禁把它变成提交的硬约束。
#
# 门禁做三件事：技术债标记格式 → 编译 → 全量单测。
# `-Full` 档再加两件：构建 APK + lint（基线之外 0 error 才算过）。
#
# 用法：
#   powershell -File scripts/gate.ps1            # 默认：编译 + 单测
#   powershell -File scripts/gate.ps1 -Full      # 额外构建 APK + lint（pre-push 就是这个档）
#   powershell -File scripts/gate.ps1 -TimeoutSec 240   # 机器慢时放宽客户端等待上限
#   $env:SKIP_GATE=1                             # 临时跳过（等同 git commit --no-verify）
#   $env:SKIP_LINT=1                             # 只跳 -Full 里的 lint，单测与 APK 照跑
param(
    [switch]$Full,
    # 2026-11-16：默认 180s 边距太窄（全量重编实测 144s），提交时常误判超时 → 放宽到 300s
    [int]$TimeoutSec = 300
)

$ErrorActionPreference = 'Continue'   # 原生命令的非零退出由我们自己判断，不靠异常
if ($env:SKIP_GATE -eq '1') {
    Write-Host "[gate] SKIP_GATE=1，跳过检查" -ForegroundColor Yellow
    exit 0
}

# ★ 2026-11-17：lint 进 -Full（也就是 pre-push）。
#
#   为什么放在 -Full 而不是默认档：lint 实测 4m46s，且期间把可用内存压到 0.28 GB。
#   挂进 pre-commit 的后果不是"更安全"，而是"每次提交多等 5 分钟，然后大家开始用
#   --no-verify"——那比不挂更糟。pre-push 本来就是低频动作，放这里才拦得住人。
#
#   为什么必须同时抬超时：默认 300s 是按"单测 + 打 APK"定的，加上 lint 必然不够，
#   不够就会走"客户端超时 → 按日志兜底"那条路，把真正的 lint 失败读成成功。
#   没显式传 -TimeoutSec 时自动放宽到 900s；显式传了就以调用方为准。
#
#   急着推又不想等：`$env:SKIP_LINT=1`（只跳 lint，单测与 APK 照跑）。
$wantLint = $Full -and ($env:SKIP_LINT -ne '1')
if ($wantLint -and -not $PSBoundParameters.ContainsKey('TimeoutSec')) { $TimeoutSec = 900 }

$root = Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)
Set-Location $root

# --- 只改了文档就跳过：门禁要拦住代码错误，不该拦住改一个错别字 ---
$changed = @()
try {
    $changed = & git diff --cached --name-only 2>$null
} catch { }
if ($changed.Count -gt 0) {
    # 脚本也算"代码"：改 gate.ps1 / pre-commit 本身当然要重新验证
    # （之前只认 kt/java/xml，导致"门禁脚本改了但门禁跳过"这种滑稽情况）
    # cpp/cc/cxx/h/hpp/c 必须算"代码"：2026-10-20 实测发现改了 llama_jni.cpp
    # 门禁直接跳过（白名单里只有 kt/java/xml…），native 半边天等于没门禁。
    $code = $changed | Where-Object { $_ -match '\.(kt|java|xml|gradle|pro|ps1|sh|py|json|yml|yaml|cpp|cc|cxx|h|hpp|c)$' }
    if (-not $code) {
        Write-Host "[gate] 本次只改了文档/资源，跳过编译与单测" -ForegroundColor DarkGray
        exit 0
    }
    Write-Host "[gate] 涉及代码文件 $($code.Count) 个，开始检查" -ForegroundColor Cyan
}

# --- 技术债标记：不许新增无主 TODO ---
# 纯文本检查，几十毫秒，放在编译之前——没必要等 Gradle 跑 35s 才发现注释不合规。
# 2026-11-16 核过：本仓库真实待办 0 处，基线是干净的，所以这条能一直绿。
# 没装 python 就跳过（不能让门禁因为环境缺东西而拦住正常提交）。
$py = Get-Command python -ErrorAction SilentlyContinue
if ($py) {
    & python (Join-Path $root 'scripts/check_debt.py')
    if ($LASTEXITCODE -ne 0) {
        Write-Host "[gate] x 技术债标记不合规，改法见 CONTRIBUTING.md「技术债」" -ForegroundColor Red
        exit 1
    }
} else {
    Write-Host "[gate] ! 没找到 python，跳过技术债标记检查" -ForegroundColor DarkGray
}

# --- 区域划分校验：每个文件必须恰好归入一个区域（0 漏归 / 0 重归）---
# 同技术债检查：没装 python 就跳过，不让门禁因环境缺东西拦住正常提交。
# 解释器优先 python，兜底 py -3；脚本以仓库根（$root）为工作目录运行。
$python = Get-Command python -ErrorAction SilentlyContinue
$pyLauncher = if (-not $python) { Get-Command py -ErrorAction SilentlyContinue } else { $null }
if ($python -or $pyLauncher) {
    if ($python) {
        & python (Join-Path $root 'scripts/check_areas.py')
    } else {
        & py -3 (Join-Path $root 'scripts/check_areas.py')
    }
    if ($LASTEXITCODE -ne 0) {
        Write-Host "[gate] x 区域划分校验未通过：有漏归 / 重归文件，先补 docs/区域划分.md 与 scripts/check_areas.py 规则" -ForegroundColor Red
        exit 1
    }
} else {
    Write-Host "[gate] ! 没找到 python，跳过区域划分校验" -ForegroundColor DarkGray
}

# ★ 2026-11-16：不再写死工具链绝对路径。写死的后果是「换台机器门禁直接跑不起来」，
#   而门禁最需要能跑的地方恰恰是别人的机器和 CI。
#   顺序：已有环境变量 > 本机默认安装位置 > 报错让人自己设。
if (-not $env:JAVA_HOME) {
    foreach ($c in @('C:\Java\temurin-17', "$env:LOCALAPPDATA\Programs\Android Studio\jbr")) {
        if (Test-Path $c) { $env:JAVA_HOME = $c; break }
    }
}
if (-not $env:ANDROID_HOME) {
    $sdk = Join-Path $env:LOCALAPPDATA 'Android\Sdk'
    if (Test-Path $sdk) { $env:ANDROID_HOME = $sdk }
}
if (-not $env:JAVA_HOME -or -not $env:ANDROID_HOME) {
    Write-Host "[gate] x 找不到 JDK 或 Android SDK：请先设 JAVA_HOME / ANDROID_HOME" -ForegroundColor Red
    exit 1
}
$env:ANDROID_SDK_ROOT = $env:ANDROID_HOME
# 优先用仓库自带的 wrapper（Gradle 版本跟着仓库走），缺失时才回退到本机绝对路径
$wrapper = Join-Path $root 'gradlew.bat'
$gradle = if (Test-Path $wrapper) { $wrapper } else { 'C:\Java\gradle-8.7\bin\gradle.bat' }

# 用守护进程（不加 --no-daemon）：门禁会在每次提交时跑，冷启动 60s 太痛
# ⚠ 必须显式声明 [string[]]：PowerShell 会把 `if` 输出的**单元素数组塌缩成字符串**，
#   而 `@tasks` 展开字符串时会按**字符**拆开 → Gradle 收到 "t"（报 "Task 't' is ambiguous"）。
[string[]]$tasks = if ($Full) { @('testDebugUnitTest', 'tlsIntegrationTest', 'assembleDebug') } else { @('testDebugUnitTest', 'tlsIntegrationTest') }
# lint 只在 -Full 档加（见文件头的取舍说明）。基线之外的 error 会让 lint 任务失败 → 门禁红。
# 基线在 `app/lint-baseline.xml`：它记录的是"2026-11-16 逐条核过的存量 42 条"，
# 不是"以后这条规则不用管了"——新增的仍会被报出。
if ($wantLint) { $tasks += 'lintDebug' }
# ⚠ 四个坑（都实测过）：
#   1. 输出必须重定向到**文件**，不能用 `| Tee-Object`：无 TTY 时管道会让 Gradle 卡住不动；
#   2. 必须 `--console=plain`，否则它按富终端渲染，在 hook 环境里同样会挂；
#   3. 用 `Start-Process` + 文件重定向，然后**只等客户端进程**（不要 `-Wait`）：
#      - `-Wait` 等的是整个进程树，而 Gradle 守护进程长期存活 → 永远返回不了；
#      - 直接 `& gradle` 时，新拉起的守护进程会**继承调用方的 stdout 句柄**，
#        于是被管道驱动的自动化（CI、脚本、Agent）永远等不到 EOF，表现为"提交卡住"。
#      重定向到文件后，守护进程拿到的是文件句柄，调用方的管道能正常关闭。
#   4. 重定向只解决了「输出」，没解决「等待」——见下面 WaitForExit 的超时。
$log = Join-Path $env:TEMP 'miaoyue-gate.log'
$errLog = Join-Path $env:TEMP 'miaoyue-gate.err.log'
$sw = [System.Diagnostics.Stopwatch]::StartNew()
$proc = Start-Process -FilePath $gradle -ArgumentList ($tasks + '--console=plain') `
    -NoNewWindow -PassThru -RedirectStandardOutput $log -RedirectStandardError $errLog

# ⚠ 必须带超时（2026-11-10 实测）：两个测试任务 1m24s 全部跑完、日志已打出
#   `BUILD SUCCESSFUL`，但 gradle.bat 的 cmd 包装层 / 继承的 stdout 句柄让
#   WaitForExit() 永远不返回 → 提交静默挂 24 分钟，最后只能 --no-verify。
$TIMEOUT_MS = $TimeoutSec * 1000
$exited = $proc.WaitForExit($TIMEOUT_MS)
$timedOut = -not $exited
$exitCode = 0
if ($exited) {
    # ⚠ Windows PowerShell 5.1 下 `Start-Process -PassThru` 的 ExitCode 可能是 **$null**
    #   （pwsh 7 正常），而 `$null -ne 0` 恒为真 → 门禁会"构建成功、0 项失败"却报未通过。
    #   拿不到退出码时按 0 记，真正的判据交给下面的单测统计与日志扫描
    #   （pre-commit 优先用 pwsh，这里只是兜住只有 powershell.exe 的环境）。
    $c = $proc.ExitCode
    if ($null -ne $c) { $exitCode = $c }
} else {
    # 超时后**不一律判失败**：结果可能已落盘，改看日志 + 单测统计。
    Write-Host "[gate] ! Gradle 客户端 ${TimeoutSec}s 未退出，转按构建日志判定" -ForegroundColor Yellow
    # 只结束顶层客户端（cmd.exe 包装层），**不杀 Gradle daemon**：daemon 可复用，
    # 杀掉会让下次提交冷启动 60s。进程未退出时读 ExitCode 会抛，这里按 0 记。
    try { Stop-Process -Id $proc.Id -Force -ErrorAction SilentlyContinue } catch { }
}
$sw.Stop()
$out = @()
if (Test-Path $log) { $out += Get-Content $log }
if (Test-Path $errLog) { $out += Get-Content $errLog }

# 超时兜底的唯一凭据：日志末尾确实出现过 BUILD SUCCESSFUL
$buildLogOk = $true
if ($timedOut) {
    $tail = @()
    if (Test-Path $log) { $tail = @(Get-Content $log -Tail 60) }
    $buildLogOk = [bool]($tail | Where-Object { $_ -match 'BUILD SUCCESSFUL' })
}

# 单测统计（给一句人能看懂的结论，而不是让作者翻 Gradle 日志）
# 两个任务各写各的结果目录：主单测 + 隔离的真 TLS 集成测试（独立 JVM）
# ⚠ 结果目录是累积的，Gradle 不会清理旧 XML：$total 可能包含上次运行的类。
#   所以只拿它判「有没有失败」和「是不是 0 项」，别当「本次跑了多少项」。
$total = 0; $fail = 0
$resultDirs = @(
    (Join-Path $root 'app\build\test-results\testDebugUnitTest'),
    (Join-Path $root 'app\build\test-results\tlsIntegrationTest')
)
foreach ($dir in $resultDirs) {
    if (-not (Test-Path $dir)) { continue }
    Get-ChildItem $dir -Filter '*.xml' | ForEach-Object {
        # 不用 [xml] 强转：个别文件编码会让它抛，用正则抓计数更稳
        $xmlText = Get-Content $_.FullName -Raw -Encoding UTF8
        if ($xmlText -match 'tests="(\d+)"[^>]*failures="(\d+)"[^>]*errors="(\d+)"') {
            $total += [int]$Matches[1]
            $fail += [int]$Matches[2] + [int]$Matches[3]
        }
    }
}

# ⚠ $total -eq 0 也必须算失败：以前会打印「OK 通过：0 项单测全绿」，
#   测试压根没跑 / 结果目录被清空时门禁会假绿放行。
$reasons = @()
if ($exitCode -ne 0)                   { $reasons += "Gradle 退出码 $exitCode" }
if ($fail -gt 0)                       { $reasons += "$fail 项单测失败" }
if ($total -eq 0)                      { $reasons += "没有采集到任何单测结果" }
if ($timedOut -and -not $buildLogOk)   { $reasons += "客户端超时且日志里没有 BUILD SUCCESSFUL" }

if ($reasons.Count -gt 0) {
    Write-Host ""
    Write-Host "[gate] x 未通过：$($reasons -join '；')（共 $total 项，用时 $([int]$sw.Elapsed.TotalSeconds)s）" -ForegroundColor Red
    $out | Select-String -Pattern 'FAILED|error:|e: |Execution failed' | Select-Object -First 25 |
        ForEach-Object { Write-Host "    $($_.Line.Trim())" -ForegroundColor DarkRed }
    Write-Host "  完整日志：$log" -ForegroundColor DarkGray
    # lint 失败时 Gradle 只会说"任务失败"，真正的原因在报告里逐条列着。
    $lintReport = Join-Path $root 'app\build\reports\lint-results-debug.txt'
    if ($wantLint -and (Test-Path $lintReport)) {
        Write-Host "  lint 报告：$lintReport" -ForegroundColor DarkGray
        Write-Host "  （存量问题已在 app/lint-baseline.xml 白名单里；报出来的是本次新增，别往基线里加）" -ForegroundColor DarkGray
    }
    Write-Host "  修好后重试；确实要绕过：git commit --no-verify（提交）或 git push --no-verify（推送）" -ForegroundColor Yellow
    exit 1
}

if ($timedOut) {
    Write-Host "[gate] ! 本次靠「日志 BUILD SUCCESSFUL + 单测统计」兜底放行（客户端未退出）；若反复出现请查进程句柄" -ForegroundColor Yellow
}
Write-Host "[gate] OK 通过：$total 项单测全绿$(if ($wantLint) { ' + lint（基线之外 0 error）' } else { '' })（用时 $([int]$sw.Elapsed.TotalSeconds)s）" -ForegroundColor Green
exit 0
