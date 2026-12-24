<#
.SYNOPSIS
  下载 3DS 内核 so（Release 附件 core-so.zip）并解压到 jniLibs，省掉「手动点网页 → 解压 → 拷目录」。

.DESCRIPTION
  内核二进制不进 git（历史上 300+ 次提交把 80MB 的 .so 攒进仓库，1.0.2 起改为 Release 附件）。
  clone 之后跑这个脚本，等价于 README 里那两步手动操作。

  下载顺序：先走国内镜像，镜像不通再直连 GitHub（国内直连 release 经常几十 KB/s）。

.PARAMETER Tag
  Release 标签，默认 latest（取最新正式版）。要钉版本就写 v1.0.7 这种。

.PARAMETER Dest
  解压目标目录，默认 app/src/main/jniLibs/arm64-v8a。

.PARAMETER Force
  目标已存在也重新下载。默认存在就跳过。

.PARAMETER NoMirror
  跳过镜像，直接连 GitHub。

.EXAMPLE
  pwsh tools/fetch-core.ps1
  取最新版，装到默认目录（已存在则跳过）。

.EXAMPLE
  pwsh tools/fetch-core.ps1 -Tag v1.0.7 -Force
  钉 v1.0.7 并强制重下（怀疑本地 so 被换过时用）。
#>
[CmdletBinding()]
param(
    [string]$Tag = 'latest',
    [string]$Dest,
    [switch]$Force,
    [switch]$NoMirror
)

$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'   # PS5.1 的进度条会把 Invoke-WebRequest 拖慢十倍

$repoRoot = Split-Path -Parent $PSScriptRoot
if (-not $Dest) { $Dest = Join-Path $repoRoot 'app\src\main\jniLibs\arm64-v8a' }
$Dest = [System.IO.Path]::GetFullPath($Dest)

$repo = 'JiangJiang567/DualPane'
$asset = 'core-so.zip'
$need = @('libdualpane3ds.so', 'libdualpane3ds_vk.so')

function Write-Step([string]$msg) { Write-Host "==> $msg" -ForegroundColor Cyan }
function Write-Ok([string]$msg) { Write-Host "    $msg" -ForegroundColor Green }
function Write-Warn2([string]$msg) { Write-Host "    $msg" -ForegroundColor Yellow }

# ── 1. 已有就不折腾 ────────────────────────────────────────────────
if (-not $Force) {
    $missing = $need | Where-Object { -not (Test-Path (Join-Path $Dest $_)) }
    if (-not $missing) {
        Write-Step "内核 so 已在 $Dest，跳过（要重下加 -Force）"
        Get-ChildItem $Dest -Filter 'libdualpane3ds*.so' |
            ForEach-Object { Write-Ok ("{0}  {1:N0} B" -f $_.Name, $_.Length) }
        return
    }
    if ($missing.Count -lt $need.Count) {
        Write-Warn2 ("缺 {0}，补下载" -f ($missing -join ', '))
    }
}

# ── 2. 拼 URL ──────────────────────────────────────────────────────
$url = "https://github.com/$repo/releases/download/$Tag/$asset"
$candidates = @()
if (-not $NoMirror) {
    # 实测：gh-proxy.com 通；ghfast.top 2026-12 已解析不出主机，换成 ghproxy.net 兜第二手。
    $candidates += "https://gh-proxy.com/$url"
    $candidates += "https://ghproxy.net/$url"
}
$candidates += $url

$tmp = Join-Path ([System.IO.Path]::GetTempPath()) ("dp-core-" + [guid]::NewGuid().ToString('N') + '.zip')
$done = $false
foreach ($u in $candidates) {
    Write-Step "下载 $u"
    try {
        Invoke-WebRequest -Uri $u -OutFile $tmp -UseBasicParsing -TimeoutSec 300
        $size = (Get-Item $tmp).Length
        if ($size -lt 5MB) { throw ("只拿到 {0:N0} B，不像内核包" -f $size) }
        Write-Ok ("{0:N0} B" -f $size)
        $done = $true
        break
    } catch {
        Write-Warn2 ("失败：{0}" -f $_.Exception.Message)
        if (Test-Path $tmp) { Remove-Item $tmp -Force -ErrorAction SilentlyContinue }
    }
}
if (-not $done) {
    throw "所有源都下不动。检查网络，或到 https://github.com/$repo/releases 手动下 $asset 解压到 $Dest"
}

# ── 3. 解压 + 校验 ─────────────────────────────────────────────────
Write-Step "解压到 $Dest"
New-Item -ItemType Directory -Force -Path $Dest | Out-Null
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::OpenRead($tmp)
try {
    foreach ($e in $zip.Entries) {
        if ($e.Name -notlike '*.so') { continue }      # README.txt 之类不落地，免得混进 jniLibs
        $target = Join-Path $Dest $e.Name
        [System.IO.Compression.ZipFileExtensions]::ExtractToFile($e, $target, $true)
        Write-Ok ("{0}  {1:N0} B" -f $e.Name, $e.Length)
    }
} finally {
    $zip.Dispose()
    Remove-Item $tmp -Force -ErrorAction SilentlyContinue
}

$bad = @()
foreach ($n in $need) {
    $p = Join-Path $Dest $n
    if (-not (Test-Path $p)) { $bad += "$n 缺失"; continue }
    $len = (Get-Item $p).Length
    if ($len -lt 10MB) { $bad += ("$n 只有 {0:N0} B，疑似下载中断" -f $len) }
}
if ($bad) { throw ("装完校验不过：" + ($bad -join '；')) }

Write-Step "完成。下一步：记下版本 —— pwsh tools/fetch-core.ps1 -Tag $Tag 与你当前用的 APK 版本要对应。"
Write-Host "    然后按 docs/BUILD.md 打包。" -ForegroundColor DarkGray
