<#
喵阅 · 云端 OCR 守护（Windows，PowerShell 7）

链路：手机(移动数据) -> VPS:9443 /ocr -> SSH 反向隧道 18770 -> 本机 8770 GPU OCR

旧看门狗的问题（2026-11-15 05:07~05:34 实测）：
  只探公网 /ocr 是否 200，不区分故障在哪一层。上游返回 404 时误判「隧道断了」，
  每 2 分钟杀一次 ssh 重开，连杀 14 次都没恢复，反而把好链路反复打断。
  另外它不照看本机 OCR 服务，电脑重启 / 服务崩了就彻底无人管。

本脚本按层判故障，只修真正坏掉的那一层：
  1) 本机 8770 /health 不通   -> 重启 OCR 服务（模型加载最多等 90s），不动 ssh
  2) 公网 curl 完全不可达      -> VPS/DNS/家里断网，重连隧道没意义，只记录
  3) 本机好、公网 /ocr 非 2xx -> 判定隧道断了：杀旧 ssh、清 VPS 侧 18770 残留监听、
                                再建隧道（残留监听不清理会让 ExitOnForwardFailure 的新 ssh 立刻退出）

用法：
  pwsh -File tools\ocr_cloud_guard.ps1 -Watch            # 常驻（计划任务用这个）
  pwsh -File tools\ocr_cloud_guard.ps1 -Once             # 自检 + 修复一次
  pwsh -File tools\ocr_cloud_guard.ps1                   # 同 -Once
日志：<仓库>\out\ocr_cloud_guard.log（超过 1MB 自动轮转为 .1）
#>
param(
    [switch]$Watch,
    [switch]$Once,
    [bool]$EnsureLlm = $true,
    [int]$IntervalSec = 30
)

$ErrorActionPreference = 'Continue'

$Repo       = 'C:\Users\17003\.zcode\workspace\default\comic_reader'
$LogDir     = Join-Path $Repo 'out'
$Log        = Join-Path $LogDir 'ocr_cloud_guard.log'
$VenvPy     = 'C:\Users\17003\.zcode\workspace\default\colorize_cd\venv\Scripts\python.exe'
$OcrScript  = Join-Path $Repo 'tools\manga_ocr_server.py'
$OllamaExe  = 'C:\Users\17003\ollama-portable\ollama.exe'
$OllamaDir  = 'C:\Users\17003\ollama-portable'
$SshKey     = Join-Path $env:USERPROFILE '.ssh\id_ed25519'
$Vps        = 'root@198.44.55.219'
$WanOcr     = 'https://198-44-55-219.nip.io:9443/ocr'
$LocalHealth= 'http://127.0.0.1:8770/health'
$LocalLlm   = 'http://127.0.0.1:11434/api/tags'

$Ssh = 'C:\windows\System32\OpenSSH\ssh.exe'
if (-not (Test-Path -LiteralPath $Ssh)) { $Ssh = (Get-Command ssh.exe -ErrorAction Stop).Source }

if (-not (Test-Path -LiteralPath $LogDir)) {
    New-Item -ItemType Directory -Path $LogDir -Force | Out-Null
}

# -Watch 单实例：命名互斥 + 进程自检双保险。
# 2026-11-15 实测出现过两个 -Watch 同时存活、各自重连互相杀掉刚建好的 ssh，
# 表现为公网 /ocr 反复 200/502。两道检查缺一不可。
$script:GuardMutex = $null
if ($Watch) {
    $created = $false
    try {
        $script:GuardMutex = [System.Threading.Mutex]::new($true, 'Global\MiaoYueOcrCloudGuardWatch', [ref]$created)
        if (-not $created) { exit 0 }
    } catch {
        Write-Host ('互斥创建失败，按单实例规则退出: {0}' -f $_.Exception.Message)
        exit 0
    }
    $peers = @(Get-CimInstance Win32_Process -Filter "Name='pwsh.exe'" -ErrorAction SilentlyContinue |
        Where-Object { $_.ProcessId -ne $PID -and $_.CommandLine -match 'ocr_cloud_guard\.ps1' -and $_.CommandLine -match '\-Watch' })
    if ($peers.Count -gt 0) {
        Write-Host '已有守护实例在运行，本实例退出'
        exit 0
    }
}

