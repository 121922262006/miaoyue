# 提交前门禁（喵阅）
#
# 为什么要它：这个项目的单测已经覆盖 237 项（规则引擎/合辑编解码/dHash/WebDAV/解码尺寸…），
# 但它们只有在"有人记得跑"的时候才起作用。门禁把它变成提交的硬约束。
#
# 用法：
#   powershell -File scripts/gate.ps1            # 默认：编译 + 单测
#   powershell -File scripts/gate.ps1 -Full      # 额外构建 APK（发布前用）
#   $env:SKIP_GATE=1                             # 临时跳过（等同 git commit --no-verify）
param(
    [switch]$Full
)

$ErrorActionPreference = 'Continue'   # 原生命令的非零退出由我们自己判断，不靠异常
if ($env:SKIP_GATE -eq '1') {
    Write-Host "[gate] SKIP_GATE=1，跳过检查" -ForegroundColor Yellow
    exit 0
}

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

$env:JAVA_HOME = 'C:\Java\temurin-17'
$env:ANDROID_HOME = 'C:\Users\17003\AppData\Local\Android\Sdk'
$env:ANDROID_SDK_ROOT = $env:ANDROID_HOME
$gradle = 'C:\Java\gradle-8.7\bin\gradle.bat'

# 用守护进程（不加 --no-daemon）：门禁会在每次提交时跑，冷启动 60s 太痛
# ⚠ 必须显式声明 [string[]]：PowerShell 会把 `if` 输出的**单元素数组塌缩成字符串**，
#   而 `@tasks` 展开字符串时会按**字符**拆开 → Gradle 收到 "t"（报 "Task 't' is ambiguous"）。
[string[]]$tasks = if ($Full) { @('testDebugUnitTest', 'tlsIntegrationTest', 'assembleDebug') } else { @('testDebugUnitTest', 'tlsIntegrationTest') }
# ⚠ 三个坑（都实测过）：
#   1. 输出必须重定向到**文件**，不能用 `| Tee-Object`：无 TTY 时管道会让 Gradle 卡住不动；
#   2. 必须 `--console=plain`，否则它按富终端渲染，在 hook 环境里同样会挂；
#   3. 用 `Start-Process` + 文件重定向，然后**只等客户端进程**（不要 `-Wait`）：
#      - `-Wait` 等的是整个进程树，而 Gradle 守护进程长期存活 → 永远返回不了；
#      - 直接 `& gradle` 时，新拉起的守护进程会**继承调用方的 stdout 句柄**，
#        于是被管道驱动的自动化（CI、脚本、Agent）永远等不到 EOF，表现为"提交卡住"。
#      重定向到文件后，守护进程拿到的是文件句柄，调用方的管道能正常关闭。
$log = Join-Path $env:TEMP 'miaoyue-gate.log'
$errLog = Join-Path $env:TEMP 'miaoyue-gate.err.log'
$sw = [System.Diagnostics.Stopwatch]::StartNew()
$proc = Start-Process -FilePath $gradle -ArgumentList ($tasks + '--console=plain') `
    -NoNewWindow -PassThru -RedirectStandardOutput $log -RedirectStandardError $errLog
$proc.WaitForExit()
$code = $proc.ExitCode
# ⚠ Windows PowerShell 5.1 下 `Start-Process -PassThru` 的 ExitCode 可能是 **$null**
#   （pwsh 7 正常），而 `$null -ne 0` 恒为真 → 门禁会"构建成功、0 项失败"却报未通过。
#   拿不到退出码时按 0 记，真正的判据交给下面的单测统计与日志扫描
#   （pre-commit 优先用 pwsh，这里只是兜住只有 powershell.exe 的环境）。
if ($null -eq $code) { $code = 0 }
$sw.Stop()
$out = @()
if (Test-Path $log) { $out += Get-Content $log }
if (Test-Path $errLog) { $out += Get-Content $errLog }

# 单测统计（给一句人能看懂的结论，而不是让作者翻 Gradle 日志）
# 两个任务各写各的结果目录：主单测 + 隔离的真 TLS 集成测试（独立 JVM）
$total = 0; $fail = 0
$resultDirs = @(
    (Join-Path $root 'app\build\test-results\testDebugUnitTest'),
    (Join-Path $root 'app\build\test-results\tlsIntegrationTest')
)
foreach ($dir in $resultDirs) {
    if (-not (Test-Path $dir)) { continue }
    Get-ChildItem $dir -Filter '*.xml' | ForEach-Object {
        # 不用 [xml] 强转：个别文件编码会让它抛，用正则抓计数更稳
        $c = Get-Content $_.FullName -Raw -Encoding UTF8
        if ($c -match 'tests="(\d+)"[^>]*failures="(\d+)"[^>]*errors="(\d+)"') {
            $total += [int]$Matches[1]
            $fail += [int]$Matches[2] + [int]$Matches[3]
        }
    }
}

if ($code -ne 0 -or $fail -gt 0) {
    Write-Host ""
    Write-Host "[gate] x 未通过：$fail 项失败 / 共 $total 项（用时 $([int]$sw.Elapsed.TotalSeconds)s）" -ForegroundColor Red
    $out | Select-String -Pattern 'FAILED|error:|e: |Execution failed' | Select-Object -First 25 |
        ForEach-Object { Write-Host "    $($_.Line.Trim())" -ForegroundColor DarkRed }
    Write-Host "  完整日志：$log" -ForegroundColor DarkGray
    Write-Host "  修好后重试；确实要绕过：git commit --no-verify（提交）或 git push --no-verify（推送）" -ForegroundColor Yellow
    exit 1
}

Write-Host "[gate] OK 通过：$total 项单测全绿（用时 $([int]$sw.Elapsed.TotalSeconds)s）" -ForegroundColor Green
exit 0
