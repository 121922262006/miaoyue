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

$ErrorActionPreference = 'Stop'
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
    $code = $changed | Where-Object { $_ -match '\.(kt|java|xml|gradle|pro)$' }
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
$tasks = if ($Full) { 'testDebugUnitTest', 'assembleDebug' } else { 'testDebugUnitTest' }
$sw = [System.Diagnostics.Stopwatch]::StartNew()
& $gradle @tasks 2>&1 | Tee-Object -Variable out | Out-Null
$code = $LASTEXITCODE
$sw.Stop()

# 单测统计（给一句人能看懂的结论，而不是让作者翻 Gradle 日志）
$results = Join-Path $root 'app\build\test-results\testDebugUnitTest'
$total = 0; $fail = 0
if (Test-Path $results) {
    Get-ChildItem $results -Filter '*.xml' | ForEach-Object {
        [xml]$x = Get-Content $_.FullName -Encoding UTF8
        $total += [int]$x.testsuite.tests
        $fail += [int]$x.testsuite.failures + [int]$x.testsuite.errors
    }
}

if ($code -ne 0 -or $fail -gt 0) {
    Write-Host ""
    Write-Host "[gate] ✗ 未通过：$fail 项失败 / 共 $total 项（用时 $([int]$sw.Elapsed.TotalSeconds)s）" -ForegroundColor Red
    $out | Select-String -Pattern 'FAILED|error:|e: |Execution failed' | Select-Object -First 25 |
        ForEach-Object { Write-Host "    $($_.Line.Trim())" -ForegroundColor DarkRed }
    Write-Host "  修好后重试；确实要绕过：git commit --no-verify" -ForegroundColor Yellow
    exit 1
}

Write-Host "[gate] ✓ 通过：$total 项单测全绿（用时 $([int]$sw.Elapsed.TotalSeconds)s）" -ForegroundColor Green
exit 0
