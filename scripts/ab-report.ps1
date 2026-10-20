<#
.SYNOPSIS
  读取喵阅的 A/B 度量日志（translate_ab_log.jsonl），按页面输入哈希配对
  「启用 / 停用内置术语表」两次翻译，输出命中摘要。

.DESCRIPTION
  日志每行一条 JSON：{ ts, ab, book, lines, cacheHits, termHits, hash }
  - ab=false  → 启用内置术语表；ab=true → 临时停用（见术语表页底部 A/B 开关）
  - termHits  → 本批真正用到的术语条数（停用态恒为 0）
  - cacheHits → 本次有多少行命中缓存；>0 表示没真正发请求，对比时必须排除，
                否则会把「缓存命中」误算成「术语没起作用」

  配对规则：同一 hash（同一页 OCR 出的同批文本）各取最新一条 on / off。
  没有配对的页面会在提示里标出来——通常是只翻了一次，或两次之间改了原文。

.PARAMETER Path
  导出的 jsonl 路径（App 内「导出 A/B 度量记录」，或下面的 adb 命令）。

.PARAMETER Top
  明细最多列多少行（默认 15）。

.PARAMETER Markdown
  输出 Markdown 表格（可直接贴进交接文档），而不是控制台表格。

.EXAMPLE
  pwsh -File scripts\ab-report.ps1 -Path .\ab.jsonl

.EXAMPLE
  pwsh -File scripts\ab-report.ps1 -Path .\ab.jsonl -Markdown | Out-File ab-report.md -Encoding utf8

.NOTES
  从设备取日志（debug 包）：
    adb -s 2HMYD22331403589 shell run-as com.dsh.comic cat files/translate_ab_log.jsonl > ab.jsonl
#>
param(
    [Parameter(Mandatory = $true)][string]$Path,
    [int]$Top = 15,
    [switch]$Markdown
)

$ErrorActionPreference = 'Stop'

if (-not (Test-Path -LiteralPath $Path)) {
    Write-Error "找不到日志：$Path`n先用 App 导出，或：adb shell run-as com.dsh.comic cat files/translate_ab_log.jsonl > ab.jsonl"
    exit 2
}

# ---------- 读入（容忍尾行截断 / 坏行）----------
$rows = [System.Collections.Generic.List[object]]::new()
$bad = 0
foreach ($line in Get-Content -LiteralPath $Path -Encoding UTF8) {
    $t = $line.Trim()
    if (-not $t) { continue }
    try { $rows.Add(($t | ConvertFrom-Json)) } catch { $bad++ }
}
if ($rows.Count -eq 0) {
    Write-Error "日志里没有可解析的记录（坏行 $bad）"
    exit 3
}

# ---------- 只保留真实发请求的记录 ----------
$fresh = @($rows | Where-Object { [int]$_.cacheHits -eq 0 })

if ($fresh.Count -eq 0) {
    Write-Output "全部记录都是缓存命中（cacheHits>0），没有可用对比。"
    Write-Output "→ 对比时请先清掉该页缓存，或换一页没翻过的，再 on/off 各跑一次。"
    exit 0
}

# ---------- 每页每模式只取最新一条（重复翻译按最后一次算）----------
$onLatest = @{}
$offLatest = @{}
foreach ($r in $fresh) {
    $h = [string]$r.hash
    if ($r.ab) {
        if (-not $offLatest.ContainsKey($h) -or [long]$r.ts -ge [long]$offLatest[$h].ts) { $offLatest[$h] = $r }
    } else {
        if (-not $onLatest.ContainsKey($h) -or [long]$r.ts -ge [long]$onLatest[$h].ts) { $onLatest[$h] = $r }
    }
}

# ---------- 配对 + 汇总 ----------
$pairs = [System.Collections.Generic.List[object]]::new()
foreach ($h in $onLatest.Keys) {
    $on = $onLatest[$h]
    $off = $offLatest[$h]
    if (-not $off) { continue }
    $lines = [int]$on.lines
    $onTerm = [int]$on.termHits
    $pairs.Add([pscustomobject]@{
        hash    = $h
        book    = [string]$on.book
        lines   = $lines
        onTerm  = $onTerm
        offTerm = [int]$off.termHits
        density = if ($lines -gt 0) { [math]::Round($onTerm / $lines, 2) } else { 0.0 }
    })
}

$totalOn = ($onLatest.Values | Measure-Object -Property termHits -Sum).Sum
$totalOff = ($offLatest.Values | Measure-Object -Property termHits -Sum).Sum
if ($null -eq $totalOn) { $totalOn = 0 }
if ($null -eq $totalOff) { $totalOff = 0 }
$onPages = $onLatest.Count
$offPages = $offLatest.Count
$zeroOn = @($onLatest.Values | Where-Object { [int]$_.termHits -eq 0 }).Count
$avgOn = if ($onPages -gt 0) { [math]::Round($totalOn / $onPages, 2) } else { 0 }

if ($Markdown) {
    Write-Output "| 页面(hash) | 书名 | 行数 | 启用命中 | 停用命中 | 词密度 |"
    Write-Output "| --- | --- | ---: | ---: | ---: | ---: |"
    foreach ($p in ($pairs | Sort-Object onTerm -Descending | Select-Object -First $Top)) {
        Write-Output ("| {0} | {1} | {2} | {3} | {4} | {5} |" -f $p.hash, $p.book, $p.lines, $p.onTerm, $p.offTerm, $p.density)
    }
    Write-Output " "
    Write-Output ("**汇总**：原始请求 {0} 条；去重后 启用 {1} 页 / 停用 {2} 页；术语命中总数 {3}（停用 {4}）；可配对页面 {5}；启用态 0 命中页 {6}；启用态平均每页 {7} 条。" -f `
        $fresh.Count, $onPages, $offPages, $totalOn, $totalOff, $pairs.Count, $zeroOn, $avgOn)
    return
}

Write-Host "=== 喵阅 A/B 度量摘要 ===" -ForegroundColor Cyan
Write-Host ("记录 {0} 条（坏行 {1}）；真实请求 {2} 条；去重后 启用 {3} 页 / 停用 {4} 页" -f $rows.Count, $bad, $fresh.Count, $onPages, $offPages)
Write-Host ("术语命中总数：启用 {0} / 停用 {1}；启用态平均每页 {2} 条" -f $totalOn, $totalOff, $avgOn)
Write-Host ("启用态 0 命中页：{0} / {1}（这些页多半是日常对白，术语表基本无感）" -f $zeroOn, $onPages)
Write-Host ""

if ($pairs.Count -eq 0) {
    Write-Host "没有可配对页面：需要在同一页分别开/关 A/B 各翻一次，且两次都真实发请求（非缓存）。" -ForegroundColor Yellow
    exit 0
}

Write-Host ("可配对页面 {0} 个，按启用态命中降序（前 {1}）：" -f $pairs.Count, $Top) -ForegroundColor Green
$pairs | Sort-Object onTerm -Descending | Select-Object -First $Top |
    Format-Table hash, book, lines, onTerm, offTerm, density -AutoSize