function Write-Log([string]$msg) {
    $line = '[{0}] {1}' -f (Get-Date -Format 'yyyy-MM-dd HH:mm:ss'), $msg
    try {
        $f = Get-Item -LiteralPath $Log -ErrorAction SilentlyContinue
        if ($f -and $f.Length -gt 1MB) { Move-Item -LiteralPath $Log -Destination "$Log.1" -Force -ErrorAction SilentlyContinue }
        Add-Content -LiteralPath $Log -Value $line -Encoding utf8
    } catch { }
    Write-Host $line
}

function Invoke-Probe([string]$url, [int]$timeout) {
    $raw = & curl.exe -s -k -o NUL -w '%{http_code}' --max-time $timeout $url 2>$null
    $code = ([string]($raw | Out-String)).Trim()
    return [pscustomobject]@{
        Code      = $code
        Ok        = ($code -match '^2\d\d$')
        Reachable = ($code -ne '' -and $code -ne '000')
    }
}

function Ensure-Ocr {
    if ((Invoke-Probe $LocalHealth 5).Ok) { return $true }
    $running = @(Get-CimInstance Win32_Process -Filter "Name='python.exe'" -ErrorAction SilentlyContinue |
                 Where-Object { $_.CommandLine -match 'manga_ocr_server\.py' })
    if ($running.Count -eq 0) {
        Write-Log '本机 8770 无响应且无进程 -> 启动 OCR 服务'
        Start-Process -FilePath $VenvPy -ArgumentList @("`"$OcrScript`"", '--port', '8770') `
                      -WorkingDirectory $Repo -WindowStyle Hidden | Out-Null
    } else {
        Write-Log '本机 OCR 进程在但尚未就绪（模型加载中），等待'
    }
    for ($i = 0; $i -lt 18; $i++) {
        Start-Sleep -Seconds 5
        if ((Invoke-Probe $LocalHealth 5).Ok) { Write-Log '本机 OCR 已就绪'; return $true }
    }
    Write-Log '本机 OCR 90 秒内未就绪'
    return $false
}

function Ensure-Ollama {
    if ((Invoke-Probe $LocalLlm 5).Ok) { return }
    $running = @(Get-CimInstance Win32_Process -Filter "Name='ollama.exe'" -ErrorAction SilentlyContinue |
                 Where-Object { $_.CommandLine -match 'serve' })
    if ($running.Count -gt 0) { return }
    $env:OLLAMA_HOST   = '0.0.0.0:11434'
    $env:OLLAMA_MODELS = 'C:\Users\17003\.ollama\models'
    $env:HTTP_PROXY    = ''
    $env:HTTPS_PROXY   = ''
    $env:NO_PROXY      = '127.0.0.1,localhost'
    Start-Process -FilePath $OllamaExe -ArgumentList 'serve' -WorkingDirectory $OllamaDir -WindowStyle Hidden | Out-Null
    Write-Log 'Ollama 未运行 -> 已启动'
}

function Invoke-TunnelRepair {
    Write-Log '重连反向隧道（VPS:18770 -> 本机:8770）'
    # 只杀命令行里带 18770 的 ssh，不误伤其他 ssh 会话
    Get-CimInstance Win32_Process -Filter "Name='ssh.exe'" -ErrorAction SilentlyContinue |
        Where-Object { $_.CommandLine -match '18770' } |
        ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
    Start-Sleep -Seconds 2

    # 关键：旧 sshd 常仍占着 18770，VPS 不清理的话新 ssh 会因
    # ExitOnForwardFailure=yes 立刻退出，形成「每 2 分钟重开一次」的死循环。
    & $Ssh -o BatchMode=yes -o StrictHostKeyChecking=no -o UserKnownHostsFile=NUL `
           -o ConnectTimeout=12 $Vps 'fuser -k -n tcp 18770 2>/dev/null; exit 0' 2>$null | Out-Null
    Start-Sleep -Seconds 1

    Start-Process -FilePath $Ssh -WindowStyle Hidden -ArgumentList @(
        '-N', '-T',
        '-o', 'BatchMode=yes',
        '-o', 'StrictHostKeyChecking=no',
        '-o', 'UserKnownHostsFile=NUL',
        '-o', 'ServerAliveInterval=30',
        '-o', 'ServerAliveCountMax=3',
        '-o', 'ExitOnForwardFailure=yes',
        '-i', $SshKey,
        '-R', '18770:127.0.0.1:8770',
        $Vps
    ) | Out-Null

    for ($i = 0; $i -lt 10; $i++) {
        Start-Sleep -Seconds 3
        if ((Invoke-Probe $WanOcr 15).Ok) { Write-Log '隧道恢复：公网 /ocr 已 200'; return $true }
    }
    Write-Log '重连后 30 秒仍未恢复，下一轮继续'
    return $false
}

# 跨进程串行化重连：常驻守护、手动 -Once、双击 bat 三者可能同时判定隧道断了，
# 若不串行，后者会杀掉前者刚建好的 ssh，形成 200/502 反复抖动。
function Restart-Tunnel {
    $lock = $null
    $owned = $false
    try {
        $lock = [System.Threading.Mutex]::new($false, 'Global\MiaoYueOcrGuardRepair')
        $owned = $lock.WaitOne([TimeSpan]::FromSeconds(45))
        if (-not $owned) {
            Write-Log '另一实例正在重连，本轮跳过'
            return $false
        }
        return Invoke-TunnelRepair
    } catch {
        Write-Log ('重连锁异常，本轮跳过: {0}' -f $_.Exception.Message)
        return $false
    } finally {
        if ($owned -and $lock) { $lock.ReleaseMutex() }
        if ($lock) { $lock.Dispose() }
    }
}

function Invoke-Check {
    $local = Invoke-Probe $LocalHealth 5
    if (-not $local.Ok) {
        Write-Log ("本机 OCR 不可用 (HTTP {0})" -f $local.Code)
        if (-not (Ensure-Ocr)) { return 'LOCAL_DOWN' }
    }
    if ($EnsureLlm) { Ensure-Ollama }

    $wan = Invoke-Probe $WanOcr 20
    if ($wan.Ok) { return 'OK' }
    if (-not $wan.Reachable) {
        Write-Log ("公网完全不可达 (HTTP {0})：VPS / DNS / 家里断网，重连隧道无意义，跳过" -f $wan.Code)
        return 'UNREACHABLE'
    }
    Write-Log ("公网 /ocr 异常 (HTTP {0})，本机 OCR 正常 -> 判定隧道问题" -f $wan.Code)
    return 'TUNNEL_DOWN'
}

# ---------------------------------------------------------------- 主流程

if ($Watch) {
    Write-Log ("守护启动：间隔 {0}s，OCR/LanguageModel/隧道分层自愈" -f $IntervalSec)
    $fail = 0
    $cooldownUntil = [datetime]::MinValue
    $lastBeat = Get-Date
    while ($true) {
        $state = Invoke-Check
        switch ($state) {
            'OK' {
                if ($fail -gt 0) { Write-Log '公网 OCR 已恢复正常'; $fail = 0 }
                $cooldownUntil = [datetime]::MinValue
            }
            'TUNNEL_DOWN' {
                $fail++
                if ($fail -ge 2 -and (Get-Date) -ge $cooldownUntil) {
                    $null = Restart-Tunnel
                    $fail = 0
                    $cooldownUntil = (Get-Date).AddSeconds(90)
                } else {
                    Write-Log ("隧道异常（连续 {0} 次），下一轮确认" -f $fail)
                }
            }
            default { $fail = 0 }   # LOCAL_DOWN / UNREACHABLE：不做任何重连
        }
        if (((Get-Date) - $lastBeat).TotalMinutes -ge 10) {
            Write-Log ("心跳：状态={0}" -f $state)
            $lastBeat = Get-Date
        }
        Start-Sleep -Seconds $IntervalSec
    }
    exit 0
}

# 单次模式（默认 / -Once）：自检 + 必要时修一次
$state = Invoke-Check
if ($state -eq 'TUNNEL_DOWN') { $null = Restart-Tunnel }
Write-Log ("单次自检完成：{0}" -f $state)
exit 0
